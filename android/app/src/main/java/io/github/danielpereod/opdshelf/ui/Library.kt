package io.github.danielpereod.opdshelf.ui

import androidx.compose.animation.core.animateFloat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.automirrored.outlined.LibraryBooks
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.automirrored.outlined.Sort
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.Deselect
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.DownloadDone
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOff
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.RemoveDone
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.ImageLoader
import io.github.danielpereod.opdshelf.R
import io.github.danielpereod.opdshelf.app
import io.github.danielpereod.opdshelf.data.BookSort
import io.github.danielpereod.opdshelf.data.CatalogBook
import io.github.danielpereod.opdshelf.data.LocalBook
import io.github.danielpereod.opdshelf.data.LocalIndex
import io.github.danielpereod.opdshelf.data.RemoteReading
import io.github.danielpereod.opdshelf.data.ServerFolder
import io.github.danielpereod.opdshelf.data.Shelf
import io.github.danielpereod.opdshelf.data.inside

private val sortNames = mapOf(
    BookSort.Newest to R.string.order_newest, BookSort.Title to R.string.order_title, BookSort.TitleDesc to R.string.order_title_desc,
    BookSort.Author to R.string.order_author, BookSort.Progress to R.string.sort_progress, BookSort.Size to R.string.order_size,
    BookSort.Folder to R.string.order_folder, BookSort.Format to R.string.order_format,
)

