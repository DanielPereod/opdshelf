package io.github.danielpereod.opdshelf.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.LibraryBooks
import androidx.compose.material.icons.outlined.DownloadDone
import androidx.compose.material.icons.outlined.FormatQuote
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.google.android.material.snackbar.Snackbar
import io.github.danielpereod.opdshelf.R
import io.github.danielpereod.opdshelf.app
import io.github.danielpereod.opdshelf.data.LocalBook
import io.github.danielpereod.opdshelf.data.Settings
import io.github.danielpereod.opdshelf.data.Shelf
import io.github.danielpereod.opdshelf.data.inside
import io.github.danielpereod.opdshelf.reader.ReaderActivity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val library: LibraryViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // The start screen's mark goes: behind the app there is just its background, in its appearance
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(AppearanceState.background(this)))
        val link = io.github.danielpereod.opdshelf.data.ConnectLink.parse(intent?.dataString)
        setContent { AppTheme { Main(library, link, ::openBook) } }
        if (savedInstanceState == null) receiveShared(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receiveShared(intent)
    }

    /**
     * Books shared from another app (Files, a browser's downloads, mail) go to the upload sheet;
     * a web page shared as its address (from a browser or a news app) is saved as an article.
     */
    private fun receiveShared(intent: Intent?) {
        val stream = intent?.let { androidx.core.content.IntentCompat.getParcelableExtra(it, Intent.EXTRA_STREAM, android.net.Uri::class.java) }
        val shared = intent?.getStringExtra(Intent.EXTRA_TEXT)
        if (intent?.action == Intent.ACTION_SEND && stream == null && !shared.isNullOrBlank()) {
            library.saveArticle(shared)
            // Handled once: turning the screen does not save it again
            intent.removeExtra(Intent.EXTRA_TEXT)
            return
        }
        val uris = when (intent?.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                androidx.core.content.IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, android.net.Uri::class.java),
            )
            Intent.ACTION_SEND_MULTIPLE -> androidx.core.content.IntentCompat
                .getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, android.net.Uri::class.java).orEmpty()
            else -> emptyList()
        }
        library.prepareUpload(uris)
    }

    private fun openBook(book: LocalBook) {
        startActivity(Intent(this, ReaderActivity::class.java).putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id))
    }
}

enum class Tab { Home, Library, Highlights, Settings }

private enum class Setup { Welcome, Connect }

