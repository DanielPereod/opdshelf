package io.github.danielpereod.opdshelf.ui

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.danielpereod.opdshelf.R
import io.github.danielpereod.opdshelf.app
import io.github.danielpereod.opdshelf.data.BOOK_ID
import io.github.danielpereod.opdshelf.data.BookSort
import io.github.danielpereod.opdshelf.data.CachedCatalog
import io.github.danielpereod.opdshelf.data.CachedStats
import io.github.danielpereod.opdshelf.data.CatalogBook
import io.github.danielpereod.opdshelf.data.Entry
import io.github.danielpereod.opdshelf.data.LocalBook
import io.github.danielpereod.opdshelf.data.LocalIndex
import io.github.danielpereod.opdshelf.data.MovedPath
import io.github.danielpereod.opdshelf.data.ProgressResponse
import io.github.danielpereod.opdshelf.data.ReadMark
import io.github.danielpereod.opdshelf.data.ReadingStats
import io.github.danielpereod.opdshelf.data.RemoteReading
import io.github.danielpereod.opdshelf.data.ServerFolder
import io.github.danielpereod.opdshelf.data.ServerInfo
import io.github.danielpereod.opdshelf.data.Shelf
import io.github.danielpereod.opdshelf.data.ShelfCounts
import io.github.danielpereod.opdshelf.data.StatsRange
import io.github.danielpereod.opdshelf.data.byPath
import io.github.danielpereod.opdshelf.data.encodeLibraryPath
import io.github.danielpereod.opdshelf.data.foldersOf
import io.github.danielpereod.opdshelf.data.partialMd5
import io.github.danielpereod.opdshelf.data.readingOf
import io.github.danielpereod.opdshelf.data.shelfBooks
import io.github.danielpereod.opdshelf.data.shelfCounts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/** The library of the server as this device knows it. */
data class CatalogState(
    val books: List<CatalogBook> = emptyList(),
    /** Null until the server, or the copy kept here, said which there are. */
    val folders: List<ServerFolder>? = null,
    /** When it was read from the server, in milliseconds; 0 if never. */
    val fetchedAt: Long = 0,
    val loading: Boolean = false,
    /** Why it could not be read the last time. */
    val error: String? = null,
) {
    val loaded: Boolean get() = fetchedAt > 0
    private val byId by lazy { books.associateBy { it.id } }
    private val byDocument by lazy { books.filter { it.document != null }.associateBy { it.document } }

    fun find(id: String, document: String? = null): CatalogBook? = byId[id] ?: document?.let { byDocument[it] }
    fun byPath(path: String): CatalogBook? = byId[BOOK_ID + encodeLibraryPath(path)]
}

/** The books on screen: those of [shelf] with [query] in them, sorted. */
data class ShelfContent(val shelf: Shelf = Shelf.All, val query: String = "", val books: List<CatalogBook> = emptyList())

/** The reading statistics: the last ones fetched (also offline) and how fetching the next goes. */
data class StatsState(
    val stats: ReadingStats? = null,
    /** When [stats] came from the server, in milliseconds. */
    val fetchedAt: Long = 0,
    val loading: Boolean = false,
    val error: String? = null,
    /** The range [stats] are of. */
    val range: StatsRange = StatsRange.Month,
)

/** The screens that open over the tabs. */
enum class Page { Stats, Devices, Maintenance, Connections, Server }

/** A message under the screen, with what its button does: read the new book, or try again. */
data class Notice(
    val text: String,
    @StringRes val action: Int? = null,
    val book: LocalBook? = null,
    val retry: Entry? = null,
)

/**
 * A newer version of the app on the server: [ask] shows the dialog offering it, and
 * [progress] (0 to 1) says how far its download went while it downloads.
 */
data class UpdateState(
    val offer: io.github.danielpereod.opdshelf.data.OfferedApp? = null,
    val ask: Boolean = false,
    val progress: Float? = null,
    val checking: Boolean = false,
)

/** A file chosen on this device to add to the server. */
data class UploadFile(
    val uri: android.net.Uri,
    val name: String,
    val size: Long,
    /** From 0 to 1 while it goes up. */
    val progress: Float? = null,
    val done: Boolean = false,
    val error: String? = null,
) {
    val supported get() = isBookFile(name)
}

/** Books on their way to the server, and the folder they go to ("" for the top). */
data class Upload(val files: List<UploadFile>, val folder: String, val running: Boolean = false, val finished: Boolean = false)

