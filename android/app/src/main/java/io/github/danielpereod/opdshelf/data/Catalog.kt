package io.github.danielpereod.opdshelf.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.text.Normalizer

/** A book of the server's library, as `GET /api/books` lists it. */
@Serializable
data class CatalogBook(
    /** Relative to the library's folder: "Comics/Saga 1.cbz". */
    val path: String,
    val title: String = "",
    val authors: List<String> = emptyList(),
    /** The book's id for syncing; null when the server could not read the file. */
    val document: String? = null,
    /** "" for the top. */
    val folder: String = path.substringBeforeLast('/', ""),
    val series: String? = null,
    @SerialName("series_index") val seriesIndex: String? = null,
    val language: String? = null,
    val publisher: String? = null,
    val date: String? = null,
    val identifier: String? = null,
    val description: String? = null,
    val tags: List<String> = emptyList(),
    val format: String = "",
    val mime: String = "",
    val size: Long = 0,
    /** When its file last changed, in Unix seconds: when it was added. */
    val modified: Long = 0,
    @SerialName("is_article") val isArticle: Boolean = false,
    /** Its details were edited in OPDShelf; null when the server does not say. */
    val edited: Boolean? = null,
    @SerialName("has_cover") val hasCover: Boolean = false,
    /** Changes with the cover, so a new one is not hidden by the kept copy. */
    @SerialName("cover_version") val coverVersion: String? = null,
) {
    /** The same id as in the OPDS feeds, which downloaded books are kept under. */
    val id: String get() = BOOK_ID + encodeLibraryPath(path)
    val fileName: String get() = path.substringAfterLast('/')
    val shownTitle: String get() = title.ifBlank { fileName.substringBeforeLast('.') }

    fun thumbUrl(server: String): String? = if (hasCover) server + "/thumb/" + encodeLibraryPath(path) + version else null
    fun coverUrl(server: String): String? = if (hasCover) server + "/cover/" + encodeLibraryPath(path) + version else null
    private val version get() = coverVersion?.let { "?v=$it" }.orEmpty()

    /** As an entry of the OPDS catalog, which downloads and moves work with. */
    fun toEntry(server: String) = Entry(
        id = id, title = shownTitle, authors = authors, summary = description, feedUrl = null,
        acquisition = Acquisition("$server/download/" + encodeLibraryPath(path), mime, size.takeIf { it > 0 }, format.ifEmpty { null }),
        thumbnailUrl = thumbUrl(server), coverUrl = coverUrl(server),
        meta = BookMeta(publisher, date, language, series, seriesIndex, tags),
        document = document,
    )
}

/** A book of an OPDS feed, for servers without `/api/books`; null for entries that are not books. */
fun Entry.toCatalogBook(isArticle: Boolean = false): CatalogBook? {
    val path = serverPath ?: return null
    return CatalogBook(
        path = path, title = title, authors = authors, document = document, series = meta.series, seriesIndex = meta.seriesIndex,
        language = meta.language, publisher = meta.publisher, date = meta.issued, description = summary, tags = meta.subjects,
        format = acquisition?.format ?: path.substringAfterLast('.', "").uppercase(), mime = acquisition?.type.orEmpty(),
        size = acquisition?.length ?: 0, isArticle = isArticle, hasCover = coverUrl != null || thumbnailUrl != null,
    )
}

/** The library as last read from [server], kept on this device to browse it offline. */
@Serializable
data class CachedCatalog(
    val server: String,
    val books: List<CatalogBook> = emptyList(),
    val folders: List<ServerFolder> = emptyList(),
    /** In milliseconds. */
    val fetchedAt: Long = 0,
)

/** The shelves of the library, those of the web panel's sidebar. */
sealed interface Shelf {
    data object All : Shelf
    data object Articles : Shelf
    data object Reading : Shelf
    data object Finished : Shelf
    data object NotStarted : Shelf
    /** Added in the last seven days. */
    data object Recent : Shelf
    /** Without author or cover. */
    data object Incomplete : Shelf
    data class Author(val name: String) : Shelf
    data class Series(val name: String) : Shelf
    data class Format(val name: String) : Shelf
    /** A folder and what is inside its subfolders; "" is the top, with only what is directly in it. */
    data class Folder(val path: String) : Shelf
}