/** The server's library, a shelf at a time, as the web panel shows it. */
@Composable
fun LibraryScreen(
    library: LibraryViewModel,
    actions: Actions,
    openBook: (LocalBook) -> Unit,
    /** Opens the sidebar; null where it is always on screen. */
    openMenu: (() -> Unit)?,
    modifier: Modifier,
) {
    val catalog by library.catalog.collectAsState()
    val content by library.content.collectAsState()
    val shelves by library.shelves.collectAsState()
    val query by library.query.collectAsState()
    val sort by library.sort.collectAsState()
    val reading by library.reading.collectAsState()
    val downloads by library.downloads.collectAsState()
    val local by library.books.collectAsState()
    val server by library.server.collectAsState()
    val index = remember(local) { LocalIndex(local) }
    val loader = rememberImageLoader()
    val settings = LocalContext.current.app.settings
    val address = settings.serverUrl
    val shelfOpen = shelves.last()
    val folder = (shelfOpen as? Shelf.Folder)?.path
    val readOnly = server?.readOnly == true
    val books = content.books
    var grid by remember { mutableStateOf(settings.exploreGrid) }
    var savingArticle by rememberSaveable { mutableStateOf(false) }

    // Selecting starts with its button or a long press, on the shelf it was started in
    var selecting by rememberSaveable(shelfOpen.toString()) { mutableStateOf(false) }
    var picked by rememberSaveable(shelfOpen.toString()) { mutableStateOf(listOf<String>()) }
    fun stop() { selecting = false; picked = emptyList() }
    fun toggle(book: CatalogBook) {
        selecting = true
        picked = if (book.id in picked) picked - book.id else picked + book.id
    }
    BackHandler(selecting) { stop() }
    // Books that are gone drop out of the selection
    LaunchedEffect(catalog.books) { if (picked.isNotEmpty()) picked = picked.filter { catalog.find(it) != null } }

    val pickBooks = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { library.prepareUpload(it) }
    if (savingArticle) ArticleDialog(onSave = { savingArticle = false; library.saveArticle(it) }, onDismiss = { savingArticle = false })

    // Search slides away while scrolling down and comes back on the way up, so short
    // screens (phones on their side) keep room for the books
    var toolsShown by remember { mutableStateOf(true) }
    val hideOnScroll = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y < -8f) toolsShown = false
                if (available.y > 8f) toolsShown = true
                return Offset.Zero
            }
        }
    }
    val focus = LocalFocusManager.current

    Column(modifier.fillMaxSize().background(shelf.bg)) {
        if (selecting) {
            Header(
                pluralStringResource(R.plurals.selected_count, picked.size, picked.size), onBack = { stop() },
                backIcon = Icons.Outlined.Close, backLabel = stringResource(R.string.clear_selection), titleMaxLines = 1,
                actions = {
                    val ids = books.map { it.id }
                    val all = allPicked(picked, ids)
                    if (ids.isNotEmpty()) IconButton(onClick = { picked = toggleAll(picked, ids) }) {
                        Icon(
                            if (all) Icons.Outlined.Deselect else Icons.Outlined.SelectAll,
                            stringResource(if (all) R.string.deselect_all else R.string.select_all), tint = shelf.fg,
                        )
                    }
                },
            )
            val chosen = picked.mapNotNull { catalog.find(it) }
            Row(
                Modifier.fillMaxWidth().background(shelf.pane).horizontalScroll(rememberScrollState()).padding(horizontal = edgePadding, vertical = Space.xs),
                horizontalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                BulkButton(Icons.Outlined.Download, R.string.download, chosen.any { index.of(it) == null }) { library.download(chosen); stop() }
                if (!readOnly) BulkButton(Icons.AutoMirrored.Outlined.DriveFileMove, R.string.move_to_folder, chosen.isNotEmpty()) { actions.move(chosen, ::stop) }
                BulkButton(Icons.Outlined.DoneAll, R.string.mark_finished, chosen.isNotEmpty()) { library.setFinished(chosen, true); stop() }
                BulkButton(Icons.Outlined.RemoveDone, R.string.mark_unfinished, chosen.isNotEmpty()) { library.setFinished(chosen, false); stop() }
                if (!readOnly) BulkButton(Icons.Outlined.DeleteForever, R.string.delete_from_server, chosen.isNotEmpty(), destructive = true) { actions.delete(chosen, ::stop) }
            }
            HorizontalDivider(color = shelf.line)
        } else {
            Header(
                shelfName(shelfOpen), count = books.size.takeIf { catalog.loaded },
                onBack = openMenu, backIcon = Icons.Outlined.Menu, backLabel = stringResource(R.string.shelves), titleMaxLines = 1,
                actions = {
                    catalog.folders?.firstOrNull { it.path == folder }?.takeIf { !readOnly }?.let {
                        MoreMenu(stringResource(R.string.more_options, it.name), folderMenu(actions, it))
                    }
                    ViewSwitch(grid) { grid = it; settings.exploreGrid = it }
                    val articles = shelfOpen == Shelf.Articles
                    if (!readOnly) MainIconButton(
                        if (articles) Icons.Outlined.Add else Icons.Outlined.Upload,
                        stringResource(if (articles) R.string.save_article else R.string.add_books),
                    ) { if (articles) savingArticle = true else pickBooks.launch(bookMimeTypes) }
                },
            )
            AnimatedVisibility(toolsShown || query.isNotEmpty()) {
                Column(Modifier.background(shelf.pane)) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = edgePadding, end = Space.xs, top = Space.s, bottom = Space.s),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SearchBox(query, { library.search(it) }, stringResource(R.string.search), onSearch = { focus.clearFocus() }, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(Space.s))
                        SortButton(sort) { library.setSort(it) }
                        TextButton(onClick = { selecting = true }, enabled = books.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(
                                stringResource(R.string.select), color = if (books.isNotEmpty()) shelf.fg else shelf.muted,
                                fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold, maxLines = 1,
                            )
                        }
                    }
                    HorizontalDivider(color = shelf.line)
                }
            }
        }

        Refreshable(catalog.loading, { library.refresh() }) {
            when {
                !catalog.loaded && catalog.error != null -> EmptyState(
                    icon = Icons.Outlined.CloudOff, title = stringResource(R.string.cannot_load_title), text = catalog.error.orEmpty(),
                    action = stringResource(R.string.retry), onAction = { library.refresh() },
                )
                !catalog.loaded -> LoadingSkeleton(grid)
                else -> {
                    val list = remember(shelfOpen) { LazyGridState() }
                    LaunchedEffect(query, sort) { list.scrollToItem(0) }
                    val wide = isWide
                    val everyRow: androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
                    val edge = edgePadding
                    // The blocks over the books: at the margins in the grid, whose cells already leave them
                    val inset = if (grid) Modifier else Modifier.padding(horizontal = edge)
                    val subfolders = if (folder.isNullOrEmpty() || query.isNotBlank() || selecting) emptyList() else catalog.folders.orEmpty().inside(folder)
                    val goOn = remember(shelfOpen, query, selecting, reading, catalog.books) {
                        if (shelfOpen != Shelf.All || query.isNotBlank() || selecting) emptyList()
                        else catalog.books.filter { !it.isArticle && reading[it.path]?.finished == false }.sortedByDescending { reading[it.path]?.at ?: 0 }.take(10)
                    }
                    LazyVerticalGrid(
                        state = list,
                        columns = if (grid) GridCells.Adaptive(gridCellWidth) else GridCells.Fixed(1),
                        contentPadding = if (grid) PaddingValues(horizontal = edge, vertical = Space.l) else PaddingValues(bottom = Space.xl),
                        horizontalArrangement = Arrangement.spacedBy(if (!grid) 0.dp else if (wide) Space.l else Space.m),
                        verticalArrangement = Arrangement.spacedBy(if (grid) Space.xl else 0.dp),
                        modifier = Modifier.fillMaxSize().nestedScroll(hideOnScroll),
                    ) {
                        if (catalog.error != null) item(span = everyRow) {
                            Band(
                                stringResource(R.string.library_offline, relativeTime(catalog.fetchedAt)), Icons.Outlined.CloudOff,
                                if (grid) Modifier else inset.padding(vertical = Space.s), stringResource(R.string.retry),
                            ) { library.refresh() }
                        }
                        if (readOnly && shelfOpen == Shelf.All && query.isBlank()) item(span = everyRow) {
                            Band(stringResource(R.string.read_only_band), Icons.Outlined.Lock, if (grid) Modifier else inset.padding(vertical = Space.s))
                        }
                        if (folder != null && '/' in folder && !selecting) item(span = everyRow) {
                            Breadcrumb(folder, inset) { library.pushShelf(Shelf.Folder(it)) }
                        }
                        if (goOn.isNotEmpty()) item(key = "continue", span = everyRow) {
                            Column(if (grid) Modifier else Modifier.padding(vertical = Space.s)) {
                                SectionTitle(stringResource(R.string.continue_reading), inset) {
                                    Text(
                                        stringResource(R.string.see_all), color = shelf.muted, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.clip(RoundedCornerShape(4.dp)).clickable(role = Role.Button) { library.openShelf(Shelf.Reading) }.padding(Space.s),
                                    )
                                }
                                LazyRow(
                                    horizontalArrangement = Arrangement.spacedBy(Space.m),
                                    contentPadding = if (grid) PaddingValues(0.dp) else PaddingValues(horizontal = edge),
                                ) {
                                    items(goOn, key = { it.id }) { book ->
                                        ContinueSmall(book, reading.getValue(book.path), address, loader, downloads[book.id]) { library.read(book, openBook) }
                                    }
                                }
                            }
                        }
                        items(subfolders, key = { "folder:" + it.path }, span = { GridItemSpan(maxLineSpan) }) { sub ->
                            FolderRow(sub, if (readOnly) emptyList() else folderMenu(actions, sub), boxed = grid) { library.pushShelf(Shelf.Folder(sub.path)) }
                        }
                        items(books, key = { it.id }) { book ->
                            val mine = index.of(book)
                            val downloading = downloads[book.id]
                            val onDownload: (() -> Unit)? = if (mine == null && downloading == null && !selecting) {
                                { library.download(book) }
                            } else null
                            val at = reading[book.path]
                            val menu = bookMenu(library, actions, book, mine, downloading != null, at?.finished == true, readOnly, openBook)
                            val click = { if (selecting) toggle(book) else library.showDetail(book) }
                            if (grid) BookTile(
                                title = book.shownTitle, authors = book.authors, cover = book.thumbUrl(address), loader = loader,
                                onClick = click, onLongClick = { toggle(book) }, longClickLabel = stringResource(R.string.select),
                                selected = if (selecting) book.id in picked else null,
                                progress = at?.percentage, finished = at?.finished == true,
                                downloaded = mine != null, downloading = downloading, onDownload = onDownload, menu = menu,
                            ) else BookRow(
                                book, address, loader, onClick = click, onLongClick = { toggle(book) },
                                selected = if (selecting) book.id in picked else null, reading = at,
                                downloaded = mine != null, downloading = downloading, onDownload = onDownload, menu = menu,
                            )
                        }
                        if (books.isEmpty() && subfolders.isEmpty() && content.shelf == shelfOpen) item(span = everyRow) {
                            NoBooks(shelfOpen, query, catalog.books.isEmpty(), readOnly, { library.search("") }) {
                                if (shelfOpen == Shelf.Articles) savingArticle = true else pickBooks.launch(bookMimeTypes)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Why there is nothing on a shelf, and what to do about it. */
@Composable
private fun NoBooks(shelf: Shelf, query: String, empty: Boolean, readOnly: Boolean, clearSearch: () -> Unit, add: () -> Unit) {
    data class Said(val icon: ImageVector, val title: Int, val text: Int, val action: Int? = null, val run: () -> Unit = {})
    val said = when {
        query.isNotBlank() -> Said(Icons.Outlined.SearchOff, R.string.no_results, R.string.no_results_text, R.string.clear_search, clearSearch)
        shelf == Shelf.Articles -> Said(Icons.AutoMirrored.Outlined.Article, R.string.empty_articles, R.string.empty_articles_text, R.string.save_article.takeIf { !readOnly }, add)
        empty -> Said(Icons.AutoMirrored.Outlined.LibraryBooks, R.string.empty_library, R.string.empty_library_text, R.string.add_books.takeIf { !readOnly }, add)
        shelf is Shelf.Folder -> Said(Icons.Outlined.FolderOff, R.string.empty_folder, R.string.empty_folder_text, R.string.add_books.takeIf { !readOnly }, add)
        shelf == Shelf.Reading -> Said(Icons.AutoMirrored.Outlined.MenuBook, R.string.empty_reading, R.string.empty_reading_text)
        shelf == Shelf.Finished -> Said(Icons.Outlined.CheckCircle, R.string.empty_finished, R.string.empty_finished_text)
        shelf == Shelf.Incomplete -> Said(Icons.Outlined.CheckCircle, R.string.empty_incomplete, R.string.empty_incomplete_text)
        else -> Said(Icons.AutoMirrored.Outlined.LibraryBooks, R.string.empty_feed, R.string.no_books_filter_text)
    }
    Box(Modifier.fillMaxWidth().height(420.dp)) {
        EmptyState(icon = said.icon, title = stringResource(said.title), text = stringResource(said.text), action = said.action?.let { stringResource(it) }, onAction = said.run)
    }
}

/** The address of a web page to keep as an article. */
@Composable
private fun ArticleDialog(onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var url by rememberSaveable { mutableStateOf("") }
    val valid = url.isNotBlank()
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.save_article), color = shelf.fg) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.l)) {
                Text(stringResource(R.string.save_article_text), color = shelf.muted, fontSize = TextSize.bodySmall, lineHeight = 20.sp)
                LabeledField(
                    stringResource(R.string.web_address), url, { url = it }, placeholder = "https://", keyboardType = KeyboardType.Uri,
                    imeAction = androidx.compose.ui.text.input.ImeAction.Done, onImeAction = { if (valid) onSave(url.trim()) }, autoCorrect = false,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(url.trim()) }, enabled = valid) {
                Text(stringResource(R.string.save), color = if (valid) shelf.fg else shelf.muted, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), color = shelf.fg) } },
        containerColor = shelf.pane, shape = RoundedCornerShape(12.dp),
    )
}

