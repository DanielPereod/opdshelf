package io.github.danielpereod.opdshelf.ui

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.danielpereod.opdshelf.R
import io.github.danielpereod.opdshelf.app
import io.github.danielpereod.opdshelf.data.Entry
import io.github.danielpereod.opdshelf.data.Feed
import io.github.danielpereod.opdshelf.data.LocalBook
import io.github.danielpereod.opdshelf.data.CachedStats
import io.github.danielpereod.opdshelf.data.Position
import io.github.danielpereod.opdshelf.data.ReadingStats
import io.github.danielpereod.opdshelf.data.RemoteReading
import io.github.danielpereod.opdshelf.data.ServerFolder
import io.github.danielpereod.opdshelf.data.byPath
import io.github.danielpereod.opdshelf.data.movedTo
import io.github.danielpereod.opdshelf.data.serverPath
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import io.github.danielpereod.opdshelf.data.partialMd5
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest

data class FeedState(
    val url: String,
    /** Shown instead of the feed's own title, e.g. for search results. */
    val label: String? = null,
    val feed: Feed? = null,
    val loading: Boolean = true,
    val loadingMore: Boolean = false,
    val error: String? = null,
    /** Read again while the old content stays on screen (pull to refresh, after a change). */
    val refreshing: Boolean = false,
)

/** The reading statistics: the last ones fetched (also offline) and how fetching the next goes. */
data class StatsState(
    val stats: ReadingStats? = null,
    /** When [stats] came from the server, in milliseconds. */
    val fetchedAt: Long = 0,
    val loading: Boolean = false,
    val error: String? = null,
)

/** The ways into the catalog offered above it, as paths of OPDShelf's OPDS feeds. */
enum class Section(@StringRes val label: Int, val path: String) {
    Recent(R.string.section_recent, "/opds/books"),
    Title(R.string.section_title, "/opds/books?sort=name-asc"),
    Authors(R.string.section_authors, "/opds/authors"),
    Series(R.string.section_series, "/opds/series"),
    Folders(R.string.section_folders, "/opds/folders"),
    Articles(R.string.section_articles, "/opds/articles"),
}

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

/** The book whose details are open: from the catalog, or only on this device. */
data class Detail(val entry: Entry?, val bookId: String)

class LibraryViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application.app

    private val _section = MutableStateFlow(Section.Recent)
    val section: StateFlow<Section> = _section.asStateFlow()

    /** The feeds opened inside the section, the last one on screen. */
    private val _stack = MutableStateFlow<List<FeedState>>(emptyList())
    val stack: StateFlow<List<FeedState>> = _stack.asStateFlow()

    /** Download progress by entry id, from 0 to 1. */
    private val _downloads = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloads: StateFlow<Map<String, Float>> = _downloads.asStateFlow()

    private val _messages = MutableStateFlow<Notice?>(null)
    val messages: StateFlow<Notice?> = _messages.asStateFlow()

    /** Running downloads, to cancel them. */
    private val jobs = mutableMapOf<String, kotlinx.coroutines.Job>()

    private val _detail = MutableStateFlow<Detail?>(null)
    val detail: StateFlow<Detail?> = _detail.asStateFlow()

    /** The server's latest position of the book in the details, to say where it was left. */
    private val _remote = MutableStateFlow<Position?>(null)
    val remote: StateFlow<Position?> = _remote.asStateFlow()

    private val _upload = MutableStateFlow<Upload?>(null)
    val upload: StateFlow<Upload?> = _upload.asStateFlow()

    val books = app.store.books
    val syncStatus = app.sync.status

    /** How far each book of the library was read on any device, by path; empty until known. */
    val remoteReading: StateFlow<Map<String, RemoteReading>> = app.sync.library
        .map { it?.byPath().orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    private val _stats = MutableStateFlow(app.store.cachedStats()?.let { StatsState(it.stats, it.fetchedAt) } ?: StatsState())
    val stats: StateFlow<StatsState> = _stats.asStateFlow()

    private val _statsOpen = MutableStateFlow(false)
    /** Whether the statistics screen is open, over the tabs like a book's details. */
    val statsOpen: StateFlow<Boolean> = _statsOpen.asStateFlow()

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

    fun openRoot() {
        selectSection(_section.value)
        refreshLibrary()
    }

    /** Positions and finished marks of the whole library, for Explore and the books here. */
    private fun refreshLibrary() {
        if (!app.settings.isConfigured) return
        viewModelScope.launch { app.sync.refreshLibrary() }
    }

    fun selectSection(section: Section) {
        if (!app.settings.isConfigured) return
        _section.value = section
        _stack.value = emptyList()
        open(app.api.url(section.path))
    }

    fun open(url: String, label: String? = null) {
        _stack.value = _stack.value + FeedState(url, label)
        load(url)
    }

    fun search(query: String) {
        val template = _stack.value.firstOrNull()?.feed?.searchUrl ?: app.api.url("/opds/search?q={searchTerms}")
        // A new search replaces the previous results instead of piling up
        if (_stack.value.lastOrNull()?.label != null && _stack.value.size > 1) _stack.value = _stack.value.dropLast(1)
        open(template.replace("{searchTerms}", URLEncoder.encode(query, "UTF-8")), text.getString(R.string.results_for, query))
    }

    fun back(): Boolean {
        if (_stack.value.size <= 1) return false
        _stack.value = _stack.value.dropLast(1)
        return true
    }

    fun retry() {
        _stack.value.lastOrNull()?.let { load(it.url) }
    }

    /** Reads the feed on screen again, keeping it shown meanwhile (pull to refresh). */
    fun refresh() {
        val state = _stack.value.lastOrNull() ?: return
        if (state.feed == null) load(state.url) else refresh(state.url)
        refreshLibrary()
    }

    private fun refresh(url: String) {
        update(url) { it.copy(refreshing = true) }
        viewModelScope.launch {
            try {
                val feed = app.api.feed(url)
                update(url) { it.copy(feed = feed, refreshing = false, error = null) }
            } catch (e: Exception) {
                update(url) { it.copy(refreshing = false) }
                // What was there stays; only the feed on screen says so
                if (_stack.value.lastOrNull()?.url == url) _messages.value = Notice(text.describe(e))
            }
        }
    }

    private fun load(url: String) {
        update(url) { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            try {
                val feed = app.api.feed(url)
                update(url) { it.copy(feed = feed, loading = false) }
            } catch (e: Exception) {
                update(url) { it.copy(loading = false, error = text.describe(e)) }
            }
        }
    }

    /** Appends the next page of the current feed. */
    fun loadMore() {
        val state = _stack.value.lastOrNull() ?: return
        val next = state.feed?.nextUrl ?: return
        if (state.loadingMore) return
        update(state.url) { it.copy(loadingMore = true) }
        viewModelScope.launch {
            try {
                val page = app.api.feed(next)
                update(state.url) {
                    it.copy(feed = it.feed?.copy(entries = it.feed.entries + page.entries, nextUrl = page.nextUrl), loadingMore = false)
                }
            } catch (e: Exception) {
                update(state.url) { it.copy(loadingMore = false) }
                _messages.value = Notice(text.describe(e))
            }
        }
    }

    private fun update(url: String, change: (FeedState) -> FeedState) {
        _stack.value = _stack.value.map { if (it.url == url) change(it) else it }
    }

    // -----------------------------------------------------------------------
    // Book details

    fun showDetail(entry: Entry?, bookId: String) {
        _detail.value = Detail(entry, bookId)
        _remote.value = null
        val book = app.store.book(bookId) ?: return
        viewModelScope.launch {
            val answer = runCatching { app.api.bookProgress(book.document) }.getOrNull()
            // Finished or not as marked on any device
            answer?.mark?.let { app.store.adoptMarks(mapOf(book.document to it)) }
            _remote.value = answer?.current
        }
    }

    fun closeDetail() {
        _detail.value = null
    }

    // -----------------------------------------------------------------------
    // Downloads

    fun download(entry: Entry, onDone: (LocalBook) -> Unit = {}) {
        val acquisition = entry.acquisition ?: return
        if (_downloads.value.containsKey(entry.id)) return
        _downloads.value = _downloads.value + (entry.id to 0f)
        jobs[entry.id] = viewModelScope.launch {
            try {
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
                if (_detail.value?.bookId == book.id) showDetail(entry, book.id)
                _messages.value = Notice(text.getString(R.string.downloaded, book.title), R.string.read, book = book)
                onDone(book)
            } catch (e: kotlinx.coroutines.CancellationException) {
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
            _upload.value = Upload(files, currentFolder() ?: "")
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
                } catch (e: kotlinx.coroutines.CancellationException) {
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
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.value = Notice(text.getString(R.string.article_failed, text.describe(e)))
            }
        }
    }

    /** Marks a book as finished or not, here and (when possible) on the server for every device. */
    fun setFinished(book: LocalBook, finished: Boolean) = app.sync.setFinished(book.id, finished)

    // -----------------------------------------------------------------------
    // Folders on the server

    /** The library's folders, for choosing where a book goes; null while they load. */
    private val _folders = MutableStateFlow<List<ServerFolder>?>(null)
    val folders: StateFlow<List<ServerFolder>?> = _folders.asStateFlow()

    fun loadFolders() {
        _folders.value = null
        viewModelScope.launch {
            _folders.value = try {
                app.api.folders()
            } catch (e: Exception) {
                _messages.value = Notice(text.describe(e))
                emptyList()
            }
        }
    }

    /** The folder open in the Folders section, "" at its top; null anywhere else. */
    fun currentFolder(stack: List<FeedState> = _stack.value): String? {
        val state = stack.lastOrNull() ?: return null
        if (_section.value != Section.Folders || state.label != null) return null
        val segments = state.url.toHttpUrlOrNull()?.pathSegments ?: return null
        val at = segments.indexOf("folders")
        if (at < 0 || segments.getOrNull(at - 1) != "opds") return null
        return segments.drop(at + 1).filter { it.isNotEmpty() }.joinToString("/")
    }

    /** Creates a folder inside the one open, or at the top. */
    fun createFolder(name: String) {
        val parent = currentFolder() ?: ""
        viewModelScope.launch {
            try {
                val path = app.api.createFolder(parent, name.trim())
                _messages.value = Notice(text.getString(R.string.folder_created, path))
                reloadAll()
            } catch (e: Exception) {
                _messages.value = Notice(text.describe(e))
            }
        }
    }

    /** Moves a book of the catalog into [folder] ("" for the top), creating the folder if it is new. */
    fun moveToFolder(entry: Entry, folder: String) = moveToFolder(listOf(entry), folder)

    /** Moves books of the catalog into [folder] ("" for the top), creating the folder if it is new. */
    fun moveToFolder(entries: List<Entry>, folder: String) {
        val byPath = entries.mapNotNull { e -> e.serverPath?.let { it to e } }.toMap()
        if (byPath.isEmpty()) return
        val target = folder.trim().trim('/')
        viewModelScope.launch {
            try {
                val result = app.api.moveBooks(byPath.keys.toList(), target)
                // Older servers do not say where each book went: it keeps its name
                val moves = result.paths.ifEmpty {
                    byPath.keys.map { path ->
                        io.github.danielpereod.opdshelf.data.MovedPath(
                            path, listOf(result.folder, path.substringAfterLast('/')).filter { it.isNotEmpty() }.joinToString("/"),
                        )
                    }.take(result.moved)
                }
                for (move in moves) {
                    val entry = byPath[move.from] ?: continue
                    val moved = entry.movedTo(move.from, move.to)
                    // The copy on this device stays tied to the book
                    app.store.changeId(entry.id, moved.id)
                    if (_detail.value?.bookId == entry.id) _detail.value = Detail(moved, moved.id)
                }
                val done = moves.size
                val where = result.folder.ifEmpty { text.getString(R.string.library_top) }
                val message = when {
                    done == 1 && entries.size == 1 && result.folder.isEmpty() -> text.getString(R.string.moved_to_top, entries[0].title)
                    done == 1 && entries.size == 1 -> text.getString(R.string.moved_to_folder, entries[0].title, result.folder)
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
        val existing = _folders.value.orEmpty().any { it.path == target }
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
                _messages.value = Notice(message)
                reloadAll()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.value = Notice(text.describe(e))
            }
        }
    }

    /** Folder counts and contents change after a move, so every open feed is read again, staying on screen meanwhile. */
    private fun reloadAll() {
        _stack.value.forEach { if (it.feed == null) load(it.url) else refresh(it.url) }
        refreshLibrary()
    }

    // -----------------------------------------------------------------------
    // Reading statistics

    fun openStats() {
        _statsOpen.value = true
        loadStats()
    }

    fun closeStats() {
        _statsOpen.value = false
    }

    /** Fetches the statistics, keeping the last ones (shown offline) if the server cannot be reached. */
    fun loadStats() {
        if (!app.settings.isConfigured || _stats.value.loading) return
        _stats.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            try {
                val stats = app.api.stats()
                val cached = CachedStats(stats, System.currentTimeMillis())
                withContext(Dispatchers.IO) { runCatching { app.store.saveStats(cached) } }
                _stats.value = StatsState(stats, cached.fetchedAt)
            } catch (e: kotlinx.coroutines.CancellationException) {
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

    fun setFinished(ids: Collection<String>, finished: Boolean) = ids.forEach { app.sync.setFinished(it, finished) }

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
    private var updateJob: kotlinx.coroutines.Job? = null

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
            } catch (e: kotlinx.coroutines.CancellationException) {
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
            } catch (e: kotlinx.coroutines.CancellationException) {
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