/** The formats the server takes by default, so other files are pointed out before uploading. */
private val bookExtensions = setOf(
    "epub", "kepub", "pdf", "fb2", "fbz", "mobi", "azw", "azw3", "azw4", "cbz", "cbr", "cb7", "cbt", "djvu", "rtf",
    "txt", "doc", "docx", "odt", "zip",
)

fun isBookFile(name: String): Boolean {
    val lower = name.lowercase()
    return lower.endsWith(".fb2.zip") || lower.substringAfterLast('.', "") in bookExtensions
}

/** The book whose details are open: of the library, of this device, or both. */
data class Detail(val bookId: String, val document: String? = null, val tab: DetailTab = DetailTab.Info)

enum class DetailTab { Info, Notes, Edit }

class LibraryViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application.app

    private val _catalog = MutableStateFlow(CatalogState())
    val catalog: StateFlow<CatalogState> = _catalog.asStateFlow()

    /** The shelves opened, the last one on screen; back goes to the one before. */
    private val _shelves = MutableStateFlow<List<Shelf>>(listOf(Shelf.All))
    val shelves: StateFlow<List<Shelf>> = _shelves.asStateFlow()

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _sort = MutableStateFlow(app.settings.librarySort)
    val sort: StateFlow<BookSort> = _sort.asStateFlow()

    /** What the server is and allows; null until it says so. */
    private val _server = MutableStateFlow<ServerInfo?>(null)
    val server: StateFlow<ServerInfo?> = _server.asStateFlow()

    /** Whether the server is telling its changes as they happen. */
    private val _live = MutableStateFlow(false)
    val live: StateFlow<Boolean> = _live.asStateFlow()

    /** Counts the reading saved on any device while the app is open, so a screen can read again what it shows. */
    private val _activity = MutableStateFlow(0)
    val activity: StateFlow<Int> = _activity.asStateFlow()

    /** The same for highlights and notes. */
    private val _noteChanges = MutableStateFlow(0)
    val noteChanges: StateFlow<Int> = _noteChanges.asStateFlow()

    /** Download progress by entry id, from 0 to 1. */
    private val _downloads = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloads: StateFlow<Map<String, Float>> = _downloads.asStateFlow()

    private val _messages = MutableStateFlow<Notice?>(null)
    val messages: StateFlow<Notice?> = _messages.asStateFlow()

    /** Running downloads, to cancel them. */
    private val jobs = mutableMapOf<String, kotlinx.coroutines.Job>()

    private val _detail = MutableStateFlow<Detail?>(null)
    val detail: StateFlow<Detail?> = _detail.asStateFlow()

    /** Where every device left the book in the details; null until the server answers. */
    private val _progress = MutableStateFlow<ProgressResponse?>(null)
    val progress: StateFlow<ProgressResponse?> = _progress.asStateFlow()

    private val _upload = MutableStateFlow<Upload?>(null)
    val upload: StateFlow<Upload?> = _upload.asStateFlow()

    val books = app.store.books
    val syncStatus = app.sync.status

    /** How far each book of the library was read on any device, by path; empty until known. */
    val remoteReading: StateFlow<Map<String, RemoteReading>> = app.sync.library
        .map { it?.byPath().orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    private val _stats = MutableStateFlow(app.store.cachedStats()?.let { StatsState(it.stats, it.fetchedAt, range = it.range) } ?: StatsState())
    val stats: StateFlow<StatsState> = _stats.asStateFlow()

    private val _page = MutableStateFlow<Page?>(null)
    /** The screen open over the tabs, like a book's details (which can open over it). */
    val page: StateFlow<Page?> = _page.asStateFlow()

    /** How far each book was read, by path, with what this device has not sent yet. */
    val reading: StateFlow<Map<String, RemoteReading>> = combine(_catalog.map { it.books }.distinctUntilChanged(), remoteReading, books, ::readingOf)
        .flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val counts: StateFlow<ShelfCounts> = combine(_catalog.map { it.books }.distinctUntilChanged(), reading) { books, reading ->
        shelfCounts(books, reading, now())
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, ShelfCounts())

    /** The books of the open shelf, as searched and sorted; worked out off the main thread. */
    val content: StateFlow<ShelfContent> =
        combine(_catalog.map { it.books }.distinctUntilChanged(), _shelves, _query, _sort, reading) { books, shelves, query, sort, reading ->
            ShelfContent(shelves.last(), query, shelfBooks(books, shelves.last(), query, sort, reading, now()))
        }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, ShelfContent())

    private fun now() = System.currentTimeMillis() / 1000

    private val text get() = getApplication<Application>()

    init {
        // Said once when it happens: something waiting to be sent was refused by the server, or a
        // saved file was damaged and a copy of it was kept
        val damaged = app.store.damaged
        if (damaged.isNotEmpty()) {
            _messages.value = Notice(text.getString(R.string.file_damaged, damaged.joinToString(", ")))
        }
        viewModelScope.launch {
            var seen = app.sync.dropped.value
            app.sync.dropped.collect { count ->
                if (count > seen) _messages.value = Notice(text.getString(R.string.sync_dropped))
                seen = count
            }
        }
    }

    // -----------------------------------------------------------------------
    // The library

    private var catalogJob: Job? = null

    /** The address the books on screen come from. */
    private var catalogOf: String? = null

    /** Shows the library kept on this device, then reads the server's. */
    fun openRoot() {
        if (!app.settings.isConfigured) return
        val address = app.settings.serverUrl
        viewModelScope.launch {
            if (catalogOf != address) {
                catalogOf = address
                catalogJob?.cancel()
                _server.value = null
                _shelves.value = listOf(Shelf.All)
                _catalog.value = CatalogState(loading = true)
                val kept = withContext(Dispatchers.IO) { app.store.cachedCatalog() }?.takeIf { it.server == address }
                if (kept != null) _catalog.value = CatalogState(kept.books, kept.folders, kept.fetchedAt, loading = true)
            }
            refreshCatalog()
        }
        refreshLibrary()
    }

    /** Reads the library again, the books on screen staying meanwhile. */
    private fun refreshCatalog(quiet: Boolean = true) {
        if (!app.settings.isConfigured) return
        catalogJob?.cancel()
        _catalog.update { it.copy(loading = true) }
        val address = app.settings.serverUrl
        catalogJob = viewModelScope.launch {
            try {
                val (books, folders) = coroutineScope {
                    val folders = async { runCatching { app.api.folders() }.getOrNull() }
                    val books = app.api.catalog()
                    books to (folders.await() ?: foldersOf(books))
                }
                val at = System.currentTimeMillis()
                _catalog.value = CatalogState(books, folders, at)
                withContext(Dispatchers.IO) {
                    runCatching { app.store.saveCatalog(CachedCatalog(address, books, folders, at)) }
                    app.store.adoptDetails(books)
                }
                if (_server.value == null) _server.value = runCatching { app.api.server() }.getOrNull()
                refreshCovers(books)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _catalog.update { it.copy(loading = false, error = text.describe(e)) }
                if (!quiet && _catalog.value.loaded) _messages.value = Notice(text.describe(e))
            }
        }
    }

    /** Covers changed on the server since their books were downloaded. */
    private suspend fun refreshCovers(books: List<CatalogBook>) {
        val index = LocalIndex(app.store.books.value)
        for (book in books) {
            val local = index.of(book) ?: continue
            if (book.coverVersion == null || book.coverVersion == local.coverVersion) continue
            val url = book.coverUrl(app.settings.serverUrl) ?: continue
            try {
                val file = File(app.store.booksDir, local.fileName.substringBeforeLast('.') + "-" + book.coverVersion.filter { it.isLetterOrDigit() } + ".cover")
                app.api.download(url, file) {}
                app.store.setCover(local.id, file.name, book.coverVersion)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The next time; the cover it has stays
            }
        }
    }

    /** Opens a shelf from the sidebar: back leads to All books. */
    fun openShelf(shelf: Shelf) {
        _query.value = ""
        _shelves.value = if (shelf == Shelf.All) listOf(Shelf.All) else listOf(Shelf.All, shelf)
    }

    /** Opens a shelf from another (a subfolder, the author of a book): back leads where it was. */
    fun pushShelf(shelf: Shelf) {
        _query.value = ""
        _shelves.update { it.filterNot { s -> s == shelf } + shelf }
    }

    fun back(): Boolean {
        if (_query.value.isNotEmpty()) {
            _query.value = ""
            return true
        }
        if (_shelves.value.size <= 1) return false
        _shelves.update { it.dropLast(1) }
        return true
    }

    fun search(query: String) { _query.value = query }

    fun setSort(sort: BookSort) {
        app.settings.librarySort = sort
        _sort.value = sort
    }

    // -----------------------------------------------------------------------
    // Changes as they happen on the server

    private var liveJob: Job? = null
    private var readingJob: Job? = null
    private var libraryJob: Job? = null

    /** Listens to the server's changes while the app is on screen. */
    fun listen(on: Boolean) {
        liveJob?.cancel()
        _live.value = false
        if (!on || !app.settings.isConfigured) return
        liveJob = viewModelScope.launch {
            var wait = 2_000L
            var before = false
            while (true) {
                try {
                    app.api.events().collect { event ->
                        when (event) {
                            "hello" -> {
                                _live.value = true
                                wait = 2_000L
                                // What happened while the connection was down
                                if (before) { readingChanged(); libraryChanged() }
                                before = true
                            }
                            "progress", "marks" -> readingChanged()
                            "annotations" -> _noteChanges.update { it + 1 }
                            "library" -> libraryChanged()
                            "resync" -> { readingChanged(); libraryChanged(); _noteChanges.update { it + 1 } }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
                _live.value = false
                delay(wait)
                wait = (wait * 2).coerceAtMost(60_000L)
            }
        }
    }

    // Several changes in a row are read once
    private fun readingChanged() {
        if (readingJob?.isActive == true) return
        readingJob = viewModelScope.launch {
            delay(500)
            app.sync.refreshLibrary()
            _activity.update { it + 1 }
            _detail.value?.let { loadProgress(it) }
        }
    }

    private fun libraryChanged() {
        if (libraryJob?.isActive == true) return
        libraryJob = viewModelScope.launch {
            delay(1_000)
            refreshCatalog()
        }
    }

    /** Positions and finished marks of the whole library, for the library and the books here. */
    private fun refreshLibrary() {
        if (!app.settings.isConfigured) return
        viewModelScope.launch { app.sync.refreshLibrary() }
    }

    /** Reads the library again (pull to refresh). */
    fun refresh() {
        refreshCatalog(quiet = false)
        refreshLibrary()
    }

    // -----------------------------------------------------------------------
    // Book details

    fun showDetail(book: CatalogBook, tab: DetailTab = DetailTab.Info) = showDetail(Detail(book.id, book.document, tab))

    fun showDetail(book: LocalBook) = showDetail(Detail(book.id, book.document))

    /** The details of a book of the library known by its path; nothing if it is no longer there. */
    fun showDetail(path: String) {
        _catalog.value.byPath(path)?.let { showDetail(it) }
    }

    private fun showDetail(detail: Detail) {
        if (_detail.value?.document != detail.document) _progress.value = null
        _detail.value = detail
        viewModelScope.launch { loadProgress(detail) }
    }

    private suspend fun loadProgress(detail: Detail) {
        val document = detail.document ?: return
        val answer = runCatching { app.api.bookProgress(document) }.getOrNull() ?: return
        // Finished or not as marked on any device
        answer.mark?.let { app.store.adoptMarks(mapOf(document to it)) }
        if (_detail.value?.document == document) _progress.value = answer
    }

    fun closeDetail() {
        _detail.value = null
    }

    /** The copy of a book on this device, if there is one. */
    private fun local(book: CatalogBook): LocalBook? = LocalIndex(books.value).of(book)

    /** Opens a book, downloading it first when it is not on this device. */
    fun read(book: CatalogBook, open: (LocalBook) -> Unit) {
        local(book)?.let(open) ?: download(book, open)
    }

    fun download(book: CatalogBook, open: ((LocalBook) -> Unit)? = null) =
        download(book.toEntry(app.settings.serverUrl), open, book.coverVersion)

    fun download(books: Collection<CatalogBook>) {
        val index = LocalIndex(this.books.value)
        books.filter { index.of(it) == null }.forEach { download(it) }
    }

    /** At most a few at once: a whole shelf can be picked. */
    private val downloadSlots = Semaphore(3)

    // -----------------------------------------------------------------------
    // Downloads

    /** Downloads a book and, with [open], opens it when it is ready. */
    fun download(entry: Entry, open: ((LocalBook) -> Unit)? = null, coverVersion: String? = null) {
        val acquisition = entry.acquisition ?: return
        if (_downloads.value.containsKey(entry.id)) return
        _downloads.value = _downloads.value + (entry.id to 0f)
        jobs[entry.id] = viewModelScope.launch {
            try {
              downloadSlots.withPermit {
                val base = sha1(entry.id).take(16)
                val ext = extension(acquisition.url, acquisition.type)
                val file = File(app.store.booksDir, "$base.$ext")
                app.api.download(acquisition.url, file) { p -> _downloads.value = _downloads.value + (entry.id to p) }
                val cover = (entry.coverUrl ?: entry.thumbnailUrl)?.let { url ->
                    runCatching {
                        val coverFile = File(app.store.booksDir, "$base.cover")
                        app.api.download(url, coverFile) {}
                        coverFile.name
                    }.getOrNull()
                }
                val document = withContext(Dispatchers.IO) { partialMd5(file) }
                val book = LocalBook(
                    id = entry.id,
                    title = entry.title,
                    authors = entry.authors,
                    fileName = file.name,
                    mediaType = acquisition.type,
                    document = document,
                    coverFile = cover,
                    summary = entry.summary,
                    format = acquisition.format ?: ext.uppercase(),
                    sizeBytes = file.length(),
                    meta = entry.meta,
                    coverVersion = coverVersion.takeIf { cover != null },
                )
                // The same book already on this device under another id (it was moved or renamed on
                // the server): it becomes this one, so there are not two copies with two marks
                app.store.books.value.firstOrNull { it.document == document && it.id != entry.id }?.let { old ->
                    app.store.changeId(old.id, entry.id)
                    if (old.fileName != book.fileName) app.store.file(old).delete()
                }
                app.store.addBook(book)
                // Where it was left on other devices
                runCatching { app.sync.start(document) }
                if (open != null) open(app.store.book(book.id) ?: book)
                else _messages.value = Notice(text.getString(R.string.downloaded, book.title), R.string.read, book = book)
              }
            } catch (e: CancellationException) {
                app.store.booksDir.listFiles()?.filter { it.name.startsWith(sha1(entry.id).take(16)) }?.forEach { it.delete() }
                _messages.value = Notice(text.getString(R.string.download_cancelled))
                throw e
            } catch (e: Exception) {
                _messages.value = Notice(text.describe(e), R.string.retry, retry = entry)
            } finally {
                _downloads.value = _downloads.value - entry.id
                jobs.remove(entry.id)
            }
        }
    }

    // -----------------------------------------------------------------------
    // Adding books to the server

    /** Opens the upload sheet for files picked here or shared from another app. */
    fun prepareUpload(uris: List<android.net.Uri>) {
        if (uris.isEmpty() || _upload.value?.running == true) return
        viewModelScope.launch {
            val files = withContext(Dispatchers.IO) { uris.distinct().map { describeFile(it) } }
            _upload.value = Upload(files, currentFolder())
        }
    }

    private fun describeFile(uri: android.net.Uri): UploadFile {
        var name: String? = null
        var size = -1L
        runCatching {
            text.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    val s = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (n >= 0) name = c.getString(n)
                    if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                }
            }
        }
        val fallback = uri.lastPathSegment?.substringAfterLast('/') ?: "book"
        return UploadFile(uri, (name ?: fallback).replace('/', '_'), size)
    }

    fun setUploadFolder(folder: String) {
        _upload.value = _upload.value?.copy(folder = folder)
    }

    fun closeUpload() {
        if (_upload.value?.running != true) _upload.value = null
    }

    fun startUpload() {
        val upload = _upload.value ?: return
        if (upload.running) return
        _upload.value = upload.copy(running = true, finished = false)
        viewModelScope.launch {
            var saved = 0
            for (file in upload.files) {
                if (!file.supported || file.done) continue
                fun change(f: (UploadFile) -> UploadFile) {
                    _upload.value = _upload.value?.let { u -> u.copy(files = u.files.map { if (it.uri == file.uri) f(it) else it }) }
                }
                change { it.copy(progress = 0f, error = null) }
                try {
                    app.api.upload(
                        upload.folder, file.name, file.size,
                        open = { text.contentResolver.openInputStream(file.uri) ?: throw java.io.IOException(text.getString(R.string.upload_unreadable)) },
                        onProgress = { p -> change { it.copy(progress = p) } },
                    )
                    saved++
                    change { it.copy(progress = null, done = true) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    change { it.copy(progress = null, error = text.describe(e)) }
                }
            }
            val now = _upload.value ?: return@launch
            val failed = now.files.any { it.supported && !it.done }
            // Show the new books where the catalog is open, and the new counts of its folders
            if (saved > 0) reloadAll()
            if (failed) {
                _upload.value = now.copy(running = false, finished = true)
            } else {
                _upload.value = null
                val where = upload.folder.ifEmpty { text.getString(R.string.library_top) }
                _messages.value = Notice(text.resources.getQuantityString(R.plurals.uploaded_count, saved, saved, where))
            }
        }
    }

    /** Saves a web page shared from another app (a browser, a news app) as an article on the server. */
    fun saveArticle(shared: String) {
        if (!app.settings.isConfigured) {
            _messages.value = Notice(text.getString(R.string.article_not_connected))
            return
        }
        _messages.value = Notice(text.getString(R.string.article_saving))
        viewModelScope.launch {
            try {
                val saved = app.api.saveArticle(shared)
                val title = saved.title.ifEmpty { saved.path.substringAfterLast('/').substringBeforeLast('.') }
                _messages.value = Notice(text.getString(if (saved.existing) R.string.article_existing else R.string.article_saved, title))
                if (!saved.existing) reloadAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.value = Notice(text.getString(R.string.article_failed, text.describe(e)))
            }
        }
    }

    /** Marks a book as finished or not, here and (when possible) on the server for every device. */
    fun setFinished(book: LocalBook, finished: Boolean) = app.sync.setFinished(book.id, finished)

    /** Marks books of the library as finished or not on every device, whether they are on this one or not. */
    fun setFinished(list: Collection<CatalogBook>, finished: Boolean) {
        val index = LocalIndex(books.value)
        val (here, elsewhere) = list.partition { index.of(it) != null }
        here.forEach { app.sync.setFinished(index.of(it)!!.id, finished) }
        if (elsewhere.isEmpty()) return
        viewModelScope.launch {
            try {
                if (finished) app.api.markBooks(elsewhere.map { it.path }, ReadMark.READ)
                else {
                    // As for the books here: without the mark, a book goes by how far it was read,
                    // unless that is the end of it
                    val at = app.sync.library.value?.books.orEmpty().associate { it.path to (it.current?.percentage ?: 0.0) }
                    val (ended, rest) = elsewhere.partition { (at[it.path] ?: 0.0) >= LocalBook.FINISHED_AT }
                    if (ended.isNotEmpty()) app.api.markBooks(ended.map { it.path }, ReadMark.UNREAD)
                    if (rest.isNotEmpty()) app.api.markBooks(rest.map { it.path }, null)
                }
                app.sync.refreshLibrary()
                _detail.value?.let { loadProgress(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.value = Notice(text.describe(e))
            }
        }
    }

    // -----------------------------------------------------------------------
    // Files on the server

    /** Renames a book's file; its extension stays. */
    fun rename(book: CatalogBook, name: String) {
        viewModelScope.launch {
            try {
                val path = app.api.renameBook(book.path, name.trim())
                follow(book, path)
                _messages.value = Notice(text.getString(R.string.book_renamed, path.substringAfterLast('/')))
                reloadAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.value = Notice(text.describe(e))
            }
        }
    }

    /** What is known of a book goes on under its new path: its copy here, its details, the list. */
    private fun follow(book: CatalogBook, path: String) {
        val moved = book.copy(path = path, folder = path.substringBeforeLast('/', ""))
        app.store.changeId(book.id, moved.id)
        _detail.update { if (it?.bookId == book.id) it.copy(bookId = moved.id) else it }
        _catalog.update { state -> state.copy(books = state.books.map { if (it.path == book.path) moved else it }) }
    }

    /** Deletes books from the server; the copies on this device stay. */
    fun deleteFromServer(list: Collection<CatalogBook>, onDone: () -> Unit = {}) {
        viewModelScope.launch {
            try {
                val result = app.api.deleteBooks(list.map { it.path })
                val gone = result.deleted.toSet()
                val open = _detail.value
                if (open != null && list.any { it.id == open.bookId && it.path in gone }) closeDetail()
                _catalog.update { state -> state.copy(books = state.books.filterNot { it.path in gone }) }
                val n = result.deleted.size
                _messages.value = Notice(
                    listOfNotNull(
                        if (n > 0) text.resources.getQuantityString(R.plurals.server_deleted, n, n) else null,
                        result.failed.size.takeIf { it > 0 }?.let { text.resources.getQuantityString(R.plurals.server_delete_failed, it, it) },
                    ).joinToString(" · "),
                )
                reloadAll()
                onDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.value = Notice(text.describe(e))
            }
        }
    }

    /** After a book's details were edited: the list, and its copy here, say the new ones. */
    fun edited() = refreshCatalog()

    fun say(message: String) { _messages.value = Notice(message) }

    // -----------------------------------------------------------------------
    // Folders on the server

    /** The library's folders, for choosing where a book goes; null while they load. */
    val folders: StateFlow<List<ServerFolder>?> = _catalog.map { it.folders }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Makes sure the folders to choose from are the server's of now. */
    fun loadFolders() {
        viewModelScope.launch {
            try {
                val folders = app.api.folders()
                _catalog.update { it.copy(folders = folders) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.value = Notice(text.describe(e))
                _catalog.update { it.copy(folders = it.folders ?: emptyList()) }
            }
        }
    }

    /** The folder open in the library, "" for its top or on any other shelf. */
    fun currentFolder(): String = (_shelves.value.last() as? Shelf.Folder)?.path.orEmpty()

    /** Creates a folder inside [parent] ("" for the top). */
    fun createFolder(name: String, parent: String = currentFolder()) {
        viewModelScope.launch {
            try {
                val path = app.api.createFolder(parent, name.trim())
                _messages.value = Notice(text.getString(R.string.folder_created, path))
                loadFolders()
                refreshCatalog()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.value = Notice(text.describe(e))
            }
        }
    }

    /** Moves books of the library into [folder] ("" for the top), creating the folder if it is new. */
    fun moveToFolder(list: Collection<CatalogBook>, folder: String) {
        val byPath = list.associateBy { it.path }
        if (byPath.isEmpty()) return
        val target = folder.trim().trim('/')
        viewModelScope.launch {
            try {
                val result = app.api.moveBooks(byPath.keys.toList(), target)
                // Older servers do not say where each book went: it keeps its name
                val moves = result.paths.ifEmpty {
                    byPath.keys.map { path ->
                        MovedPath(path, listOf(result.folder, path.substringAfterLast('/')).filter { it.isNotEmpty() }.joinToString("/"))
                    }.take(result.moved)
                }
                for (move in moves) byPath[move.from]?.let { follow(it, move.to) }
                val done = moves.size
                val where = result.folder.ifEmpty { text.getString(R.string.library_top) }
                val message = when {
                    done == 1 && byPath.size == 1 && result.folder.isEmpty() -> text.getString(R.string.moved_to_top, list.first().shownTitle)
                    done == 1 && byPath.size == 1 -> text.getString(R.string.moved_to_folder, list.first().shownTitle, result.folder)
                    else -> text.resources.getQuantityString(R.plurals.moved_count, done, done, where)
                }
                val failed = result.failed.size
                _messages.value = Notice(
                    if (failed == 0) message
                    else message + " · " + text.resources.getQuantityString(R.plurals.move_failed_count, failed, failed),
                )
                reloadAll()
            } catch (e: Exception) {
                _messages.value = Notice(text.describe(e))
            }
        }
    }

    /** Renames a folder of the library where it is. */
    fun renameFolder(path: String, name: String) = changeFolder(path) {
        val to = app.api.renameFolder(path, name.trim())
        text.getString(R.string.folder_renamed, to.substringAfterLast('/')) to to
    }

    /**
     * Moves a folder, with everything in it, into [parent] ("" for the top). A
     * name that is not a folder yet creates it first, as moving books does.
     */
    fun moveFolder(path: String, parent: String) = changeFolder(path) {
        val target = parent.trim().trim('/')
        val existing = folders.value.orEmpty().any { it.path == target }
        val into = if (target.isEmpty() || existing) target else app.api.createFolder("", target)
        val to = app.api.moveFolder(path, into)
        val name = path.substringAfterLast('/')
        (if (into.isEmpty()) text.getString(R.string.moved_to_top, name) else text.getString(R.string.moved_to_folder, name, into)) to to
    }

    /** Deletes an empty folder of the library. */
    fun deleteFolder(path: String) = changeFolder(path) {
        app.api.deleteFolder(path)
        text.getString(R.string.folder_deleted, path.substringAfterLast('/')) to null
    }

    /** Runs a change of a folder that answers a message and its new path (null when it is gone). */
    private fun changeFolder(path: String, change: suspend () -> Pair<String, String?>) {
        viewModelScope.launch {
            try {
                val (message, to) = change()
                if (to != null && to != path) app.store.folderMoved(path, to)
                // A folder open on screen, or one inside it, goes on under its new path; a deleted one closes
                _shelves.update { list ->
                    list.mapNotNull { shelf ->
                        val open = (shelf as? Shelf.Folder)?.path
                        if (open == null || (open != path && !open.startsWith("$path/"))) shelf
                        else to?.let { Shelf.Folder(it + open.removePrefix(path)) }
                    }
                }
                _messages.value = Notice(message)
                reloadAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.value = Notice(text.describe(e))
            }
        }
    }

    /** Reads the library again after a change made here. */
    private fun reloadAll() {
        refreshCatalog()
        refreshLibrary()
    }

    // -----------------------------------------------------------------------
    // Reading statistics

    fun openPage(page: Page) { _page.value = page }

    fun closePage() { _page.value = null }

    private var statsJob: Job? = null

    fun setStatsRange(range: StatsRange) {
        app.settings.statsRange = range
        loadStats()
    }

    /** Fetches the statistics, keeping the last ones (shown offline) if the server cannot be reached. */
    fun loadStats() {
        if (!app.settings.isConfigured) return
        statsJob?.cancel()
        val range = app.settings.statsRange
        _stats.update { it.copy(loading = true, error = null) }
        statsJob = viewModelScope.launch {
            try {
                val stats = app.api.stats(range)
                val cached = CachedStats(stats, System.currentTimeMillis(), range)
                withContext(Dispatchers.IO) { runCatching { app.store.saveStats(cached) } }
                _stats.value = StatsState(stats, cached.fetchedAt, range = range)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _stats.update { it.copy(loading = false, error = text.describe(e)) }
            }
        }
    }

    fun cancelDownload(id: String) {
        jobs[id]?.cancel()
    }

    fun delete(book: LocalBook) {
        app.store.removeBook(book)
        _messages.value = Notice(text.getString(R.string.removed, book.title))
    }

    fun delete(ids: Collection<String>) {
        val gone = books.value.filter { it.id in ids }
        gone.forEach { app.store.removeBook(it) }
        _messages.value = Notice(text.resources.getQuantityString(R.plurals.removed_count, gone.size, gone.size))
    }

    fun setFinishedHere(ids: Collection<String>, finished: Boolean) = ids.forEach { app.sync.setFinished(it, finished) }

    fun deleteAll() {
        books.value.forEach { app.store.removeBook(it) }
    }

    fun syncNow() {
        viewModelScope.launch { app.sync.flush() }
    }

    // -----------------------------------------------------------------------
    // Updates of the app, from the server's channel

    private val _update = MutableStateFlow(UpdateState())
    val update: StateFlow<UpdateState> = _update.asStateFlow()
    private var updateJob: Job? = null

    /**
     * Asks the server for a newer version: on its own at most every few hours, and offering it
     * unless "Later" was pressed in the last days; [manual] (from Settings) always asks and says
     * when there is none.
     */
    fun checkForUpdate(manual: Boolean = false) {
        val settings = app.settings
        if (!settings.isConfigured || updateJob?.isActive == true) return
        val now = System.currentTimeMillis()
        if (!manual && now - settings.updateCheckedAt in 0 until io.github.danielpereod.opdshelf.data.UPDATE_CHECK_EVERY_MS) return
        updateJob = viewModelScope.launch {
            _update.update { it.copy(checking = manual) }
            try {
                val offered = app.api.versions().android
                settings.updateCheckedAt = now
                val newer = io.github.danielpereod.opdshelf.data.isNewer(
                    offered, io.github.danielpereod.opdshelf.BuildConfig.VERSION_CODE.toLong(), text.packageName,
                )
                val ask = newer && (manual || io.github.danielpereod.opdshelf.data.shouldAsk(settings.updateSnoozedAt, now))
                _update.value = UpdateState(offer = offered.takeIf { newer }, ask = ask)
                if (manual && !newer) _messages.value = Notice(text.getString(R.string.up_to_date))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _update.update { it.copy(checking = false) }
                if (manual) _messages.value = Notice(text.getString(R.string.update_check_failed, text.describe(e)))
            }
        }
    }

    /** "Later": not asked again on its own for a few days; Settings still offers it. */
    fun updateLater() {
        app.settings.updateSnoozedAt = System.currentTimeMillis()
        _update.update { it.copy(ask = false) }
    }

    /** Downloads the new version from the server and hands it to the system installer. */
    fun startUpdate() {
        if (_update.value.progress != null) return
        updateJob?.cancel()
        _update.update { it.copy(ask = false, progress = 0f, checking = false) }
        updateJob = viewModelScope.launch {
            try {
                val file = io.github.danielpereod.opdshelf.data.updateFile(text)
                app.api.download(app.api.url("/apps/opdshelf.apk"), file) { p -> _update.update { it.copy(progress = p) } }
                _update.update { it.copy(progress = null) }
                if (!io.github.danielpereod.opdshelf.data.installUpdate(text, file)) {
                    file.delete()
                    _messages.value = Notice(text.getString(R.string.update_invalid))
                }
            } catch (e: CancellationException) {
                _update.update { it.copy(progress = null) }
                throw e
            } catch (e: Exception) {
                _update.update { it.copy(progress = null) }
                _messages.value = Notice(text.getString(R.string.update_failed, text.describe(e)))
            }
        }
    }

    fun cancelUpdate() {
        updateJob?.cancel()
        _update.update { it.copy(progress = null) }
    }

    fun messageShown() {
        _messages.value = null
    }

    private fun sha1(value: String): String =
        MessageDigest.getInstance("SHA-1").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun extension(url: String, type: String): String {
        val fromUrl = url.substringBefore('?').substringAfterLast('/').substringAfterLast('.', "").lowercase()
        if (fromUrl.isNotEmpty() && fromUrl.length <= 5) return fromUrl
        return when (type.substringBefore(';')) {
            "application/epub+zip" -> "epub"
            "application/pdf" -> "pdf"
            "application/vnd.comicbook+zip", "application/x-cbz" -> "cbz"
            else -> "bin"
        }
    }
}