/** The web's list/grid switch: two icons in a hairline box. */
@Composable
private fun ViewSwitch(grid: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.padding(end = Space.s).clip(RoundedCornerShape(8.dp)).border(1.dp, shelf.lineStrong, RoundedCornerShape(8.dp)).padding(2.dp)) {
        SwitchOption(Icons.AutoMirrored.Outlined.ViewList, stringResource(R.string.view_list), !grid) { onChange(false) }
        SwitchOption(Icons.Outlined.GridView, stringResource(R.string.view_grid), grid) { onChange(true) }
    }
}

@Composable
private fun SwitchOption(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(width = 40.dp, height = 40.dp).clip(RoundedCornerShape(6.dp))
            .background(if (selected) shelf.soft else shelf.pane)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = if (selected) shelf.fg else shelf.muted, modifier = Modifier.size(20.dp)) }
}

/** The main action of a screen in its header: the web's solid button, only its icon. */
@Composable
private fun MainIconButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(
        Modifier.padding(end = Space.s).size(44.dp).clip(RoundedCornerShape(6.dp)).background(shelf.fg).clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = shelf.inverse, modifier = Modifier.size(22.dp)) }
}

@Composable
private fun SortButton(sort: BookSort, onChange: (BookSort) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Box(
            Modifier.size(48.dp).clip(RoundedCornerShape(6.dp)).border(1.dp, shelf.lineStrong, RoundedCornerShape(6.dp)).clickable(role = Role.Button) { open = true },
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.AutoMirrored.Outlined.Sort, stringResource(R.string.sort_by), tint = shelf.fg, modifier = Modifier.size(20.dp)) }
        DropdownMenu(open, { open = false }, containerColor = shelf.pane) {
            BookSort.entries.forEach { s ->
                DropdownMenuItem(
                    text = { Text(stringResource(sortNames.getValue(s)), color = shelf.fg, fontWeight = if (s == sort) FontWeight.Bold else FontWeight.Normal) },
                    trailingIcon = { if (s == sort) Icon(Icons.Outlined.Check, null, tint = shelf.fg) },
                    onClick = { open = false; onChange(s) },
                )
            }
        }
    }
}