enum class BookSort { Newest, Title, TitleDesc, Author, Progress, Size, Folder, Format }

const val RECENT_SECONDS = 7 * 24 * 60 * 60L

/** Whether [book] is on this shelf. Articles are only in Articles and in their folder. */
fun Shelf.holds(book: CatalogBook, reading: Map<String, RemoteReading>, nowSeconds: Long): Boolean = when (this) {
    Shelf.Articles -> book.isArticle
    is Shelf.Folder -> if (path.isEmpty()) book.folder.isEmpty() else book.folder == path || book.folder.startsWith("$path/")
    else -> !book.isArticle && when (this) {
        Shelf.Reading -> reading[book.path]?.finished == false
        Shelf.Finished -> reading[book.path]?.finished == true
        Shelf.NotStarted -> book.path !in reading
        Shelf.Recent -> nowSeconds - book.modified < RECENT_SECONDS
        Shelf.Incomplete -> book.authors.isEmpty() || !book.hasCover
        is Shelf.Author -> name in book.authors
        is Shelf.Series -> book.series == name
        is Shelf.Format -> book.format == name
        else -> true
    }
}

/** A name of the sidebar and how many books it has. */
data class Counted(val name: String, val count: Int)

/** How many books each shelf has, and the authors, series and formats there are. */
data class ShelfCounts(
    val all: Int = 0,
    val articles: Int = 0,
    val reading: Int = 0,
    val finished: Int = 0,
    val notStarted: Int = 0,
    val recent: Int = 0,
    val incomplete: Int = 0,
    val top: Int = 0,
    val authors: List<Counted> = emptyList(),
    val series: List<Counted> = emptyList(),
    val formats: List<Counted> = emptyList(),
)

fun shelfCounts(books: List<CatalogBook>, reading: Map<String, RemoteReading>, nowSeconds: Long): ShelfCounts {
    fun count(shelf: Shelf) = books.count { shelf.holds(it, reading, nowSeconds) }
    val own = books.filterNot { it.isArticle }
    fun names(of: (CatalogBook) -> List<String>) =
        own.flatMap { of(it).distinct() }.filter { it.isNotBlank() }.groupingBy { it }.eachCount()
            .map { Counted(it.key, it.value) }.sortedBy { sortKey(it.name) }
    return ShelfCounts(
        all = own.size, articles = books.size - own.size, reading = count(Shelf.Reading), finished = count(Shelf.Finished),
        notStarted = count(Shelf.NotStarted), recent = count(Shelf.Recent), incomplete = count(Shelf.Incomplete),
        top = count(Shelf.Folder("")),
        authors = names { it.authors }, series = names { listOfNotNull(it.series) }, formats = names { listOf(it.format) },
    )
}

private val MARKS = Regex("\\p{Mn}+")
private val DIGITS = Regex("\\d+")

/** Lower case and without accents, so "garcia" finds "García". */
fun folded(text: String): String = MARKS.replace(Normalizer.normalize(text, Normalizer.Form.NFD), "").lowercase()

/** To sort as people do: without accents or case, and "Saga 2" before "Saga 10". */
fun sortKey(text: String): String = DIGITS.replace(folded(text).trim()) { it.value.trimStart('0').padStart(12, '0') }

/** The books whose title, authors, series or path have every word of [query]. */
fun searchBooks(books: List<CatalogBook>, query: String): List<CatalogBook> {
    val words = folded(query).split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return books
    return books.filter { b ->
        val text = folded("${b.title} ${b.authors.joinToString(" ")} ${b.series.orEmpty()} ${b.path}")
        words.all { it in text }
    }
}