@Composable
fun Main(library: LibraryViewModel, link: io.github.danielpereod.opdshelf.data.ConnectLink? = null, openBook: (LocalBook) -> Unit) {
    val context = LocalContext.current
    // Status and navigation bar icons follow the app's appearance, which can differ from the system's
    val view = androidx.compose.ui.platform.LocalView.current
    val dark = shelf.isDark
    if (!view.isInEditMode) androidx.compose.runtime.SideEffect {
        (view.context as? android.app.Activity)?.window?.let { window ->
            androidx.core.view.WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
    }
    var configured by remember { mutableStateOf(context.app.settings.isConfigured) }
    // Opened from the panel's QR code: straight to the filled-in connect form
    var setup by rememberSaveable { mutableStateOf(if (link != null) Setup.Connect else Setup.Welcome) }

    if (!configured) {
        AnimatedContent(setup, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "setup") { step ->
            when (step) {
                Setup.Welcome -> Scaffold(containerColor = shelf.bg) { WelcomeScreen({ setup = Setup.Connect }, Modifier.padding(it)) }
                Setup.Connect -> {
                    BackHandler { setup = Setup.Welcome }
                    Scaffold(containerColor = shelf.bg) {
                        ConnectScreen(
                            onConnected = { configured = true },
                            onBack = { setup = Setup.Welcome },
                            link = link,
                            modifier = Modifier.padding(it),
                        )
                    }
                }
            }
        }
        return
    }

    var tab by rememberSaveable { mutableStateOf(Tab.Library) }
    val snackbar = remember { SnackbarHostState() }
    val message by library.messages.collectAsState()
    val detail by library.detail.collectAsState()
    val page by library.page.collectAsState()
    val shelves by library.shelves.collectAsState()
    val query by library.query.collectAsState()
    val actions = remember { Actions(library) }
    ActionDialogs(library, actions)
    val actionLabel = message?.action?.let { stringResource(it) }
    LaunchedEffect(message) {
        message?.let {
            val result = snackbar.showSnackbar(it.text, actionLabel, withDismissAction = false, duration = androidx.compose.material3.SnackbarDuration.Long.takeIf { _ -> actionLabel != null } ?: androidx.compose.material3.SnackbarDuration.Short)
            library.messageShown()
            if (result == androidx.compose.material3.SnackbarResult.ActionPerformed) {
                it.book?.let(openBook)
                it.retry?.let { entry -> library.download(entry) }
            }
        }
    }
    LaunchedEffect(Unit) { library.openRoot() }
    // Back in the app: send what is waiting and read what changed on other devices
    // …and look for a new version of the app now and then
    // While it is on screen the server tells its changes as they happen
    androidx.lifecycle.compose.LifecycleStartEffect(Unit) {
        library.syncNow()
        library.checkForUpdate()
        library.listen(true)
        onStopOrDispose { library.listen(false) }
    }
    val upload by library.upload.collectAsState()
    upload?.let { UploadDialog(it, library) }
    val update by library.update.collectAsState()
    UpdateDialog(update, library)

    // Predictive back on details and statistics: the page shrinks and slides with the finger before it closes
    var backProgress by remember { mutableStateOf(0f) }
    // Details can open over a page; back closes them first
    val overlay = detail != null || page != null
    androidx.activity.compose.PredictiveBackHandler(enabled = overlay) { events ->
        try {
            events.collect { backProgress = it.progress }
            if (detail != null) library.closeDetail() else library.closePage()
        } finally {
            backProgress = 0f
        }
    }
    val inside = tab == Tab.Library && (shelves.size > 1 || query.isNotEmpty())
    BackHandler(enabled = !overlay && inside) { library.back() }
    BackHandler(enabled = !overlay && tab != Tab.Library && !inside) { tab = Tab.Library }

    // Phones have a bar at the bottom, small tablets a rail, and both the sidebar as a drawer;
    // from 840 dp the sidebar is always there, as on the web
    val permanent = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 840
    val wide = isWide && !permanent
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val openMenu: (() -> Unit)? = if (permanent) null else ({ scope.launch { drawer.open() } })
    val tabs = listOf(
        Triple(Tab.Home, Icons.Outlined.DownloadDone, R.string.tab_home),
        Triple(Tab.Library, Icons.AutoMirrored.Outlined.LibraryBooks, R.string.tab_library),
        Triple(Tab.Highlights, Icons.Outlined.FormatQuote, R.string.tab_highlights),
        Triple(Tab.Settings, Icons.Outlined.Settings, R.string.tab_settings),
    )
    val select: (Tab) -> Unit = {
        if (detail != null) library.closeDetail()
        library.closePage()
        tab = it
    }
    val openShelf: (Shelf) -> Unit = { select(Tab.Library); library.openShelf(it) }
    val sidebar: @Composable (Modifier) -> Unit = { m ->
        fun go(what: () -> Unit) { scope.launch { drawer.close() }; what() }
        Sidebar(
            library, actions, tab.takeIf { !overlay }, page.takeIf { detail == null },
            onShelf = { go { openShelf(it) } }, onTab = { go { select(it) } },
            onPage = { go { library.closeDetail(); library.openPage(it) } }, modifier = m,
        )
    }
    Drawer(permanent, drawer, enabled = !overlay && tab != Tab.Settings, sidebar) {
    Scaffold(
        containerColor = shelf.bg,
        snackbarHost = {
            SnackbarHost(snackbar) {
                Snackbar(
                    it, containerColor = shelf.fg, contentColor = shelf.inverse, actionColor = shelf.inverse,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                )
            }
        },
        bottomBar = {
            // Phones: a bar at the bottom. Wide screens get a rail at the side instead.
            if (!overlay && !wide && !permanent) {
                Column {
                    HorizontalDivider(color = shelf.line)
                    NavigationBar(containerColor = shelf.pane, tonalElevation = 0.dp) {
                        val colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = shelf.fg, selectedTextColor = shelf.fg, indicatorColor = shelf.soft,
                            unselectedIconColor = shelf.muted, unselectedTextColor = shelf.muted,
                        )
                        tabs.forEach { (t, icon, label) ->
                            NavigationBarItem(
                                selected = tab == t, onClick = { select(t) }, colors = colors,
                                icon = { Icon(icon, null) },
                                label = { Text(stringResource(label), fontWeight = FontWeight.Medium, maxLines = 1) },
                            )
                        }
                    }
                }
            }
        },
    ) { padding ->
      Row(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
        if (permanent) {
            sidebar(Modifier.width(272.dp))
            androidx.compose.foundation.layout.Box(Modifier.fillMaxHeight().width(1.dp).background(shelf.line))
        }
        if (wide) {
            NavigationRail(
                containerColor = shelf.pane,
                header = { Logo(32.dp, Modifier.padding(vertical = 12.dp)) },
            ) {
                val colors = NavigationRailItemDefaults.colors(
                    selectedIconColor = shelf.fg, selectedTextColor = shelf.fg, indicatorColor = shelf.soft,
                    unselectedIconColor = shelf.muted, unselectedTextColor = shelf.muted,
                )
                Spacer(Modifier.height(Space.s))
                tabs.forEach { (t, icon, label) ->
                    NavigationRailItem(
                        selected = tab == t && !overlay, onClick = { select(t) }, colors = colors,
                        icon = { Icon(icon, null) },
                        label = { Text(stringResource(label), fontWeight = FontWeight.Medium, maxLines = 1) },
                        modifier = Modifier.padding(vertical = Space.xs),
                    )
                }
            }
            androidx.compose.foundation.layout.Box(Modifier.fillMaxHeight().width(1.dp).background(shelf.line))
        }
        val current = detail
        // The last details shown, so they can fade out after closing
        var shownDetail by remember { mutableStateOf(current) }
        if (current != null) shownDetail = current
        val screen: Any = if (current != null) "detail" else page ?: tab
        AnimatedContent(
            screen, modifier = Modifier.weight(1f),
            transitionSpec = {
                // Pages open over the tabs, and details over both, the same way
                val depth = { s: Any -> when (s) { "detail" -> 2; is Page -> 1; else -> 0 } }
                val toDetail = depth(targetState) > depth(initialState)
                val fromDetail = depth(targetState) < depth(initialState)
                when {
                    // Details come in from the side a little; going back they leave the same way
                    toDetail -> (fadeIn(tween(220)) + slideInHorizontally(tween(220)) { it / 10 }) togetherWith fadeOut(tween(90))
                    fromDetail -> fadeIn(tween(220, delayMillis = 60)) togetherWith (fadeOut(tween(150)) + slideOutHorizontally(tween(150)) { it / 10 })
                    // Tabs fade through, as Material asks for peer destinations
                    else -> (fadeIn(tween(210, delayMillis = 90)) + scaleIn(tween(210, delayMillis = 90), initialScale = 0.96f)) togetherWith fadeOut(tween(90))
                }
            },
            label = "screen",
        ) { target ->
            val modifier = Modifier.fillMaxSize()
            // Follows the finger on a predictive back
            val pageBack = Modifier.graphicsLayer {
                val p = if (target == screen) backProgress else 0f
                val scale = 1f - 0.1f * p
                scaleX = scale; scaleY = scale
                translationX = p * 32.dp.toPx()
                shape = androidx.compose.foundation.shape.RoundedCornerShape((p * 28).dp)
                clip = p > 0f
            }
            when (target) {
                "detail" -> shownDetail?.let { d ->
                    DetailScreen(
                        library, d, actions, openBook, modifier = modifier.then(pageBack),
                        openShelf = { if (tab == Tab.Library && page == null) { library.closeDetail(); library.pushShelf(it) } else openShelf(it) },
                    )
                }
                Page.Stats -> StatsScreen(library, { library.closePage() }, openBook, modifier.then(pageBack))
                Page.Devices -> DevicesScreen(library, { library.closePage() }, { library.openPage(Page.Connections) }, modifier.then(pageBack))
                Page.Maintenance -> MaintenanceScreen(library, actions, openBook, { library.closePage() }, modifier.then(pageBack))
                Page.Connections -> ConnectionsScreen(library, { library.closePage() }, modifier.then(pageBack))
                Page.Server -> ServerScreen(library, { library.closePage() }, modifier.then(pageBack))
                Tab.Home -> HomeScreen(
                    library, openBook,
                    showDetail = { library.showDetail(it) },
                    goExplore = { tab = Tab.Library },
                    modifier = modifier,
                    openMenu = openMenu,
                    openStats = { library.openPage(Page.Stats) },
                )
                Tab.Library -> LibraryScreen(library, actions, openBook, openMenu, modifier)
                Tab.Highlights -> HighlightsScreen(library, modifier)
                Tab.Settings -> SettingsScreen(
                    library,
                    onSaved = { library.openRoot(); library.listen(true) }, openPage = { library.openPage(it) },
                    onDisconnect = {
                        configured = false
                        setup = Setup.Welcome
                    },
                    modifier = modifier,
                )
            }
        }
      }
    }
    }
}

/** The sidebar as a drawer over the app; nothing where it is always on screen. */
@Composable
private fun Drawer(permanent: Boolean, state: DrawerState, enabled: Boolean, sidebar: @Composable (Modifier) -> Unit, content: @Composable () -> Unit) {
    if (permanent) content()
    else ModalNavigationDrawer(
        drawerState = state, gesturesEnabled = enabled || state.isOpen,
        drawerContent = {
            ModalDrawerSheet(state, Modifier.widthIn(max = 320.dp), drawerShape = androidx.compose.ui.graphics.RectangleShape, drawerContainerColor = shelf.pane) {
                sidebar(Modifier.fillMaxWidth())
            }
        },
        content = content,
    )
}