@Composable
private fun BulkButton(icon: ImageVector, label: Int, enabled: Boolean, destructive: Boolean = false, onClick: () -> Unit) {
    val color = if (!enabled) shelf.muted else if (destructive) shelf.danger else shelf.fg
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Icon(icon, null, tint = color, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(Space.s))
        Text(stringResource(label), color = color, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** The folders above the one open, each a tap away. */
@Composable
private fun Breadcrumb(path: String, modifier: Modifier, onOpen: (String) -> Unit) {
    val parts = path.split('/')
    Row(modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        parts.forEachIndexed { i, name ->
            val last = i == parts.lastIndex
            if (i > 0) Icon(Icons.Outlined.ChevronRight, null, tint = shelf.muted, modifier = Modifier.size(18.dp))
            Text(
                name, color = if (last) shelf.muted else shelf.fg, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(4.dp))
                    .clickable(enabled = !last, role = Role.Button) { onOpen(parts.take(i + 1).joinToString("/")) }
                    .padding(horizontal = Space.xs, vertical = Space.m),
            )
        }
    }
}

/** A book being read, in the row over the library. */
@Composable
private fun ContinueSmall(book: CatalogBook, reading: RemoteReading, address: String, loader: ImageLoader, downloading: Float?, onClick: () -> Unit) {
    Row(
        Modifier.width(272.dp).clip(RoundedCornerShape(8.dp)).background(shelf.pane).border(1.dp, shelf.line, RoundedCornerShape(8.dp))
            .clickable(onClickLabel = stringResource(R.string.continue_reading), onClick = onClick).padding(Space.m),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(book.thumbUrl(address), book.shownTitle, null, loader, Modifier.size(width = 52.dp, height = 78.dp))
        Spacer(Modifier.width(Space.m))
        Column(Modifier.weight(1f)) {
            Text(book.shownTitle, color = shelf.fg, fontSize = TextSize.body, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (downloading != null) stringResource(R.string.downloading, percent(downloading.toDouble()))
                else listOf(percent(reading.percentage), reading.device).filter { it.isNotBlank() }.joinToString(" · "),
                color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            ReadBar(downloading ?: reading.percentage.toFloat(), Modifier.fillMaxWidth().padding(vertical = 0.dp))
            Spacer(Modifier.height(Space.xs))
            if (reading.at > 0) Text(relativeTime(reading.at * 1000), color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp, maxLines = 1)
        }
    }
}

@Composable
private fun FolderRow(folder: ServerFolder, menu: List<MenuAction>, boxed: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(if (boxed) 8.dp else 0.dp)
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 60.dp).clip(shape).background(shelf.pane)
                .then(if (boxed) Modifier.border(1.dp, shelf.line, shape) else Modifier)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(start = if (boxed) Space.l else edgePadding, end = Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Folder, null, tint = shelf.muted, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(Space.l))
            Column(Modifier.weight(1f)) {
                Text(folder.name, color = shelf.fg, fontSize = TextSize.body, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(pluralStringResource(R.plurals.book_count, folder.count, folder.count), color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp)
            }
            if (menu.isNotEmpty()) MoreMenu(stringResource(R.string.more_options, folder.name), menu)
        }
        if (!boxed) HorizontalDivider(color = shelf.line)
    }
}

