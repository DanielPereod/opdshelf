package io.github.danielpereod.opdshelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CatalogTest {
    private val now = 10_000_000L
    private val saga2 = CatalogBook("Comics/Saga 2.cbz", "Saga 2", listOf("Vaughan"), "d2", series = "Saga", seriesIndex = "2", format = "CBZ", modified = now - 50, hasCover = true, size = 5)
    private val saga10 = CatalogBook("Comics/Marvel/Saga 10.cbz", "Saga 10", listOf("Vaughan"), "d10", series = "Saga", seriesIndex = "10", format = "CBZ", modified = 5, hasCover = true, size = 9)
    private val arbol = CatalogBook("Árbol.epub", "Árbol", emptyList(), "da", format = "EPUB", modified = 7, hasCover = true, size = 1)
    private val garcia = CatalogBook("Cien años.epub", "Cien años de soledad", listOf("García Márquez"), "dg", format = "EPUB", modified = 6, size = 3)
    private val article = CatalogBook("Articles/Nota.epub", "Nota", listOf("Web"), "dn", isArticle = true, format = "EPUB", modified = now)
    private val books = listOf(saga2, saga10, arbol, garcia, article)
    private val reading = mapOf(
        saga2.path to RemoteReading(0.4, false, 100, "Kobo"),
        garcia.path to RemoteReading(1.0, true, 200),
    )

    private fun shown(shelf: Shelf, query: String = "", sort: BookSort = BookSort.Newest) =
        shelfBooks(books, shelf, query, sort, reading, now).map { it.shownTitle }

    @Test
    fun shelvesHoldWhatTheWebPanelShows() {
        assertEquals(listOf("Saga 2", "Árbol", "Cien años de soledad", "Saga 10"), shown(Shelf.All))
        assertEquals(listOf("Nota"), shown(Shelf.Articles))
        assertEquals(listOf("Saga 2"), shown(Shelf.Reading))
        assertEquals(listOf("Cien años de soledad"), shown(Shelf.Finished))
        assertEquals(listOf("Árbol", "Saga 10"), shown(Shelf.NotStarted))
        assertEquals(listOf("Saga 2"), shown(Shelf.Recent))
        // No author, or no cover
        assertEquals(listOf("Árbol", "Cien años de soledad"), shown(Shelf.Incomplete))
        // Subfolders included, but not a folder whose name only starts the same
        assertEquals(listOf("Saga 2", "Saga 10"), shown(Shelf.Folder("Comics")))
        assertEquals(emptyList<String>(), shown(Shelf.Folder("Com")))
        assertEquals(listOf("Árbol", "Cien años de soledad"), shown(Shelf.Folder("")))
        assertEquals(listOf("Nota"), shown(Shelf.Folder("Articles")))
        // A series goes in its own order, 2 before 10
        assertEquals(listOf("Saga 2", "Saga 10"), shown(Shelf.Series("Saga")))
    }

    @Test
    fun countsMatchTheShelves() {
        val counts = shelfCounts(books, reading, now)
        assertEquals(4, counts.all)
        assertEquals(1, counts.articles)
        assertEquals(listOf(1, 1, 2, 1, 2, 2), listOf(counts.reading, counts.finished, counts.notStarted, counts.recent, counts.incomplete, counts.top))
        assertEquals(listOf(Counted("García Márquez", 1), Counted("Vaughan", 2)), counts.authors)
        assertEquals(listOf(Counted("Saga", 2)), counts.series)
        assertEquals(listOf(Counted("CBZ", 2), Counted("EPUB", 2)), counts.formats)
    }

    @Test
    fun sortsAsPeopleDo() {
        assertEquals(listOf("Árbol", "Cien años de soledad", "Saga 2", "Saga 10"), shown(Shelf.All, sort = BookSort.Title))
        assertEquals(listOf("Saga 10", "Saga 2", "Cien años de soledad", "Árbol"), shown(Shelf.All, sort = BookSort.TitleDesc))
        // Without author, last
        assertEquals("Árbol", shown(Shelf.All, sort = BookSort.Author).last())
        assertEquals(listOf("Cien años de soledad", "Saga 2"), shown(Shelf.All, sort = BookSort.Progress).take(2))
        assertEquals("Saga 10", shown(Shelf.All, sort = BookSort.Size).first())
    }

    @Test
    fun searchIgnoresAccentsAndLooksEverywhere() {
        assertEquals(listOf("Cien años de soledad"), shown(Shelf.All, "garcia anos"))
        assertEquals(listOf("Saga 10"), shown(Shelf.All, "marvel"))
        assertEquals(emptyList<String>(), shown(Shelf.All, "saga garcia"))
    }

    @Test
    fun whatThisDeviceReadGoesOverTheServer() {
        val local = listOf(
            // Moved on the server since it was downloaded: found by its document
            LocalBook("old", "Árbol", fileName = "a", mediaType = "", document = "da", percentage = 0.7, positionAt = 300),
            LocalBook(garcia.id, "Cien años", fileName = "g", mediaType = "", document = "dg"),
        )
        val all = readingOf(books, reading, local)
        assertEquals(RemoteReading(0.7, false, 300), all[arbol.path])
        assertEquals(true, all[garcia.path]?.finished)
        assertEquals(reading[saga2.path], all[saga2.path])
    }

    @Test
    fun foldersOpenOneLevelAtATime() {
        val folders = foldersOf(books)
        assertEquals(listOf("Articles", "Comics", "Comics/Marvel"), folders.map { it.path })
        assertEquals(2, folders.first { it.path == "Comics" }.count)
        assertEquals(listOf("Articles", "Comics"), folders.tree(emptySet()).map { it.path })
        assertEquals(3, folders.tree(setOf("Comics")).size)
        assertEquals(listOf("Marvel"), folders.inside("Comics").map { it.name })
    }

    @Test
    fun theSameIdsAndLinksAsTheFeeds() {
        val entry = garcia.toEntry("http://s")
        assertEquals("urn:opdshelf:book:Cien%20a%C3%B1os.epub", entry.id)
        assertEquals("http://s/download/Cien%20a%C3%B1os.epub", entry.acquisition?.url)
        assertEquals("Cien años.epub", entry.serverPath)
        assertNull(entry.coverUrl)
        assertEquals("http://s/cover/x.epub?v=7", CatalogBook("x.epub", hasCover = true, coverVersion = "7").toEntry("http://s").coverUrl)
        assertEquals(garcia.path, entry.toCatalogBook()?.path)
    }
}
