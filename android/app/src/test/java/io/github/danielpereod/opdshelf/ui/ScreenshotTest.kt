package io.github.danielpereod.opdshelf.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.danielpereod.opdshelf.app
import io.github.danielpereod.opdshelf.data.LocalBook
import io.github.danielpereod.opdshelf.reader.ReaderActions
import io.github.danielpereod.opdshelf.reader.ReaderOverlay
import io.github.danielpereod.opdshelf.reader.ReaderPrefs
import io.github.danielpereod.opdshelf.reader.ReaderUi
import io.github.danielpereod.opdshelf.reader.TextSheet
import io.github.danielpereod.opdshelf.reader.SearchHit
import io.github.danielpereod.opdshelf.reader.ContentsSheet
import io.github.danielpereod.opdshelf.reader.SearchSheet
import io.github.danielpereod.opdshelf.reader.TocItem
import io.github.danielpereod.opdshelf.reader.TocSheet
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.util.Url
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Renders the app's screens to PNG files, to look at them without a device.
 * Runs only with SCREENSHOT_DIR set; the screens with a catalog also need a
 * running OPDShelf server in SCREENSHOT_SERVER (user dani, password prueba).
 *
 *   SCREENSHOT_DIR=/tmp/shots SCREENSHOT_SERVER=http://127.0.0.1:3000 \
 *     ./gradlew testDebugUnitTest --tests '*ScreenshotTest*'
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "es-rES-w400dp-h860dp-xxhdpi")
class ScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val dir = System.getenv("SCREENSHOT_DIR")?.let(::File)
    private val server = System.getenv("SCREENSHOT_SERVER")

    @Before
    fun only() {
        assumeTrue(dir != null)
    }

    private fun shot(name: String) {
        // Lets images arrive and their fade in finish: the clock stands still under Robolectric
        repeat(10) {
            compose.waitForIdle()
            Thread.sleep(250)
            org.robolectric.shadows.ShadowLooper.idleMainLooper(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        compose.waitForIdle()
        dir!!.mkdirs()
        // Drawn in software: PixelCopy, used by captureToImage, never completes under Robolectric
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(android.graphics.Canvas(bitmap)) }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun waitFor(text: String) =
        compose.waitUntil(15_000) { compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }

    private fun click(text: String) = compose.onAllNodes(hasText(text)).onFirst().performClick()

    /** The list on screen; the other one is the sidebar's. */
    private fun screenList() = compose.onAllNodes(androidx.compose.ui.test.hasScrollToIndexAction()).onFirst()

    private fun show(): LibraryViewModel {
        val library = LibraryViewModel(compose.activity.application)
        compose.setContent { AppTheme { Main(library) {} } }
        return library
    }

    private fun configure() {
        assumeTrue(server != null)
        compose.activity.app.settings.apply {
            serverUrl = server!!
            username = "dani"
            password = "prueba"
            deviceName = "Tablet"
        }
    }

    /** Downloads two books from the server, one of them half read. */
    private fun downloadSome() {
        val app = compose.activity.app
        runBlocking {
            val feed = app.api.feed(app.api.url("/opds/books"))
            feed.entries.filter { it.title in setOf("Don Quijote de la Mancha", "Platero y yo") }.forEach { entry ->
                val quijote = entry.title.startsWith("Don Quijote")
                val acquisition = entry.acquisition!!
                val base = entry.id.hashCode().toUInt().toString(16)
                val file = File(app.store.booksDir, "$base.epub")
                app.api.download(acquisition.url, file) {}
                val cover = (entry.coverUrl ?: entry.thumbnailUrl)?.let {
                    File(app.store.booksDir, "$base.cover").also { f -> app.api.download(it, f) {} }.name
                }
                app.store.addBook(
                    LocalBook(
                        id = entry.id, title = entry.title, authors = entry.authors, fileName = file.name,
                        mediaType = acquisition.type, document = base.padEnd(32, '0'), coverFile = cover,
                        summary = entry.summary, format = "EPUB", sizeBytes = file.length(),
                        percentage = if (quijote) 0.42 else 0.0,
                        lastOpenedAt = System.currentTimeMillis() - if (quijote) 3_600_000 else 86_400_000,
                    )
                )
            }
        }
    }

    // -----------------------------------------------------------------------

    @Test
    fun welcome() {
        show()
        shot("01-bienvenida")
        click("Conectar mi servidor")
        shot("02-conectar")
    }

    /** The full catalog stays available after the first offline downloads. */
    @Test
    fun downloadFromCatalog() = verifyCatalogDownload(grid = true)

    @Test
    fun downloadFromList() = verifyCatalogDownload(grid = false)

    private fun verifyCatalogDownload(grid: Boolean) {
        configure()
        downloadSome()
        val store = compose.activity.app.store
        check(store.books.value.isNotEmpty() && store.books.value.none { it.title == "Drácula" })
        compose.activity.app.settings.exploreGrid = grid
        show()
        waitFor("Drácula")
        compose.onAllNodes(hasContentDescription("Descargar Drácula")).onFirst().performClick()
        compose.waitUntil(15_000) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            store.books.value.any { it.title == "Drácula" && store.file(it).length() > 0 }
        }
        shot(if (grid) "04b-biblioteca-descarga" else "04c-lista-descarga")
    }

    private fun screens(suffix: String) {
        configure()
        downloadSome()
        val library = show()
        val sidebarVisible = compose.onAllNodes(hasText("En este dispositivo")).fetchSemanticsNodes().isNotEmpty()
        click(if (sidebarVisible) "En este dispositivo" else "Mis libros")
        waitFor("Seguir leyendo")
        shot("03-inicio$suffix")
        val homeGrid = compose.onNodeWithTag("homeGrid")
        homeGrid.performScrollToNode(hasText("Leyendo 1"))
        click("Leyendo 1")
        shot("03b-inicio-leyendo$suffix")
        homeGrid.performScrollToIndex(0)
        click("Todos")
        // A long press picks books to act on several at once
        val selectedBook = compose.activity.app.store.books.value.single { it.title == "Platero y yo" }
        homeGrid.performScrollToKey(selectedBook.id)
        compose.onAllNodes(hasText("Platero y yo")).onFirst().performTouchInput { longClick() }
        waitFor("1 seleccionado")
        shot("03c-inicio-seleccion$suffix")
        compose.onNodeWithContentDescription("Cancelar selección").performClick()
        click(if (sidebarVisible) "Todos los libros" else "Biblioteca")
        waitFor("Drácula")
        shot("04-biblioteca$suffix")
        compose.runOnUiThread { library.showDetail("Poesía/Rimas.epub") }
        waitFor("Bécquer")
        shot("06-ficha$suffix")
        compose.runOnUiThread { library.closeDetail() }
        click("Ajustes")
        shot("07-ajustes$suffix")
    }

    /** The library as in the web panel: the sidebar, a shelf, the list, and picking several books. */
    @Test
    fun library() {
        configure()
        val library = show()
        click("Biblioteca")
        waitFor("Rimas")
        compose.onNodeWithContentDescription("Estanterías").performClick()
        waitFor("Añadidos esta semana")
        shot("05-menu")
        val sidebar = compose.onAllNodes(androidx.compose.ui.test.hasScrollToIndexAction()).onLast()
        sidebar.performScrollToNode(hasText("FORMATOS"))
        click("AUTORES")
        shot("05b-menu-autores")
        sidebar.performScrollToNode(hasText("Ciencia ficción"))
        compose.onAllNodes(hasText("Ciencia ficción")).onFirst().performClick()
        waitFor("Verne")
        shot("12-carpeta")
        compose.runOnUiThread { library.openShelf(io.github.danielpereod.opdshelf.data.Shelf.All) }
        waitFor("Rimas")
        compose.onAllNodes(hasText("Rimas")).onFirst().performTouchInput { longClick() }
        waitFor("1 seleccionado")
        shot("12c-biblioteca-seleccion")
    }

    /** A book's details: its data and progress, its notes, and the form that edits it. */
    @Test
    fun details() {
        configure()
        val library = show()
        compose.waitUntil(15_000) { library.catalog.value.loaded }
        compose.runOnUiThread { library.showDetail("Clásicos/Don Quijote de la Mancha.epub") }
        waitFor("Kobo Libra 2")
        shot("06b-ficha")
        compose.onNode(androidx.compose.ui.test.hasScrollAction() and androidx.compose.ui.test.hasAnyDescendant(hasText("Kobo Libra 2"))).performTouchInput {
            swipe(bottomCenter.copy(y = bottom * 0.9f), topCenter.copy(y = bottom * 0.1f), 400)
        }
        shot("06c-ficha-datos")
        click("Subrayados")
        waitFor("En un lugar de la Mancha")
        shot("06d-ficha-notas")
        click("Editar")
        waitFor("Subir imagen")
        shot("06e-ficha-editar")
    }

    /** The pages of the server: devices, statistics, maintenance, connections and about. */
    @Test
    fun pages() = serverPages("")

    @Test
    @Config(qualifiers = "es-rES-w1280dp-h800dp-land-night-xhdpi")
    fun pagesTabletDark() = serverPages("-tablet-oscuro")

    private fun serverPages(suffix: String) {
        configure()
        val library = show()
        compose.waitUntil(15_000) { library.catalog.value.loaded }
        listOf(
            Triple(Page.Devices, "Kobo Libra 2", "16-dispositivos"), Triple(Page.Stats, "DÍA".lowercase(), "14d-estadisticas"),
            Triple(Page.Maintenance, "Mismo ", "17-mantenimiento"), Triple(Page.Connections, "Llaves", "18-conexiones"),
            Triple(Page.Server, "2.0.0", "19-servidor"),
        ).forEach { (page, text, name) ->
            compose.runOnUiThread { library.openPage(page) }
            waitFor(text)
            shot(name + suffix)
        }
    }

    /** Every highlight of the library and the daily review; the server needs some highlights. */
    @Test
    fun highlights() {
        configure()
        show()
        click("Subrayados")
        waitFor("Unos pocos subrayados")
        shot("08-subrayados")
        screenList().performScrollToNode(hasText("Por libro"))
        click("Por libro")
        shot("08b-subrayados-todos")
    }

    /** A book's highlights and notes: a note on its own goes first, with its words dotted below. */
    @Test
    fun notes() {
        val words = "Marta encendió la lámpara de aceite y se sentó junto a la mesa"
        val list = listOf(
            io.github.danielpereod.opdshelf.data.Annotation(
                id = "h1", text = "El viento del norte golpeaba las ventanas de la casa del faro", color = "yellow",
                chapter = "Uno", percentage = 0.1, created = 1, updated = 1, kind = "highlight",
            ),
            io.github.danielpereod.opdshelf.data.Annotation(
                id = "n1", text = words, chapter = "Uno", percentage = 0.2, created = 1, updated = 1, kind = "note", style = "underscore",
                note = "# Pista\n\nEl abuelo sabía **algo** de la *noche*.\n\n- cartas atadas\n- cordel azul\n\n- [ ] buscar la lámpara\n- [x] leer la primera carta\n\n> una cita",
            ),
            io.github.danielpereod.opdshelf.data.Annotation(
                id = "h2", text = "Nadie en el pueblo recordaba ya por qué el faro había dejado de funcionar", color = "blue",
                chapter = "Uno", percentage = 0.3, created = 1, updated = 1, note = "Con **nota** en Markdown", kind = "highlight",
            ),
        )
        compose.setContent {
            AppTheme {
                Box(Modifier.fillMaxSize().background(shelf.bg).padding(16.dp)) {
                    AnnotationList(list, onOpen = {}, onEdit = {}, onDelete = {}, onShare = {})
                }
            }
        }
        shot("15-notas")
    }

    // -----------------------------------------------------------------------
    // Reading statistics, from numbers kept as if fetched earlier: no server needed

    private fun sampleStats(): io.github.danielpereod.opdshelf.data.ReadingStats {
        val today = java.time.LocalDate.now()
        val minutes = listOf(0, 25, 40, 0, 0, 12, 65, 30, 0, 18, 44, 52, 0, 8, 0, 0, 35, 90, 20, 0, 15, 28, 0, 47, 60, 33, 0, 22, 38, 40)
        val days = minutes.mapIndexed { i, m ->
            io.github.danielpereod.opdshelf.data.DayStats(today.minusDays((29 - i).toLong()).toString(), m * 60L)
        }
        val months = (11 downTo 0).map { i ->
            val month = java.time.YearMonth.now().minusMonths(i.toLong())
            io.github.danielpereod.opdshelf.data.MonthStats(month.toString(), listOf(1, 0, 2, 1, 3, 0, 1, 2, 0, 1, 4, 2)[11 - i])
        }
        return io.github.danielpereod.opdshelf.data.ReadingStats(
            today = io.github.danielpereod.opdshelf.data.TodayStats(40 * 60, 2),
            totalSeconds = 400_000, readingDays = 120,
            streak = io.github.danielpereod.opdshelf.data.Streak(3, 21),
            days = days,
            topBooks = listOf(
                io.github.danielpereod.opdshelf.data.TopBook("a", "Don Quijote de la Mancha", 13 * 3600),
                io.github.danielpereod.opdshelf.data.TopBook("b", "Platero y yo", 2 * 3600 + 10 * 60),
                io.github.danielpereod.opdshelf.data.TopBook("c", "Rimas", 40 * 60),
            ),
            finished = months,
        )
    }

    /** The statistics screen as it opens from My books; [offline] shows the band of numbers kept from before. */
    private fun statsScreen(name: String, offline: Boolean = false, empty: Boolean = false) {
        val app = compose.activity.app
        app.store.saveStats(
            io.github.danielpereod.opdshelf.data.CachedStats(
                if (empty) io.github.danielpereod.opdshelf.data.ReadingStats() else sampleStats(),
                System.currentTimeMillis() - 2 * 3_600_000,
            )
        )
        // Not configured, the cached numbers stay as they are; a dead address shows them offline
        app.settings.serverUrl = if (offline) "http://127.0.0.1:9" else ""
        val library = LibraryViewModel(compose.activity.application)
        compose.setContent {
            AppTheme {
                Column(Modifier.fillMaxSize().background(shelf.bg)) {
                    StatsStrip(library.stats.value, onOpen = {}, modifier = Modifier.padding(16.dp))
                    StatsScreen(library, onBack = {}, openBook = {}, modifier = Modifier.weight(1f))
                }
            }
        }
        if (offline) waitFor("No se puede acceder al servidor")
        shot(name)
    }

    @Test
    fun stats() = statsScreen("14-estadisticas")

    @Test
    @Config(qualifiers = "+night")
    fun statsDark() = statsScreen("14-estadisticas-oscuro")

    @Test
    @Config(qualifiers = "es-rES-w800dp-h1280dp-xhdpi")
    fun statsTablet() = statsScreen("14-estadisticas-tablet")

    @Test
    @Config(qualifiers = "es-rES-w360dp-h780dp-xxhdpi")
    fun statsHugeFont() {
        org.robolectric.RuntimeEnvironment.setFontScale(2f)
        statsScreen("14-estadisticas-letra-200")
    }

    @Test
    fun statsOffline() = statsScreen("14b-estadisticas-sin-conexion", offline = true)

    @Test
    fun statsEmpty() = statsScreen("14c-estadisticas-vacias", empty = true)

    @Test
    fun app() = screens("")

    @Test
    @Config(qualifiers = "+night")
    fun appDark() = screens("-oscuro")

    // The same screens on other sizes: a small phone, a tablet both ways, a phone on its side

    @Test
    @Config(qualifiers = "es-rES-w360dp-h640dp-xhdpi")
    fun appSmall() = screens("-pequeno")

    @Test
    @Config(qualifiers = "es-rES-w800dp-h1280dp-xhdpi")
    fun appTablet() = screens("-tablet")

    @Test
    @Config(qualifiers = "es-rES-w1280dp-h800dp-land-xhdpi")
    fun appTabletLandscape() = screens("-tablet-horizontal")

    @Test
    @Config(qualifiers = "es-rES-w860dp-h400dp-land-xxhdpi")
    fun appPhoneLandscape() = screens("-movil-horizontal")

    /** The first run with the largest system font, on a small phone. */
    @Test
    @Config(qualifiers = "es-rES-w360dp-h640dp-xhdpi")
    fun welcomeLargeFont() {
        org.robolectric.RuntimeEnvironment.setFontScale(1.5f)
        show()
        shot("01-bienvenida-letra-grande")
        click("Conectar mi servidor")
        shot("02-conectar-letra-grande")
    }

    /** The app with the system font at 200 %, the largest Android offers. */
    @Test
    @Config(qualifiers = "es-rES-w360dp-h780dp-xxhdpi")
    fun appHugeFont() {
        org.robolectric.RuntimeEnvironment.setFontScale(2f)
        screens("-letra-200")
    }

    @Test
    @Config(qualifiers = "es-rES-w800dp-h1280dp-xhdpi")
    fun welcomeTablet() {
        show()
        shot("01-bienvenida-tablet")
    }

    // -----------------------------------------------------------------------
    // The reader's controls, over a page of text

    private val toc = listOf("Capítulo primero", "Capítulo segundo", "Capítulo tercero", "Capítulo cuarto", "Capítulo quinto")
        .mapIndexed { i, t -> TocItem(t, 0, "c${i + 1}.xhtml", Link(Url("c${i + 1}.xhtml")!!)) }

    private fun readerUi() = ReaderUi().apply {
        title = "Don Quijote de la Mancha"
        chapter = "Capítulo segundo"
        progression = 0.42f
        currentHref = "c2.xhtml"
        this.toc = this@ScreenshotTest.toc
        reflowable = true
        prefs = ReaderPrefs(font = 1)
        page = 212
        pages = 505
        chapterMinutes = 6
    }

    private val noActions = object : ReaderActions {
        override fun close() {}
        override fun goToProgression(progression: Double) {}
        override fun goTo(item: TocItem) {}
        override fun changePrefs(prefs: ReaderPrefs) {}
        override fun dismissHint() {}
    }

    @Test
    fun reader() {
        var screen by mutableStateOf(0)
        compose.setContent {
            AppTheme {
                Box(Modifier.fillMaxSize().background(Color(0xFFFFFFFF))) {
                    Column(Modifier.padding(horizontal = 28.dp, vertical = 48.dp)) {
                        Text("Capítulo segundo", fontSize = 24.sp, color = Color(0xFF111111))
                        repeat(6) {
                            Text(
                                "Este es un párrafo del capítulo segundo. La lectura avanza tranquila mientras el texto llena la pantalla con frases de ejemplo que ocupan varias líneas.",
                                fontSize = 17.sp, lineHeight = 26.sp, color = Color(0xFF111111), modifier = Modifier.padding(top = 14.dp),
                            )
                        }
                    }
                    when (screen) {
                        0 -> ReaderOverlay(remember { readerUi().apply { showHint = true } }, noActions)
                        1 -> ReaderOverlay(remember { readerUi().apply { visible = true } }, noActions)
                        else -> Box(Modifier.fillMaxSize().background(Color(0x66000000))) {
                            Column(Modifier.align(Alignment.BottomCenter).background(shelf.pane)) {
                                if (screen == 2) TextSheet(ReaderPrefs(font = 1, spacing = 2)) {} else TocSheet(remember { readerUi() }) {}
                            }
                        }
                    }
                }
            }
        }
        listOf("08-lector-ayuda", "09-lector-controles", "10-lector-texto", "11-lector-indice").forEachIndexed { i, name ->
            screen = i
            shot(name)
        }
    }

    @Test
    @Config(qualifiers = "+night")
    fun readerDark() {
        var screen by mutableStateOf(0)
        compose.setContent {
            AppTheme {
                Box(Modifier.fillMaxSize().background(Color(0xFF0B0B0B))) {
                    Column(Modifier.padding(horizontal = 28.dp, vertical = 48.dp)) {
                        repeat(7) {
                            Text(
                                "Este es un párrafo del capítulo segundo. La lectura avanza tranquila mientras el texto llena la pantalla con frases de ejemplo.",
                                fontSize = 17.sp, lineHeight = 26.sp, color = Color(0xFFDDDDDD), modifier = Modifier.padding(top = 14.dp),
                            )
                        }
                    }
                    if (screen == 0) ReaderOverlay(remember { readerUi().apply { visible = true } }, noActions)
                    else Box(Modifier.fillMaxSize().background(Color(0x66000000))) {
                        Column(Modifier.align(Alignment.BottomCenter).background(shelf.pane)) { TextSheet(ReaderPrefs(theme = 2)) {} }
                    }
                }
            }
        }
        listOf("09-lector-controles-oscuro", "10-lector-texto-oscuro").forEachIndexed { i, name ->
            screen = i
            shot(name)
        }
    }

    /** Reading in sepia on a phone set to light: the bars are sepia too. */
    @Test
    fun readerSepia() {
        compose.setContent {
            AppTheme(readerPalette(1)) {
                Box(Modifier.fillMaxSize().background(readerPalette(1).bg)) {
                    Column(Modifier.padding(horizontal = 28.dp, vertical = 48.dp)) {
                        repeat(7) {
                            Text(
                                "Este es un párrafo del capítulo segundo. La lectura avanza tranquila mientras el texto llena la pantalla con frases de ejemplo.",
                                fontSize = 17.sp, lineHeight = 26.sp, color = Color(0xFF121212), modifier = Modifier.padding(top = 14.dp),
                            )
                        }
                    }
                    ReaderOverlay(remember { readerUi().apply { visible = true; prefs = ReaderPrefs(theme = 1) } }, noActions)
                }
            }
        }
        shot("09-lector-controles-sepia")
    }

    /** What the library shows while the server answers, as a grid and as a list. */
    @Test
    fun libraryLoading() {
        var grid by mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent { AppTheme { Box(Modifier.fillMaxSize().background(shelf.bg)) { LoadingSkeleton(grid = grid) } } }
        compose.mainClock.advanceTimeBy(800)
        shot("04c-biblioteca-cargando")
        grid = false
        compose.mainClock.advanceTimeBy(800)
        shot("04d-biblioteca-cargando-lista")
    }

    /** The reading settings scrolled to margins, justification and brightness. */
    @Test
    fun readerTextMore() {
        compose.setContent {
            AppTheme {
                Box(Modifier.fillMaxSize().background(Color(0x66000000))) {
                    Column(Modifier.align(Alignment.BottomCenter).background(shelf.pane)) {
                        TextSheet(ReaderPrefs(font = 1, margins = 2, justify = true, brightness = 0.6f)) {}
                    }
                }
            }
        }
        compose.onNodeWithText("Brillo del sistema").performScrollTo()
        shot("10b-lector-texto-margenes-brillo")
    }

    /** Bookmarks and search inside the book. */
    @Test
    fun readerExtras() {
        val at = { href: String, p: Double ->
            org.readium.r2.shared.publication.Locator(
                href = Url(href)!!, mediaType = org.readium.r2.shared.util.mediatype.MediaType.XHTML,
                locations = org.readium.r2.shared.publication.Locator.Locations(progression = p, totalProgression = p),
            )
        }
        val marks = listOf(
            io.github.danielpereod.opdshelf.data.Bookmark(at("c1.xhtml", 0.12).toJSON().toString(), "Capítulo primero", 0.12, "En un lugar de la Mancha, de cuyo nombre no quiero acordarme"),
            io.github.danielpereod.opdshelf.data.Bookmark(at("c2.xhtml", 0.42).toJSON().toString(), "Capítulo segundo", 0.42),
        )
        val hits = listOf("Capítulo primero", "Capítulo segundo", "Capítulo tercero").mapIndexed { i, c ->
            SearchHit(at("c${i + 1}.xhtml", 0.1 + i * 0.3), c, "y así, del poco dormir y del mucho leer, se le secó el celebro, de manera que vino a perder el ", "hidalgo", " juicio, que no había otra")
        }
        var screen by mutableStateOf(0)
        compose.setContent {
            AppTheme {
                Box(Modifier.fillMaxSize().background(Color(0x66000000))) {
                    Column(Modifier.align(Alignment.BottomCenter).background(shelf.pane)) {
                        if (screen == 0) ContentsSheet(remember { readerUi().apply { toc = emptyList(); bookmarks = marks } }, noActions)
                        else if (screen == 2) ContentsSheet(remember { readerUi().apply { toc = emptyList(); bookmarks = marks.take(1); removedBookmark = marks[1] } }, noActions)
                        else SearchSheet(remember { readerUi().apply { searchQuery = "hidalgo"; searchResults = hits; searched = true } }, noActions)
                    }
                }
            }
        }
        listOf("12-lector-marcadores", "13-lector-buscar", "12b-lector-marcador-deshacer").forEachIndexed { i, name ->
            screen = i
            shot(name)
        }
    }

    /** Like [shot], with dialogs drawn over the screen: they live in windows of their own. */
    private fun shotWithDialogs(name: String) {
        repeat(6) {
            compose.waitForIdle()
            Thread.sleep(250)
            org.robolectric.shadows.ShadowLooper.idleMainLooper(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        dir!!.mkdirs()
        val global = Class.forName("android.view.WindowManagerGlobal")
        val instance = global.getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        val views = (global.getDeclaredField("mViews").apply { isAccessible = true }.get(instance) as List<android.view.View>).toList()
        val main = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(main.width, main.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread {
            val canvas = android.graphics.Canvas(bitmap)
            main.draw(canvas)
            views.filter { it !== main && it.width > 0 }.forEach { v ->
                canvas.drawColor(0x66000000)
                canvas.save()
                canvas.translate((main.width - v.width) / 2f, (main.height - v.height) / 2f)
                v.draw(canvas)
                canvas.restore()
            }
        }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Adding books from this device: the sheet, choosing a folder, and the upload itself. */
    @Test
    fun upload() {
        configure()
        val library = show()
        waitFor("Biblioteca")
        val cache = compose.activity.cacheDir
        val book = File(cache, "La Regenta.epub")
        File(System.getenv("UPLOAD_BOOK") ?: error("UPLOAD_BOOK")).copyTo(book, overwrite = true)
        val song = File(cache, "cancion.mp3").apply { writeText("x") }
        compose.runOnUiThread { library.prepareUpload(listOf(android.net.Uri.fromFile(book), android.net.Uri.fromFile(song))) }
        waitFor("al servidor")
        shotWithDialogs("subir-01-hoja")
        // The folder picker itself never goes idle under Robolectric, so the folder is set directly
        compose.waitUntil(15_000) { library.folders.value != null }
        compose.runOnUiThread { library.setUploadFolder("Clásicos") }
        waitFor("Clásicos")
        shotWithDialogs("subir-02-carpeta-elegida")
        click("Subir")
        waitFor("añadido a Clásicos")
        shot("subir-04-hecho")
    }
}