/** A book of the list, as the web's rows: cover, title, author and how far it was read. */
@Composable
private fun BookRow(
    book: CatalogBook,
    address: String,
    loader: ImageLoader,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    /** Null outside selection mode; otherwise whether this row is picked. */
    selected: Boolean?,
    reading: RemoteReading?,
    downloaded: Boolean,
    onDownload: (() -> Unit)?,
    downloading: Float?,
    menu: List<MenuAction>,
) {
    Column(Modifier.background(if (selected == true) shelf.soft else shelf.pane)) {
        Row(
            Modifier.fillMaxWidth()
                .combinedClickable(
                    role = if (selected != null) Role.Checkbox else Role.Button,
                    onClickLabel = if (selected == null) stringResource(R.string.details) else null, onClick = onClick,
                    onLongClick = onLongClick, onLongClickLabel = stringResource(R.string.select),
                )
                .semantics(mergeDescendants = true) { if (selected != null) this.selected = selected }
                .padding(start = edgePadding, end = Space.xs, top = Space.s, bottom = Space.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Cover(book.thumbUrl(address), book.shownTitle, null, loader, Modifier.size(width = 44.dp, height = 66.dp))
            Spacer(Modifier.width(Space.l))
            Column(Modifier.weight(1f)) {
                Text(book.shownTitle, color = shelf.fg, fontSize = TextSize.body, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                ByLine(book.authors, TextSize.bodySmall)
            }
            Spacer(Modifier.width(Space.s))
            if (downloading != null) Spinner(size = 18.dp)
            else if (downloaded) Icon(Icons.Outlined.DownloadDone, stringResource(R.string.downloaded_mark), tint = shelf.muted, modifier = Modifier.size(18.dp))
            else if (onDownload != null) IconButton(onClick = onDownload) {
                Icon(Icons.Outlined.Download, stringResource(R.string.download_book, book.shownTitle), tint = shelf.fg)
            }
            if (reading != null) {
                Spacer(Modifier.width(Space.s))
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        if (reading.finished) stringResource(R.string.finished_short) else percent(reading.percentage),
                        color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp, maxLines = 1,
                    )
                    Spacer(Modifier.height(2.dp))
                    ReadBar(if (reading.finished) 1f else reading.percentage.toFloat(), Modifier.width(44.dp))
                }
            }
            if (selected != null) PickMark(selected, Modifier.padding(horizontal = 10.dp))
            else MoreMenu(stringResource(R.string.more_options, book.shownTitle), menu)
        }
        HorizontalDivider(color = shelf.line)
    }
}