/** The books of [shelf] with [query] in them, in the order of [sort]. */
fun shelfBooks(
    books: List<CatalogBook>,
    shelf: Shelf,
    query: String,
    sort: BookSort,
    reading: Map<String, RemoteReading>,
    nowSeconds: Long,
): List<CatalogBook> {
    val shown = searchBooks(books.filter { shelf.holds(it, reading, nowSeconds) }, query)
    fun by(key: (CatalogBook) -> String) = shown.map { it to key(it) }.sortedBy { it.second }.map { it.first }
    fun byTitle() = by { sortKey(it.shownTitle) }
    return when (sort) {
        BookSort.Newest -> when (shelf) {
            // Where "newest" says little: the last read first, and a series in its own order
            Shelf.Reading, Shelf.Finished -> shown.sortedByDescending { reading[it.path]?.at ?: 0 }
            is Shelf.Series -> byTitle().sortedBy { it.seriesIndex?.trim()?.replace(',', '.')?.toDoubleOrNull() ?: Double.MAX_VALUE }
            else -> shown.sortedByDescending { it.modified }
        }
        BookSort.Title -> byTitle()
        BookSort.TitleDesc -> byTitle().reversed()
        // Books without an author at the end
        BookSort.Author -> byTitle().map { it to sortKey(it.authors.firstOrNull().orEmpty()) }
            .sortedWith(compareBy({ it.second.isEmpty() }, { it.second })).map { it.first }
        BookSort.Progress -> byTitle().sortedByDescending { b -> reading[b.path]?.let { if (it.finished) 1.0 else it.percentage } ?: -1.0 }
        BookSort.Size -> shown.sortedByDescending { it.size }
        BookSort.Folder -> byTitle().map { it to sortKey(it.folder) }.sortedBy { it.second }.map { it.first }
        BookSort.Format -> byTitle().sortedBy { it.format }
    }
}

/** The folders directly inside [parent] ("" for the top). */
fun List<ServerFolder>.inside(parent: String): List<ServerFolder> = filter { it.path.substringBeforeLast('/', "") == parent }

/** The folders to show in a tree where only [open] ones show what is inside. */
fun List<ServerFolder>.tree(open: Set<String>): List<ServerFolder> = filter { folder ->
    var parent = folder.path.substringBeforeLast('/', "")
    while (parent.isNotEmpty()) {
        if (parent !in open) return@filter false
        parent = parent.substringBeforeLast('/', "")
    }
    true
}

/** The folders of [books] with their counts, for servers that do not list them. */
fun foldersOf(books: List<CatalogBook>): List<ServerFolder> {
    val counts = sortedMapOf<String, Int>()
    for (book in books) {
        var path = book.folder
        while (path.isNotEmpty()) {
            counts[path] = (counts[path] ?: 0) + 1
            path = path.substringBeforeLast('/', "")
        }
    }
    return counts.map { ServerFolder(it.key, count = it.value) }
}

/**
 * Where every book is at: what the server knows ([remote], by path), with the books on this
 * device ([local]) on top, whose reading may not have been sent yet.
 */
fun readingOf(books: List<CatalogBook>, remote: Map<String, RemoteReading>, local: List<LocalBook>): Map<String, RemoteReading> {
    if (local.isEmpty()) return remote
    val index = LocalIndex(local)
    val out = remote.toMutableMap()
    for (book in books) {
        val mine = index.of(book) ?: continue
        val server = remote[book.path]
        when {
            mine.finished -> out[book.path] = RemoteReading(1.0, true, maxOf(mine.positionAt, mine.markedAt, server?.at ?: 0), server?.device.orEmpty())
            mine.percentage > 0 && mine.finishedByHand != false ->
                out[book.path] = RemoteReading(mine.percentage, false, maxOf(mine.positionAt, server?.at ?: 0), server?.device.orEmpty())
        }
    }
    return out
}

/** Finds the downloaded copy of a book by its id or, when it was moved or renamed, by its document id. */
class LocalIndex(books: List<LocalBook>) {
    private val byId = books.associateBy { it.id }
    private val byDocument = books.associateBy { it.document }

    fun of(book: CatalogBook): LocalBook? = byId[book.id] ?: book.document?.let { byDocument[it] }
}
