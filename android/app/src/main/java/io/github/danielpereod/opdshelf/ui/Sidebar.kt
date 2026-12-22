package io.github.danielpereod.opdshelf.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.automirrored.outlined.LibraryBooks
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.DownloadDone
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FormatQuote
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.danielpereod.opdshelf.R
import io.github.danielpereod.opdshelf.data.Counted
import io.github.danielpereod.opdshelf.data.Shelf
import io.github.danielpereod.opdshelf.data.inside
import io.github.danielpereod.opdshelf.data.tree

/** The web panel's sidebar: the shelves with their counts, the activity, authors, series, folders and formats. */
@Composable
fun Sidebar(
    library: LibraryViewModel,
    actions: Actions,
    /** The tab on screen; null when a page over the tabs is. */
    tab: Tab?,
    page: Page?,
    onShelf: (Shelf) -> Unit,
    onTab: (Tab) -> Unit,
    onPage: (Page) -> Unit,
    modifier: Modifier = Modifier,
) {
    val counts by library.counts.collectAsState()
    val catalog by library.catalog.collectAsState()
    val shelves by library.shelves.collectAsState()
    val local by library.books.collectAsState()
    val server by library.server.collectAsState()
    val live by library.live.collectAsState()
    val palette = io.github.danielpereod.opdshelf.ui.shelf
    val shelf = shelves.last().takeIf { tab == Tab.Library }
    val readOnly = server?.readOnly == true
    val folders = catalog.folders.orEmpty()

    // The sections opened, and the folders whose subfolders show
    var open by rememberSaveable { mutableStateOf(listOf<String>()) }
    var openFolders by rememberSaveable { mutableStateOf(listOf<String>()) }
    fun flip(section: String) { open = if (section in open) open - section else open + section }

    Column(modifier.fillMaxHeight().background(palette.pane)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = Space.l), verticalAlignment = Alignment.CenterVertically) {
            Logo(28.dp)
            Spacer(Modifier.width(Space.m))
            Text(stringResource(R.string.app_name), color = palette.fg, fontSize = TextSize.subtitle, fontWeight = FontWeight.Bold)
        }
        LazyColumn(Modifier.weight(1f).padding(horizontal = Space.s)) {
            item { NavItem(Icons.Outlined.DownloadDone, stringResource(R.string.on_device), local.size, tab == Tab.Home) { onTab(Tab.Home) } }
            val main = listOf(
                Triple(Shelf.All, Icons.AutoMirrored.Outlined.LibraryBooks, counts.all),
                Triple(Shelf.Articles, Icons.AutoMirrored.Outlined.Article, counts.articles),
                Triple(Shelf.Reading, Icons.AutoMirrored.Outlined.MenuBook, counts.reading),
                Triple(Shelf.Finished, Icons.Outlined.CheckCircle, counts.finished),
                Triple(Shelf.NotStarted, Icons.Outlined.BookmarkBorder, counts.notStarted),
                Triple(Shelf.Recent, Icons.Outlined.Schedule, counts.recent),
                Triple(Shelf.Incomplete, Icons.Outlined.ErrorOutline, counts.incomplete),
            )
            items(main) { (s, icon, count) -> NavItem(icon, shelfName(s), count, shelf == s) { onShelf(s) } }

            item { SideTitle(stringResource(R.string.side_activity)) }
            item {
                NavItem(Icons.Outlined.Devices, stringResource(R.string.devices), null, page == Page.Devices, trailing = {
                    LiveDot(live, Modifier.padding(end = Space.xs))
                }) { onPage(Page.Devices) }
            }
            item { NavItem(Icons.Outlined.FormatQuote, stringResource(R.string.tab_highlights), null, tab == Tab.Highlights) { onTab(Tab.Highlights) } }
            item { NavItem(Icons.Outlined.BarChart, stringResource(R.string.statistics), null, page == Page.Stats) { onPage(Page.Stats) } }

            names("authors", R.string.section_authors, counts.authors, open, ::flip) { NavItem(null, it.name, it.count, shelf == Shelf.Author(it.name)) { onShelf(Shelf.Author(it.name)) } }
            names("series", R.string.section_series, counts.series, open, ::flip) { NavItem(null, it.name, it.count, shelf == Shelf.Series(it.name)) { onShelf(Shelf.Series(it.name)) } }

            item {
                SideTitle(stringResource(R.string.section_folders)) {
                    if (!readOnly) IconButton(onClick = { actions.newFolderIn = "" }) {
                        Icon(Icons.Outlined.Add, stringResource(R.string.new_folder), tint = palette.fg, modifier = Modifier.size(20.dp))
                    }
                }
            }
            if (counts.top > 0 && folders.isNotEmpty()) item {
                NavItem(Icons.Outlined.Home, stringResource(R.string.library_top), counts.top, shelf == Shelf.Folder("")) { onShelf(Shelf.Folder("")) }
            }
            items(folders.tree(openFolders.toSet()), key = { "folder:" + it.path }) { folder ->
                val parent = folders.inside(folder.path).isNotEmpty()
                val opened = folder.path in openFolders
                NavItem(
                    Icons.Outlined.Folder, folder.name, folder.count, shelf == Shelf.Folder(folder.path), depth = folder.depth,
                    leading = if (!parent) null else ({
                        val label = stringResource(if (opened) R.string.fold else R.string.unfold, folder.name)
                        Box(
                            Modifier.size(40.dp).clip(CircleShape).clickable(role = Role.Button) {
                                openFolders = if (opened) openFolders - folder.path else openFolders + folder.path
                            },
                            contentAlignment = Alignment.Center,
                        ) { Icon(Icons.Outlined.ExpandMore, label, tint = palette.muted, modifier = Modifier.size(20.dp).rotate(if (opened) 0f else -90f)) }
                    }),
                    trailing = if (readOnly) null else ({ MoreMenu(stringResource(R.string.more_options, folder.name), folderMenu(actions, folder)) }),
                ) { onShelf(Shelf.Folder(folder.path)) }
            }
            if (folders.isEmpty() && !readOnly) item {
                NavItem(Icons.Outlined.CreateNewFolder, stringResource(R.string.new_folder), null, false) { actions.newFolderIn = "" }
            }
            names("formats", R.string.section_formats, counts.formats, open, ::flip) { NavItem(null, it.name, it.count, shelf == Shelf.Format(it.name)) { onShelf(Shelf.Format(it.name)) } }
            item { Spacer(Modifier.size(Space.l)) }
        }
        HorizontalDivider(color = palette.line)
        Box(Modifier.padding(Space.s)) {
            NavItem(Icons.Outlined.Settings, stringResource(R.string.tab_settings), null, tab == Tab.Settings) { onTab(Tab.Settings) }
        }
    }
}

