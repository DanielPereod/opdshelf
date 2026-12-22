package io.github.danielpereod.opdshelf.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A `.part` file older than this is the leftover of a download that never finished. */
private const val STALE_PART_MS = 60 * 60 * 1000L

/** [reason] is the server's code for what went wrong, such as `not_empty`, when it gives one. */
class HttpError(val code: Int, message: String, val reason: String? = null) : IOException(message) {
    /**
     * OPDShelf itself refused what was sent (a 400 or 422 with its JSON error): it never will
     * take it, so it can be dropped. Any other failure (a proxy answering 403 or 404 while the
     * server restarts, a server older than the app) is to be tried again.
     */
    val rejected: Boolean get() = reason == REJECTED

    companion object {
        const val REJECTED = "rejected"
        /** The server does not know the request: it is older than the app. */
        const val OLD_SERVER = "old_server"
    }
}

val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false; coerceInputValues = true }

/** Talks to the OPDShelf server: catalog, downloads and reading positions. */
class Api(private val settings: Settings) {

    /** Sends the login only to the configured server, never to other hosts. */
    private val auth = Interceptor { chain ->
        val request = chain.request()
        val server = settings.serverUrl.toHttpUrlOrNull()
        val sameServer = server != null && request.url.host == server.host && request.url.port == server.port
        if (sameServer && settings.username.isNotEmpty()) {
            chain.proceed(
                request.newBuilder()
                    .header("Authorization", Credentials.basic(settings.username, settings.password, Charsets.UTF_8))
                    .build()
            )
        } else {
            chain.proceed(request)
        }
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(auth)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    fun url(path: String): String = settings.serverUrl + path

    suspend fun feed(url: String): Feed = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url).header("Accept", "application/atom+xml").build()).execute().use {
            if (!it.isSuccessful) throw HttpError(it.code, "${it.code} ${it.message}")
            parseFeed(it.body!!.byteStream(), it.request.url.toString())
        }
    }

    /** Downloads to [target], through a temporary file so a cut download never looks complete. */
    suspend fun download(url: String, target: File, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val tmp = File(target.parentFile, target.name + ".part")
        // What an earlier download left when the app was closed in the middle of it
        target.parentFile?.listFiles { f -> f.name.endsWith(".part") && f != tmp }
            ?.filter { System.currentTimeMillis() - it.lastModified() > STALE_PART_MS }
            ?.forEach { it.delete() }
        try {
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) throw HttpError(response.code, "${response.code} ${response.message}")
                val body = response.body!!
                val total = body.contentLength()
                tmp.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            done += n
                            if (total > 0) onProgress(done.toFloat() / total)
                        }
                    }
                }
            }
            if (!tmp.renameTo(target)) throw IOException("Cannot save ${target.name}")
        } catch (e: Throwable) {
            // A failed or cancelled download leaves nothing behind
            tmp.delete()
            throw e
        }
    }

    suspend fun getProgress(document: String): Position? = bookProgress(document).current

    /** A book's current position and its finished mark, if it has one. */
    suspend fun bookProgress(document: String): ProgressResponse = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/api/progress/$document")).build()).execute().use {
            if (!it.isSuccessful) throw HttpError(it.code, "${it.code} ${it.message}")
            json.decodeFromString(ProgressResponse.serializer(), it.body!!.string())
        }
    }

    /** Every book's current position and finished mark. */
    suspend fun libraryProgress(): LibraryProgress = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/api/progress")).build()).execute().use {
            if (!it.isSuccessful) throw HttpError(it.code, "${it.code} ${it.message}")
            json.decodeFromString(LibraryProgress.serializer(), it.body!!.string())
        }
    }

    /**
     * Marks a book (by document id) as finished or not, as of [ReadMark.at] on this
     * device. Answers the book's mark on the server afterwards: a newer one made
     * elsewhere stays.
     */
    suspend fun putMark(document: String, mark: ReadMark): ReadMark? = withContext(Dispatchers.IO) {
        val body = JsonObject(
            mapOf(
                "documents" to kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(document))),
                "state" to if (mark.cleared) JsonNull else JsonPrimitive(mark.state),
                "at" to JsonPrimitive(mark.at),
                "sent_at" to JsonPrimitive(System.currentTimeMillis() / 1000),
            )
        ).toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url(url("/api/marks")).put(body).build()).execute().use {
            val text = it.body?.string().orEmpty()
            if (!it.isSuccessful) throw failure(it.code, it.message, text)
            json.decodeFromString(MarksResponse.serializer(), text).marks[document]
        }
    }

    /** Reading statistics of every device, with the time read in [range]. */
    suspend fun stats(range: StatsRange = StatsRange.Month): ReadingStats = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/api/stats?range=${range.key}")).header("Accept", "application/json").build()).execute().use {
            if (!it.isSuccessful) throw HttpError(it.code, "${it.code} ${it.message}")
            json.decodeFromString(ReadingStats.serializer(), it.body!!.string())
        }
    }

    suspend fun putProgress(document: String, position: Position) = withContext(Dispatchers.IO) {
        // sent_at lets the server correct the timestamp when this device's clock is off
        val fields = json.encodeToJsonElement(Position.serializer(), position).jsonObject +
            ("sent_at" to JsonPrimitive(System.currentTimeMillis() / 1000))
        val body = JsonObject(fields).toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url(url("/api/progress/$document")).put(body).build()).execute().use {
            if (!it.isSuccessful) throw failure(it.code, it.message, it.body?.string().orEmpty())
        }
    }

    suspend fun getAnnotations(document: String): List<Annotation> = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/api/annotations/$document")).build()).execute().use {
            if (!it.isSuccessful) throw HttpError(it.code, "${it.code} ${it.message}")
            val answer = json.decodeFromString(AnnotationsResponse.serializer(), it.body!!.string())
            ServerClock.learn(answer.serverTime)
            answer.annotations
        }
    }

    /** Sends highlights changed here; answers every highlight of the book. */
    suspend fun putAnnotations(document: String, list: List<Annotation>): List<Annotation> = withContext(Dispatchers.IO) {
        val body = JsonObject(
            mapOf(
                "device" to JsonPrimitive(settings.deviceName),
                "device_id" to JsonPrimitive(settings.deviceId),
                "sent_at" to JsonPrimitive(System.currentTimeMillis() / 1000),
                // In this device's own clock: the server corrects the difference with `sent_at`
                "annotations" to json.encodeToJsonElement(
                    kotlinx.serialization.builtins.ListSerializer(Annotation.serializer()),
                    list.map { it.copy(updated = ServerClock.toDevice(it.updated), created = ServerClock.toDevice(it.created)) },
                ),
            )
        ).toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url(url("/api/annotations/$document")).put(body).build()).execute().use {
            val text = it.body?.string().orEmpty()
            if (!it.isSuccessful) throw failure(it.code, it.message, text)
            val answer = json.decodeFromString(AnnotationsResponse.serializer(), text)
            ServerClock.learn(answer.serverTime)
            answer.annotations
        }
    }

    /** Every highlight of the library, newest first. */
    suspend fun allHighlights(): List<LibraryHighlight> = getHighlights("/api/highlights")

    /** The day's review: a few highlights, the same all day on every device. [day] is YYYY-MM-DD. */
    suspend fun dailyReview(day: String): List<LibraryHighlight> = getHighlights("/api/highlights/review?date=$day")

    private suspend fun getHighlights(path: String): List<LibraryHighlight> = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url(path)).build()).execute().use {
            if (!it.isSuccessful) throw HttpError(it.code, "${it.code} ${it.message}")
            json.decodeFromString(HighlightsResponse.serializer(), it.body!!.string()).highlights
        }
    }

    /** Every folder of the library, sorted by path. */
    suspend fun folders(): List<ServerFolder> = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/api/folders")).build()).execute().use {
            if (!it.isSuccessful) throw HttpError(it.code, "${it.code} ${it.message}")
            json.decodeFromString(FoldersResponse.serializer(), it.body!!.string()).folders
        }
    }

    /** Creates [name] inside [parent] ("" for the top) and answers its path. */
    suspend fun createFolder(parent: String, name: String): String = withContext(Dispatchers.IO) {
        val body = JsonObject(mapOf("parent" to JsonPrimitive(parent), "name" to JsonPrimitive(name)))
            .toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url(url("/api/folders")).post(body).build()).execute().use {
            val text = it.body?.string().orEmpty()
            if (!it.isSuccessful) throw HttpError(it.code, serverError(text) ?: "${it.code} ${it.message}")
            json.decodeFromString(CreatedFolder.serializer(), text).path
        }
    }

    /** Moves books (by their path in the library) into [folder], "" for the top; it is created if needed. */
    suspend fun moveBooks(paths: List<String>, folder: String): MoveResult = withContext(Dispatchers.IO) {
        val body = JsonObject(
            mapOf(
                "paths" to kotlinx.serialization.json.JsonArray(paths.map { JsonPrimitive(it) }),
                "folder" to JsonPrimitive(folder),
            )
        ).toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url(url("/api/books/move")).post(body).build()).execute().use {
            val text = it.body?.string().orEmpty()
            val result = runCatching { json.decodeFromString(MoveResult.serializer(), text) }.getOrNull()
            if (!it.isSuccessful || result == null) {
                throw HttpError(it.code, result?.failed?.firstOrNull() ?: serverError(text) ?: "${it.code} ${it.message}")
            }
            result
        }
    }

    /** Renames a folder in place; answers its new path. */
    suspend fun renameFolder(path: String, name: String): String =
        postFolder("/api/folders/rename", mapOf("path" to JsonPrimitive(path), "name" to JsonPrimitive(name))).path

    /** Moves a folder, with everything in it, into [parent] ("" for the top); answers its new path. */
    suspend fun moveFolder(path: String, parent: String): String =
        postFolder("/api/folders/move", mapOf("path" to JsonPrimitive(path), "parent" to JsonPrimitive(parent))).path

    /** Deletes a folder; the server only deletes empty ones (`not_empty` otherwise). */
    suspend fun deleteFolder(path: String) {
        postFolder("/api/folders/delete", mapOf("path" to JsonPrimitive(path)))
    }

    private suspend fun postFolder(path: String, fields: Map<String, JsonPrimitive>): FolderAnswer = withContext(Dispatchers.IO) {
        val body = JsonObject(fields).toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url(url(path)).post(body).build()).execute().use {
            val text = it.body?.string().orEmpty()
            if (!it.isSuccessful) {
                val error = runCatching { json.decodeFromString(ErrorResponse.serializer(), text) }.getOrNull()
                throw HttpError(it.code, error?.error ?: "${it.code} ${it.message}", error?.code)
            }
            runCatching { json.decodeFromString(FolderAnswer.serializer(), text) }.getOrDefault(FolderAnswer())
        }
    }

    /** The error of a failed request that is sent to be kept (positions, marks, highlights). */
    private fun failure(code: Int, message: String, text: String): HttpError {
        val error = serverError(text)
        val rejected = (code == 400 || code == 422) && error != null
        return HttpError(code, error ?: "$code $message", if (rejected) HttpError.REJECTED else null)
    }

    private fun serverError(text: String): String? =
        runCatching { json.decodeFromString(ErrorResponse.serializer(), text).error }.getOrNull()

    /**
     * Uploads a book to [folder] on the server ("" for the top), reading it from [open].
     * The server never overwrites: it answers the path it saved the book under.
     */
    suspend fun upload(
        folder: String,
        name: String,
        size: Long,
        open: () -> java.io.InputStream,
        onProgress: (Float) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        val path = (if (folder.isEmpty()) name else "$folder/$name").split('/').joinToString("/") { segment ->
            java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }
        val body = object : okhttp3.RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = size
            override fun writeTo(sink: okio.BufferedSink) {
                open().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        sink.write(buffer, 0, n)
                        done += n
                        if (size > 0) onProgress(done.toFloat() / size)
                    }
                }
            }
        }
        // Big books on slow connections take a while to go up
        val slow = client.newBuilder().writeTimeout(5, TimeUnit.MINUTES).readTimeout(2, TimeUnit.MINUTES).build()
        slow.newCall(Request.Builder().url(url("/api/upload/$path")).put(body).build()).execute().use {
            val text = it.body?.string().orEmpty()
            val answer = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            if (!it.isSuccessful) {
                val reason = (answer?.get("error") as? JsonPrimitive)?.content ?: "${it.code} ${it.message}"
                throw HttpError(it.code, reason)
            }
            (answer?.get("path") as? JsonPrimitive)?.content ?: name
        }
    }

    /**
     * Saves the article at a web address ([text] may be a shared text with the address in
     * it): the server keeps its readable part as an EPUB in its articles folder.
     */
    suspend fun saveArticle(text: String): SavedArticle = withContext(Dispatchers.IO) {
        val body = JsonObject(mapOf("url" to JsonPrimitive(text))).toString().toRequestBody("application/json".toMediaType())
        // The server downloads the page and its pictures before it answers
        val slow = client.newBuilder().readTimeout(2, TimeUnit.MINUTES).build()
        slow.newCall(Request.Builder().url(url("/api/articles")).post(body).build()).execute().use {
            val text = it.body?.string().orEmpty()
            if (!it.isSuccessful) {
                val error = runCatching { json.decodeFromString(ErrorResponse.serializer(), text) }.getOrNull()
                throw HttpError(it.code, error?.error ?: "${it.code} ${it.message}", error?.code)
            }
            json.decodeFromString(SavedArticle.serializer(), text)
        }
    }

    /** The versions of the apps the server offers, to update this one. */
    suspend fun versions(): AppVersions = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/apps/versions.json")).build()).execute().use {
            if (!it.isSuccessful) throw HttpError(it.code, "${it.code} ${it.message}")
            json.decodeFromString(AppVersions.serializer(), it.body!!.string())
        }
    }

    // -----------------------------------------------------------------------
    // The library and its management, as the web panel does it

    /** Every book of the library; servers without that list are read through their OPDS feeds. */
    suspend fun catalog(): List<CatalogBook> = try {
        get<BooksResponse>("/api/books").books
    } catch (e: HttpError) {
        if (e.reason != HttpError.OLD_SERVER) throw e
        feedBooks("/opds/books", false) + runCatching { feedBooks("/opds/articles", true) }.getOrDefault(emptyList())
    }

    private suspend fun feedBooks(path: String, articles: Boolean): List<CatalogBook> {
        val books = mutableListOf<CatalogBook>()
        var next: String? = url(path)
        val seen = mutableSetOf<String>()
        while (next != null && seen.add(next)) {
            val feed = feed(next)
            feed.entries.mapNotNullTo(books) { it.toCatalogBook(articles) }
            next = feed.nextUrl
        }
        return books
    }

    suspend fun server(): ServerInfo = get<ServerInfo>("/api/server").also { csrf = it.csrf }

    /**
     * Marks books of the library (by path) as finished or not, or removes their marks (null).
     * For books on this device use [putMark], which also works offline.
     */
    suspend fun markBooks(paths: List<String>, state: String?) {
        send("PUT", "/api/marks", buildJsonObject {
            put("paths", JsonArray(paths.map { JsonPrimitive(it) }))
            put("state", JsonPrimitive(state))
        })
    }

    /** Renames a book's file in place; answers its new path. */
    suspend fun renameBook(path: String, name: String): String =
        json.decodeFromString(FolderAnswer.serializer(), send("POST", "/api/books/rename", buildJsonObject { put("path", path); put("name", name) })).path

    /** Deletes the files of books from the server. */
    suspend fun deleteBooks(paths: List<String>): DeletedBooks = json.decodeFromString(
        DeletedBooks.serializer(),
        // With none deleted the server answers an error that still says which failed
        send("POST", "/api/books/delete", buildJsonObject { put("paths", JsonArray(paths.map { JsonPrimitive(it) })) }, accept = 400),
    )

    suspend fun bookEdit(path: String): BookEdit = get("/api/books/edit?path=" + encodeQuery(path))

    suspend fun saveEdit(path: String, fields: BookFields, cover: CoverChange): BookEdit {
        val form = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
        // Every field goes: one left out would go back to what the file says
        listOf(
            "path" to path, "title" to fields.title, "authors" to fields.authors, "description" to fields.description,
            "language" to fields.language, "publisher" to fields.publisher, "subjects" to fields.subjects, "date" to fields.date,
            "identifier" to fields.identifier, "series" to fields.series, "series_index" to fields.seriesIndex,
        ).forEach { (name, value) -> form.addFormDataPart(name, value) }
        when (cover) {
            CoverChange.Keep -> {}
            CoverChange.FromFile -> form.addFormDataPart("remove_cover", "1")
            is CoverChange.Found -> form.addFormDataPart("cover_url", cover.url)
            is CoverChange.Upload -> form.addFormDataPart("cover", "cover", cover.bytes.toRequestBody(cover.type.toMediaType()))
        }
        return json.decodeFromString(BookEdit.serializer(), signed { it.url(url("/api/books/edit")).post(form.build()) })
    }

    /** Forgets what was edited: the book shows what its file says again. */
    suspend fun resetEdit(path: String): BookEdit = json.decodeFromString(
        BookEdit.serializer(), sendSigned("POST", "/api/books/reset", buildJsonObject { put("path", path) }),
    )

    /** Looks a book up by its ISBN; the server asks Open Library and Google Books. */
    suspend fun lookup(isbn: String): FoundBook = get("/admin/lookup?isbn=" + encodeQuery(isbn))

    suspend fun devices(): DevicesResponse = get("/api/devices")

    suspend fun forgetDevice(id: String) {
        sendSigned("DELETE", "/api/devices/" + encodeLibraryPath(id), null)
    }

    suspend fun apiKeys(): List<ApiKey> = get<ApiKeysResponse>("/api/keys").keys

    suspend fun createApiKey(name: String): NewApiKey =
        json.decodeFromString(NewApiKey.serializer(), sendSigned("POST", "/api/keys", buildJsonObject { put("name", name) }))

    suspend fun revokeApiKey(id: String) {
        sendSigned("DELETE", "/api/keys/" + encodeLibraryPath(id), null)
    }

    suspend fun maintenance(): Maintenance = get("/api/maintenance")

    /** [action] is `dismiss` (with the `key` of a group), `undismiss` or `clean` (with `what`). */
    suspend fun changeMaintenance(action: String, vararg fields: Pair<String, String>): Maintenance = json.decodeFromString(
        Maintenance.serializer(),
        sendSigned("POST", "/api/maintenance", buildJsonObject { put("action", action); fields.forEach { (k, v) -> put(k, v) } }),
    )

    /** Downloads every highlight of the library to [target], as `markdown` or `json`. */
    suspend fun exportHighlights(format: String, target: File) = download(url("/api/highlights/export?format=$format"), target) {}

    /**
     * What changes on the server, as it happens: the name of each event (`hello` when connected,
     * `progress`, `marks`, `annotations`, `library`…). Ends, or fails, when the connection does.
     */
    fun events(): Flow<String> = callbackFlow {
        val address = url("/api/progress/events?device_id=" + encodeQuery(settings.deviceId) + "&device=" + encodeQuery(settings.deviceName))
        // The server says something every 20 seconds: a longer silence is a connection that died
        val patient = client.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()
        val call = patient.newCall(Request.Builder().url(address).header("Accept", "text/event-stream").build())
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { close(e) }
            override fun onResponse(call: Call, response: okhttp3.Response) {
                try {
                    response.use {
                        if (!it.isSuccessful) throw HttpError(it.code, "${it.code} ${it.message}")
                        val source = it.body!!.source()
                        while (true) {
                            val line = source.readUtf8Line() ?: break
                            if (line.startsWith("event:")) trySend(line.removePrefix("event:").trim())
                        }
                    }
                    close()
                } catch (e: IOException) {
                    close(e)
                }
            }
        })
        awaitClose { call.cancel() }
    }

    /** The token changes ask for, from [server]; asked again when the server refuses the one kept. */
    @Volatile private var csrf: String? = null

    /** Sends a change with the server's token. */
    private suspend fun signed(build: (Request.Builder) -> Request.Builder): String {
        val token = csrf ?: server().csrf
        return try {
            text(build(Request.Builder()).header("X-CSRF-Token", token).build())
        } catch (e: HttpError) {
            // Another server, or one with a new secret
            if (e.reason != "csrf") throw e
            text(build(Request.Builder()).header("X-CSRF-Token", server().csrf).build())
        }
    }

    private suspend fun sendSigned(method: String, path: String, body: JsonObject?): String =
        signed { it.url(url(path)).method(method, body?.toString()?.toRequestBody("application/json".toMediaType())) }

    private suspend fun send(method: String, path: String, body: JsonObject, accept: Int? = null): String =
        text(Request.Builder().url(url(path)).method(method, body.toString().toRequestBody("application/json".toMediaType())).build(), accept)

    private suspend inline fun <reified T> get(path: String): T =
        json.decodeFromString<T>(text(Request.Builder().url(url(path)).header("Accept", "application/json").build()))

    /** The body of the answer; an [HttpError] with the server's reason when it is not a success (or [accept]). */
    private suspend fun text(request: Request, accept: Int? = null): String = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use {
            val text = it.body?.string().orEmpty()
            if (it.isSuccessful || it.code == accept) return@use text
            val error = runCatching { json.decodeFromString(ErrorResponse.serializer(), text) }.getOrNull()
            val reason = error?.code ?: HttpError.OLD_SERVER.takeIf { _ -> error?.error == null && (it.code == 404 || it.code == 405) }
            throw HttpError(it.code, error?.error ?: "${it.code} ${it.message}", reason)
        }
    }

    private fun encodeQuery(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

    /** Checks the address and login. */
    suspend fun check() {
        feed(url("/"))
    }
}

/** A folder of the library on the server. */
@kotlinx.serialization.Serializable
data class ServerFolder(val path: String, val name: String = path.substringAfterLast('/'), val count: Int = 0) {
    val depth get() = path.count { it == '/' }
}

/** An article saved on the server, or found saved already. */
@kotlinx.serialization.Serializable
data class SavedArticle(val path: String, val title: String = "", val existing: Boolean = false)

@kotlinx.serialization.Serializable
private data class FoldersResponse(val folders: List<ServerFolder> = emptyList())

@kotlinx.serialization.Serializable
private data class CreatedFolder(val path: String)

@kotlinx.serialization.Serializable
private data class ErrorResponse(val error: String? = null, val code: String? = null)

@kotlinx.serialization.Serializable
private data class FolderAnswer(val path: String = "")

@kotlinx.serialization.Serializable
private data class MarksResponse(val marks: Map<String, ReadMark?> = emptyMap())

@kotlinx.serialization.Serializable
data class MovedPath(val from: String, val to: String)

@kotlinx.serialization.Serializable
data class MoveResult(
    val moved: Int = 0,
    val folder: String = "",
    val failed: List<String> = emptyList(),
    /** Where each book went. */
    val paths: List<MovedPath> = emptyList(),
)