/** Grey shapes where the books will be, pulsing gently while the server answers. */
@Composable
internal fun LoadingSkeleton(grid: Boolean) {
    val pulse = androidx.compose.animation.core.rememberInfiniteTransition(label = "skeleton")
    val alpha by pulse.animateFloat(
        0.5f, 1f,
        androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween<Float>(800), androidx.compose.animation.core.RepeatMode.Reverse),
        label = "alpha",
    )
    val loading = stringResource(R.string.loading)
    val block = Modifier.graphicsLayer { this.alpha = alpha }.clip(RoundedCornerShape(4.dp)).background(shelf.line)
    val base = Modifier.fillMaxSize().semantics { contentDescription = loading }
    if (grid) LazyVerticalGrid(
        columns = GridCells.Adaptive(gridCellWidth),
        contentPadding = PaddingValues(horizontal = edgePadding, vertical = Space.l),
        horizontalArrangement = Arrangement.spacedBy(if (isWide) Space.l else Space.m),
        verticalArrangement = Arrangement.spacedBy(Space.xl),
        userScrollEnabled = false, modifier = base,
    ) {
        items(18) {
            Column {
                Box(block.fillMaxWidth().aspectRatio(2f / 3f))
                Spacer(Modifier.height(Space.s))
                Box(block.fillMaxWidth(0.9f).height(14.dp))
                Spacer(Modifier.height(Space.xs))
                Box(block.fillMaxWidth(0.6f).height(12.dp))
            }
        }
    } else Column(base) {
        repeat(8) {
            Row(Modifier.fillMaxWidth().padding(horizontal = edgePadding, vertical = Space.s), verticalAlignment = Alignment.CenterVertically) {
                Box(block.size(width = 44.dp, height = 66.dp))
                Spacer(Modifier.width(Space.l))
                Column(Modifier.weight(1f)) {
                    Box(block.fillMaxWidth(0.7f).height(16.dp))
                    Spacer(Modifier.height(Space.s))
                    Box(block.fillMaxWidth(0.4f).height(12.dp))
                }
            }
            HorizontalDivider(color = shelf.line)
        }
    }
}
