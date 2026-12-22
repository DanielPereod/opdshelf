package io.github.danielpereod.opdshelf.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class BooksResponse(val books: List<CatalogBook> = emptyList())

/** What the server says of itself (`GET /api/server`). */
@Serializable
data class ServerInfo(
    val version: String = "",
    val channel: String = "",
    @SerialName("books_dir") val booksDir: String = "",
    @SerialName("data_dir") val dataDir: String = "",
    val watch: Boolean = true,
    @SerialName("scan_minutes") val scanMinutes: Int = 0,
    @SerialName("read_only") val readOnly: Boolean = false,
    val auth: Boolean = true,
    /** Sent back in the changes that ask for it. */
    val csrf: String = "",
)

/** Every device that saved a reading position (`GET /api/devices`). */
@Serializable
data class DevicesResponse(
    val devices: List<SyncDevice> = emptyList(),
    @SerialName("server_time") val serverTime: Long = 0,
)

@Serializable
data class SyncDevice(
    @SerialName("device_id") val id: String = "",
    @SerialName("device") val name: String = "",
    @SerialName("last_seen") val lastSeen: Long? = null,
    /** Connected right now. */
    val live: Boolean = false,
    val connections: Int = 0,
    val positions: Int = 0,
    val books: Int = 0,
    val recent: List<DeviceBook> = emptyList(),
) {
    /** Connected, or heard from in the last minutes, at the server's time [now]. */
    fun active(now: Long): Boolean = live || (lastSeen != null && now - lastSeen < 5 * 60)
}

@Serializable
data class DeviceBook(
    val document: String = "",
    val path: String? = null,
    val title: String? = null,
    val percentage: Double = 0.0,
    val timestamp: Long = 0,
    val manual: Boolean = false,
)

enum class DeviceKind { Browser, Phone, Tablet }

/** What kind of device it is, from its name, as the web panel guesses it. */
fun deviceKind(name: String): DeviceKind {
    val n = name.lowercase()
    return when {
        Regex("chrome|firefox|safari|edge|browser|navegador").containsMatchIn(n) -> DeviceKind.Browser
        Regex("android|phone|pixel|galaxy|xiaomi|iphone|móvil|movil").containsMatchIn(n) -> DeviceKind.Phone
        else -> DeviceKind.Tablet
    }
}

/** A key other apps read the library with; the key itself is only given once. */
@Serializable
data class ApiKey(val id: String, val name: String = "", val created: Long = 0, @SerialName("last_used") val lastUsed: Long? = null)

@Serializable
internal data class ApiKeysResponse(val keys: List<ApiKey> = emptyList())

@Serializable
data class NewApiKey(val key: ApiKey, val secret: String)

/** The details of a book as they are edited: authors separated by ";", subjects by ",". */
@Serializable
data class BookFields(
    val title: String = "",
    val authors: String = "",
    val description: String = "",
    val language: String = "",
    val publisher: String = "",
    val subjects: String = "",
    val date: String = "",
    val identifier: String = "",
    val series: String = "",
    val seriesIndex: String = "",
) {
    /** With what a lookup [found]; what it does not know stays. */
    fun filledWith(found: FoundBook) = copy(
        title = found.title?.ifBlank { null } ?: title,
        authors = found.authors.joinToString("; ").ifBlank { authors },
        description = found.description?.ifBlank { null } ?: description,
        language = found.language?.ifBlank { null } ?: language,
        publisher = found.publisher?.ifBlank { null } ?: publisher,
        subjects = found.subjects.joinToString(", ").ifBlank { subjects },
        date = found.date?.ifBlank { null } ?: date,
        identifier = found.identifier.ifBlank { identifier },
    )

    /** A year, or a date as YYYY-MM-DD, or nothing. */
    val validDate: Boolean get() = date.isBlank() || Regex("""\d{4}(-\d{2}(-\d{2})?)?""").matches(date.trim())
    val validLanguage: Boolean get() = language.isBlank() || Regex("""[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*""").matches(language.trim())
}

@Serializable
data class BookEdit(
    val path: String,
    val fields: BookFields = BookFields(),
    val isbn: String? = null,
    val edited: Boolean = false,
    @SerialName("cover_url") val coverUrl: String? = null,
)

/** What becomes of the cover when an edit is saved. */
sealed interface CoverChange {
    data object Keep : CoverChange
    /** Back to the one inside the file. */
    data object FromFile : CoverChange
    /** One found by ISBN. */
    data class Found(val url: String) : CoverChange
    class Upload(val bytes: ByteArray, val type: String) : CoverChange
}

/** A book found by its ISBN in Open Library or Google Books. */
@Serializable
data class FoundBook(
    val source: String = "",
    val title: String? = null,
    val authors: List<String> = emptyList(),
    val publisher: String? = null,
    val date: String? = null,
    val description: String? = null,
    val language: String? = null,
    val subjects: List<String> = emptyList(),
    val identifier: String = "",
    val coverUrl: String? = null,
)

/** Repeated books and leftovers of the library (`GET /api/maintenance`). */
@Serializable
data class Maintenance(
    val groups: List<DuplicateGroup> = emptyList(),
    val dismissedCount: Int = 0,
    val orphans: List<Orphan> = emptyList(),
    val orphanTotal: Int = 0,
    val emptyLibrary: Boolean = false,
    /** Files that could not be read to compare them. */
    val unreadable: Int = 0,
)

@Serializable
data class DuplicateGroup(
    /** The very same file; otherwise only title and author match. */
    val same: Boolean = false,
    val key: String = "",
    val books: List<DuplicateBook> = emptyList(),
)

@Serializable
data class DuplicateBook(
    val path: String,
    val title: String = "",
    val authors: String = "",
    val format: String = "",
    val bytes: Long = 0,
    val modified: String = "",
)

/** Saved data of books that are gone: `metadata`, `covers`, `progress`, `highlights`, `bookmarks` or `marks`. */
@Serializable
data class Orphan(val what: String = "", val count: Int = 0)

@Serializable
data class DeletedBooks(val deleted: List<String> = emptyList(), val failed: List<String> = emptyList())
