package io.github.danielpereod.opdshelf.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The requests that manage the library, against a server that answers as OPDShelf does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ServerTest {
    private val server = MockWebServer()
    private lateinit var api: Api

    @Before
    fun start() {
        server.start()
        val settings = Settings(ApplicationProvider.getApplicationContext<Context>())
        settings.serverUrl = server.url("/").toString()
        api = Api(settings)
    }

    @After
    fun stop() = server.shutdown()

    private fun answer(body: String, code: Int = 200) = server.enqueue(MockResponse().setResponseCode(code).setBody(body))

    @Test
    fun theLibraryIsRead() = runBlocking {
        answer("""{"books":[{"path":"A/b.epub","folder":"A","title":"B","authors":["X"],"series_index":"2","format":"EPUB","size":3,"modified":9,"is_article":false,"has_cover":true,"cover_version":"v","new_field":1}]}""")
        val book = api.catalog().single()
        assertEquals("A", book.folder)
        assertEquals("2", book.seriesIndex)
        assertTrue(book.hasCover)
    }

    @Test
    fun olderServersAreReadThroughTheirFeeds() = runBlocking {
        fun feed(name: String, next: String = "") = """<feed xmlns="http://www.w3.org/2005/Atom"><title>T</title>$next
            <entry><title>$name</title><id>i</id><link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="/download/$name.epub"/></entry></feed>"""
        answer("not found", 404)
        answer(feed("Uno", """<link rel="next" href="/opds/books?page=2"/>"""))
        answer(feed("Dos"))
        answer(feed("Nota"))
        val books = api.catalog()
        assertEquals(listOf("Uno.epub", "Dos.epub", "Nota.epub"), books.map { it.path })
        assertEquals(listOf(false, false, true), books.map { it.isArticle })
    }

    @Test
    fun changesCarryTheTokenAndAskForANewOne() = runBlocking {
        answer("""{"version":"1","csrf":"old"}""")
        answer("""{"error":"Invalid CSRF token","code":"csrf"}""", 403)
        answer("""{"version":"1","csrf":"new"}""")
        answer("""{"key":{"id":"1","name":"Notes","created":5,"last_used":null},"secret":"s"}""")
        assertEquals("s", api.createApiKey("Notes").secret)
        assertEquals(listOf(null, "old", null, "new"), List(4) { server.takeRequest().getHeader("X-CSRF-Token") })
    }

    @Test
    fun aBookWithoutSeriesCanBeEdited() = runBlocking {
        answer("""{"path":"a.epub","fields":{"title":"N","authors":null,"series":null,"seriesIndex":null},"isbn":null,"edited":false}""")
        assertEquals(BookFields(title = "N"), api.bookEdit("a.epub").fields)
    }

    @Test
    fun anEditSendsEveryField() = runBlocking {
        answer("""{"csrf":"t"}""")
        answer("""{"path":"a.epub","fields":{"title":"N","seriesIndex":"3"},"isbn":null,"edited":true,"cover_url":null}""")
        val saved = api.saveEdit("a.epub", BookFields(title = "N"), CoverChange.FromFile)
        assertTrue(saved.edited)
        assertEquals("3", saved.fields.seriesIndex)
        server.takeRequest()
        val form = server.takeRequest().body.readUtf8()
        // One left out would go back to the file's own value
        listOf("path", "title", "authors", "description", "language", "publisher", "subjects", "date", "identifier", "series", "series_index", "remove_cover")
            .forEach { assertTrue(it, "name=\"$it\"" in form) }
    }

    @Test
    fun aDeletionSaysWhatFailed() = runBlocking {
        answer("""{"deleted":[],"failed":["a: not found"]}""", 400)
        assertEquals(1, api.deleteBooks(listOf("a")).failed.size)
    }

    @Test
    fun refusalsKeepTheirReason() = runBlocking {
        answer("""{"error":"exists","code":"exists"}""", 409)
        answer("<html>", 404)
        try { api.renameBook("a", "b"); fail() } catch (e: HttpError) { assertEquals("exists", e.reason) }
        try { api.maintenance(); fail() } catch (e: HttpError) { assertEquals(HttpError.OLD_SERVER, e.reason) }
    }

    @Test
    fun eventsArriveByName() = runBlocking {
        answer("event: hello\ndata: {}\n\n: keep-alive\n\nevent: progress\ndata: {\"a\":1}\n\n")
        assertEquals(listOf("hello", "progress"), api.events().toList())
    }

    @Test
    fun lookupsFillOnlyWhatTheyKnow() {
        val filled = BookFields(title = "T", publisher = "P", series = "S").filledWith(FoundBook(title = "New", authors = listOf("A", "B"), publisher = ""))
        assertEquals(BookFields(title = "New", authors = "A; B", publisher = "P", series = "S"), filled)
        assertTrue(BookFields(date = "2019-05", language = "en-GB").run { validDate && validLanguage })
        assertFalse(BookFields(date = "19").validDate)
        assertFalse(BookFields(language = "Spanish language").validLanguage)
    }

    @Test
    fun devicesAreToldApart() {
        assertEquals(DeviceKind.Browser, deviceKind("Firefox on Android"))
        assertEquals(DeviceKind.Phone, deviceKind("Pixel 8"))
        assertEquals(DeviceKind.Tablet, deviceKind("Kobo Libra 2"))
        assertTrue(SyncDevice(lastSeen = 900).active(1000))
        assertFalse(SyncDevice(lastSeen = 100).active(1000))
        val history = ProgressResponse(history = listOf(Position(deviceId = "a", timestamp = 1), Position(deviceId = "b", timestamp = 2), Position(deviceId = "a", timestamp = 3)))
        assertEquals(listOf(3L, 2L), history.byDevice().map { it.timestamp })
    }
}