/** A section that opens to a list of names; nothing when there are none. */
private fun LazyListScope.names(
    key: String,
    title: Int,
    list: List<Counted>,
    open: List<String>,
    flip: (String) -> Unit,
    row: @Composable (Counted) -> Unit,
) {
    if (list.isEmpty()) return
    val opened = key in open
    item(key) {
        val name = stringResource(title)
        SideTitle(name, Modifier.clip(RoundedCornerShape(6.dp)).clickable(role = Role.Button, onClickLabel = stringResource(if (opened) R.string.fold else R.string.unfold, name)) { flip(key) }) {
            Icon(Icons.Outlined.ExpandMore, null, tint = shelf.muted, modifier = Modifier.padding(end = Space.m).size(20.dp).rotate(if (opened) 0f else -90f))
        }
    }
    if (opened) items(list, key = { "$key:${it.name}" }) { row(it) }
}

@Composable
private fun SideTitle(text: String, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {}) {
    Row(modifier.padding(top = Space.m).fillMaxWidth().heightIn(min = 48.dp).padding(start = Space.m), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text.uppercase(), color = shelf.muted, fontSize = TextSize.caption, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).semantics { heading() },
        )
        trailing()
    }
}

@Composable
private fun NavItem(
    icon: ImageVector?,
    label: String,
    count: Int?,
    selected: Boolean,
    depth: Int = 0,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(6.dp)).background(if (selected) shelf.soft else Color.Transparent)
            .selectable(selected, role = Role.Tab, onClick = onClick)
            .padding(start = 16.dp * depth + if (leading != null) 0.dp else Space.m, end = if (trailing != null) 0.dp else Space.m),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading?.invoke()
        if (icon != null) {
            Icon(icon, null, tint = if (selected) shelf.fg else shelf.muted, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(Space.m))
        }
        Text(
            label, color = shelf.fg, fontSize = TextSize.body, lineHeight = 20.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        if (count != null) {
            Spacer(Modifier.width(Space.s))
            Text(count.toString(), color = shelf.muted, fontSize = TextSize.label, fontFamily = Mono)
        }
        trailing?.invoke()
    }
}

/** Green while the server tells its changes as they happen. */
@Composable
fun LiveDot(live: Boolean, modifier: Modifier = Modifier) {
    val label = stringResource(if (live) R.string.live else R.string.connecting)
    Box(modifier.size(8.dp).clip(CircleShape).background(if (live) shelf.ok else shelf.lineStrong).semantics { contentDescription = label })
}

/** What a shelf is called over its books. */
@Composable
fun shelfName(shelf: Shelf): String = when (shelf) {
    Shelf.All -> stringResource(R.string.shelf_all)
    Shelf.Articles -> stringResource(R.string.section_articles)
    Shelf.Reading -> stringResource(R.string.filter_reading)
    Shelf.Finished -> stringResource(R.string.filter_finished)
    Shelf.NotStarted -> stringResource(R.string.filter_unread)
    Shelf.Recent -> stringResource(R.string.shelf_recent)
    Shelf.Incomplete -> stringResource(R.string.shelf_incomplete)
    is Shelf.Author -> shelf.name
    is Shelf.Series -> shelf.name
    is Shelf.Format -> shelf.name
    is Shelf.Folder -> shelf.path.substringAfterLast('/').ifEmpty { stringResource(R.string.library_top) }
}
