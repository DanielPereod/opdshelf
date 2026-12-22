package io.github.danielpereod.opdshelf.ui

import android.content.Context
import android.content.Intent
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.DownloadDone
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FormatQuote
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.RemoveDone
import androidx.compose.material.icons.outlined.TabletAndroid
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.danielpereod.opdshelf.R
import io.github.danielpereod.opdshelf.app
import io.github.danielpereod.opdshelf.data.Annotation
import io.github.danielpereod.opdshelf.data.BookMeta
import io.github.danielpereod.opdshelf.data.CatalogBook
import io.github.danielpereod.opdshelf.data.DeviceKind
import io.github.danielpereod.opdshelf.data.LocalBook
import io.github.danielpereod.opdshelf.data.RemoteReading
import io.github.danielpereod.opdshelf.data.Shelf
import io.github.danielpereod.opdshelf.data.annotationsMarkdown
import io.github.danielpereod.opdshelf.data.deviceKind
import io.github.danielpereod.opdshelf.data.publishedYear
import io.github.danielpereod.opdshelf.reader.ReaderActivity
import java.io.File

/**
 * A book's page, on this device or not: what it is, where every device left it and what can be
 * done with it; its highlights; and its details to edit.
 */
@Composable
fun DetailScreen(
    library: LibraryViewModel,
    detail: Detail,
    actions: Actions,
    openBook: (LocalBook) -> Unit,
    openShelf: (Shelf) -> Unit,
    modifier: Modifier,
) {
    val catalog by library.catalog.collectAsState()
    val books by library.books.collectAsState()
    val server by library.server.collectAsState()
    val downloads by library.downloads.collectAsState()
    val book = catalog.find(detail.bookId, detail.document)
    val local = books.firstOrNull { it.id == detail.bookId } ?: detail.document?.let { d -> books.firstOrNull { it.document == d } }
    val document = book?.document ?: local?.document ?: detail.document
    var tab by rememberSaveable(detail.bookId, detail.tab) { mutableStateOf(detail.tab) }
    if (tab == DetailTab.Edit && book == null) tab = DetailTab.Info
    val notes by LocalContext.current.app.store.annotations.collectAsState()
    val noteChanges by library.noteChanges.collectAsState()
    val sync = LocalContext.current.app.sync
    LaunchedEffect(document, noteChanges) { document?.let { sync.refreshAnnotations(it) } }

    // Changes not saved yet are not lost without asking, whichever way the form is left
    var dirty by remember(detail.bookId) { mutableStateOf(false) }
    var leaving by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun leave(go: () -> Unit) { if (dirty) leaving = go else go() }
    androidx.activity.compose.BackHandler(dirty) { leaving = { library.closeDetail() } }
    leaving?.let { go ->
        ConfirmDialog(
            title = stringResource(R.string.discard_title), text = stringResource(R.string.discard_text),
            confirm = stringResource(R.string.discard), dismiss = stringResource(R.string.keep_editing),
            onConfirm = { leaving = null; dirty = false; go() }, onDismiss = { leaving = null },
        )
    }

    Column(modifier.fillMaxSize().background(shelf.bg)) {
        Row(
            Modifier.fillMaxWidth().background(shelf.pane).heightIn(min = 64.dp).padding(horizontal = Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { leave { library.closeDetail() } }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = shelf.fg)
            }
            val count = document?.let { notes[it]?.visible()?.size } ?: 0
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                DetailTabButton(stringResource(R.string.details), tab == DetailTab.Info) { leave { tab = DetailTab.Info } }
                DetailTabButton(stringResource(R.string.tab_highlights), tab == DetailTab.Notes, count) { leave { tab = DetailTab.Notes } }
                if (book != null) DetailTabButton(stringResource(R.string.edit), tab == DetailTab.Edit) { tab = DetailTab.Edit }
            }
            if (book != null && server?.readOnly != true) IconButton(onClick = { actions.delete(listOf(book)) }) {
                Icon(Icons.Outlined.DeleteForever, stringResource(R.string.delete_from_server), tint = shelf.fg)
            }
        }
        HorizontalDivider(color = shelf.line)
        when {
            tab == DetailTab.Edit && book != null -> EditTab(library, book, onDirty = { dirty = it }) { dirty = false; tab = DetailTab.Info }
            tab == DetailTab.Notes -> NotesTab(library, book, local, document, openBook)
            else -> InfoTab(library, book, local, document, downloads[detail.bookId], server?.readOnly == true, actions, openBook, openShelf) { tab = DetailTab.Edit }
        }
    }
}

@Composable
private fun DetailTabButton(text: String, selected: Boolean, count: Int = 0, onClick: () -> Unit) {
    Row(
        Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(6.dp)).background(if (selected) shelf.soft else shelf.pane)
            .selectable(selected, role = Role.Tab, onClick = onClick).padding(horizontal = Space.m),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = if (selected) shelf.fg else shelf.muted, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
        if (count > 0) {
            Spacer(Modifier.width(6.dp))
            Text(
                "$count", color = shelf.fg, fontSize = TextSize.caption, lineHeight = 16.sp, fontFamily = Mono,
                modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(shelf.soft).padding(horizontal = 6.dp, vertical = 1.dp),
            )
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun InfoTab(
    library: LibraryViewModel,
    book: CatalogBook?,
    local: LocalBook?,
    document: String?,
    downloading: Float?,
    readOnly: Boolean,
    actions: Actions,
    openBook: (LocalBook) -> Unit,
    openShelf: (Shelf) -> Unit,
    edit: () -> Unit,
) {
    val context = LocalContext.current
    val loader = rememberImageLoader()
    val progress by library.progress.collectAsState()
    val all by library.reading.collectAsState()
    var expanded by remember { mutableStateOf(false) }
    var cut by remember { mutableStateOf(false) }

    val title = book?.shownTitle ?: local?.title.orEmpty()
    val authors = book?.authors ?: local?.authors.orEmpty()
    val summary = (if (book != null) book.description else local?.summary)?.trim()?.takeIf { it.isNotEmpty() }
    val format = book?.format?.ifEmpty { null } ?: local?.format
    val size = book?.size?.takeIf { it > 0 } ?: local?.sizeBytes
    val address = context.app.settings.serverUrl
    val meta = book?.toEntry(address)?.meta ?: local?.meta ?: BookMeta()
    val cover: Any? = local?.coverFile?.let { File(context.app.store.booksDir, it) } ?: book?.coverUrl(address)
    val reading = book?.let { all[it.path] }
        ?: local?.takeIf { it.finished || it.percentage > 0 }?.let { RemoteReading(it.percentage, it.finished, it.positionAt) }
    val finished = reading?.finished == true

    val titleBlock: @Composable () -> Unit = {
        Text(title, color = shelf.fg, fontSize = TextSize.headline, fontWeight = FontWeight.Bold, lineHeight = 28.sp, modifier = Modifier.semantics { heading() })
        Spacer(Modifier.height(Space.xs))
        if (authors.isEmpty()) ByLine(authors, TextSize.body)
        // Each author leads to their books
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            authors.forEach { name -> TextLink(name, enabled = book != null) { openShelf(Shelf.Author(name)) } }
        }
    }
    val mainAction: @Composable () -> Unit = {
        if (downloading != null) {
            PrimaryButton(stringResource(R.string.downloading, percent(downloading.toDouble())), {}, Modifier.fillMaxWidth(), enabled = false, height = 48.dp)
            Spacer(Modifier.height(Space.s))
            ReadBar(downloading, Modifier.fillMaxWidth())
            Spacer(Modifier.height(Space.s))
            SecondaryButton(stringResource(R.string.cancel_download), { book?.let { library.cancelDownload(it.id) } }, Modifier.fillMaxWidth())
        } else {
            PrimaryButton(
                stringResource(if (reading != null && !finished) R.string.continue_reading else R.string.read),
                { if (local != null) openBook(local) else if (book != null) library.read(book, openBook) }, Modifier.fillMaxWidth(), height = 48.dp,
            )
            Spacer(Modifier.height(Space.s))
            if (local != null) Row(Modifier.heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.DownloadDone, null, tint = shelf.muted, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(Space.xs))
                Text(stringResource(R.string.on_device), color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp)
            } else if (book != null) SecondaryButton(stringResource(R.string.download), { library.download(book) }, Modifier.fillMaxWidth(), icon = Icons.Outlined.Download)
        }
    }
    val readingCard: @Composable () -> Unit = {
        Card {
            Column(Modifier.padding(Space.l)) {
                Text(
                    stringResource(R.string.reading).uppercase(), color = shelf.muted, fontSize = TextSize.caption, fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp, modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(Space.s))
                val current = progress?.current
                if (reading == null) Text(stringResource(R.string.not_started_anywhere), color = shelf.muted, fontSize = TextSize.bodySmall, lineHeight = 20.sp)
                else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (finished) stringResource(R.string.finished_short) else percent(reading.percentage),
                            color = shelf.fg, fontSize = TextSize.title, fontWeight = FontWeight.Bold,
                        )
                        if (reading.at > 0) {
                            Spacer(Modifier.width(Space.m))
                            val device = reading.device.ifEmpty { current?.device.orEmpty() }
                            Text(
                                if (device.isEmpty()) relativeTime(reading.at * 1000) else stringResource(R.string.read_on, device, relativeTime(reading.at * 1000)),
                                color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp,
                            )
                        }
                    }
                    Spacer(Modifier.height(Space.s))
                    ReadBar(if (finished) 1f else reading.percentage.toFloat(), Modifier.fillMaxWidth())
                }
                // Where each device is, the last read first
                progress?.byDevice().orEmpty().forEach { at ->
                    Row(Modifier.fillMaxWidth().padding(top = Space.m).semantics(mergeDescendants = true) {}) {
                        Icon(deviceIcon(at.device), null, tint = shelf.muted, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(Space.m))
                        Column(Modifier.weight(1f)) {
                            Text(at.device.ifEmpty { stringResource(R.string.unknown_device) }, color = shelf.fg, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp)
                            Text(
                                listOfNotNull(relativeTime(at.timestamp * 1000), if (at.manual) stringResource(R.string.set_by_hand) else null).joinToString(" · "),
                                color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp,
                            )
                            at.context?.selected?.takeIf { at.manual && it.isNotBlank() }?.let {
                                Text("«$it»", color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Text(percent(at.percentage), color = shelf.fg, fontSize = TextSize.label, fontFamily = Mono, fontWeight = FontWeight.SemiBold)
                    }
                }
                if (document != null) {
                    HorizontalDivider(color = shelf.line, modifier = Modifier.padding(vertical = Space.m))
                    SecondaryButton(
                        stringResource(if (finished) R.string.mark_unfinished else R.string.mark_finished),
                        { if (book != null) library.setFinished(listOf(book), !finished) else if (local != null) library.setFinished(local, !finished) },
                        height = 40.dp, icon = if (finished) Icons.Outlined.RemoveDone else Icons.Outlined.CheckCircle,
                    )
                }
            }
        }
    }
    val more: @Composable () -> Unit = {
        summary?.let {
            Spacer(Modifier.height(Space.l))
            Text(
                it, color = shelf.muted, fontSize = TextSize.body, lineHeight = 24.sp,
                maxLines = if (expanded) Int.MAX_VALUE else 6, overflow = TextOverflow.Ellipsis,
                onTextLayout = { layout -> if (!expanded) cut = layout.hasVisualOverflow }, modifier = Modifier.animateContentSize(),
            )
            // Only when the summary really is cut: on a tablet six lines often hold all of it
            if (!expanded && cut) TextLink(stringResource(R.string.read_more)) { expanded = true }
        }
        Spacer(Modifier.height(Space.l))
        meta.series?.let { s ->
            MetaRow(stringResource(R.string.meta_series), meta.seriesIndex?.let { stringResource(R.string.meta_series_number, s, it) } ?: s, onClick = if (book != null) ({ openShelf(Shelf.Series(s)) }) else null)
        }
        meta.publisher?.let { MetaRow(stringResource(R.string.meta_publisher), it) }
        // Only a real year: Calibre writes 0101-01-01 when it does not know
        publishedYear(meta.issued)?.let { MetaRow(stringResource(R.string.meta_issued), it) }
        meta.language?.takeIf { it.isNotBlank() }?.let { MetaRow(stringResource(R.string.meta_language), languageName(it)) }
        book?.identifier?.let { MetaRow(stringResource(R.string.meta_identifier), it, mono = true) }
        if (meta.subjects.isNotEmpty()) MetaRow(stringResource(R.string.meta_subjects), meta.subjects.joinToString(", "))
        HorizontalDivider(color = shelf.line, modifier = Modifier.padding(vertical = Space.m))
        book?.let { MetaRow(stringResource(R.string.meta_file), it.path, mono = true) }
        MetaRow(stringResource(R.string.meta_format), listOfNotNull(format, formatSize(size)).joinToString(" · "))
        book?.edited?.let { MetaRow(stringResource(R.string.meta_details), stringResource(if (it) R.string.details_edited else R.string.details_from_file)) }

        if (book != null) {
            HorizontalDivider(color = shelf.line, modifier = Modifier.padding(vertical = Space.m))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                if (!readOnly) {
                    SecondaryButton(stringResource(R.string.move_to_folder), { actions.move(listOf(book)) }, height = 44.dp, icon = Icons.AutoMirrored.Outlined.DriveFileMove)
                    SecondaryButton(stringResource(R.string.rename), { actions.renaming = book }, height = 44.dp, icon = Icons.Outlined.DriveFileRenameOutline)
                }
                SecondaryButton(stringResource(R.string.edit_details), edit, height = 44.dp, icon = Icons.Outlined.Edit)
            }
        }
        if (local != null) {
            HorizontalDivider(color = shelf.line, modifier = Modifier.padding(vertical = Space.l))
            SecondaryButton(stringResource(R.string.remove_from_device), { actions.removing = local }, height = 44.dp, destructive = true, icon = Icons.Outlined.Delete)
            Spacer(Modifier.height(Space.s))
            Text(stringResource(R.string.remove_help), color = shelf.muted, fontSize = TextSize.caption, lineHeight = 16.sp)
        }
        Spacer(Modifier.height(Space.xl))
    }

    val twoPanes = LocalConfiguration.current.screenWidthDp >= 840
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        if (twoPanes) {
            // Large tablets: cover and actions on the left, the book's words on the right
            Row(Modifier.widthIn(max = 1040.dp).fillMaxWidth().padding(Space.xl)) {
                Column(Modifier.width(240.dp)) {
                    Cover(cover, title, authors.firstOrNull(), loader, Modifier.fillMaxWidth().aspectRatio(2f / 3f))
                    Spacer(Modifier.height(Space.l))
                    mainAction()
                }
                Spacer(Modifier.width(Space.xxl))
                Column(Modifier.weight(1f).widthIn(max = ReadableWidth)) {
                    titleBlock()
                    Spacer(Modifier.height(Space.l))
                    readingCard()
                    more()
                }
            }
        } else Column(Modifier.widthIn(max = MaxContentWidth).fillMaxWidth().padding(horizontal = edgePadding, vertical = Space.l)) {
            // With very large fonts the title goes under the cover instead of beside it
            val stacked = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.5f && !isWide
            val shape = Modifier.size(width = if (isWide) 160.dp else 120.dp, height = if (isWide) 240.dp else 180.dp)
            if (stacked) {
                Cover(cover, title, authors.firstOrNull(), loader, shape)
                Spacer(Modifier.height(Space.l))
                titleBlock()
                Spacer(Modifier.height(Space.l))
                mainAction()
            } else Row {
                Cover(cover, title, authors.firstOrNull(), loader, shape)
                Spacer(Modifier.width(if (isWide) Space.xl else Space.l))
                Column(Modifier.weight(1f)) {
                    titleBlock()
                    Spacer(Modifier.height(Space.m))
                    mainAction()
                }
            }
            Spacer(Modifier.height(Space.l))
            readingCard()
            more()
        }
    }
}

/** The highlights and notes of a book, made on any device; opening one opens the book there, downloading it if needed. */
@Composable
private fun NotesTab(library: LibraryViewModel, book: CatalogBook?, local: LocalBook?, document: String?, openBook: (LocalBook) -> Unit) {
    val context = LocalContext.current
    val all by context.app.store.annotations.collectAsState()
    var editing by remember { mutableStateOf<Annotation?>(null) }
    if (document == null) {
        EmptyState(stringResource(R.string.no_book_id), icon = Icons.Outlined.FormatQuote)
        return
    }
    val notes = all[document]?.visible().orEmpty()
    val title = book?.shownTitle ?: local?.title.orEmpty()
    val authors = (book?.authors ?: local?.authors.orEmpty()).joinToString(", ")
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        AnnotationList(
            notes,
            onOpen = { note -> if (local != null) openAt(context, local, note.id) else if (book != null) library.read(book) { openAt(context, it, note.id) } },
            onEdit = { editing = it },
            onDelete = { context.app.sync.annotate(document, it.copy(deleted = true)) },
            onShare = {
                val text = annotationsMarkdown(title, authors, notes, context.getString(R.string.no_chapter), context.getString(R.string.note_on))
                context.startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, title).putExtra(Intent.EXTRA_TEXT, text),
                        context.getString(R.string.share_highlights),
                    )
                )
            },
            modifier = Modifier.widthIn(max = ReadableWidth).fillMaxWidth().padding(horizontal = edgePadding, vertical = Space.l),
        )
    }
    editing?.let { a ->
        AnnotationEditor(
            a, isNew = false,
            onSave = { editing = null; context.app.sync.annotate(document, it) },
            onDelete = { editing = null; context.app.sync.annotate(document, a.copy(deleted = true)) },
            onDismiss = { editing = null },
        )
    }
}

/** Opens the reader at a highlight or note. */
fun openAt(context: Context, book: LocalBook, annotation: String) = context.startActivity(
    Intent(context, ReaderActivity::class.java).putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id).putExtra(ReaderActivity.EXTRA_ANNOTATION, annotation),
)

fun languageName(code: String): String {
    val locale = java.util.Locale.getDefault()
    return java.util.Locale.forLanguageTag(code).getDisplayLanguage(locale).replaceFirstChar { it.titlecase(locale) }.ifEmpty { code }
}

fun deviceIcon(name: String) = when (deviceKind(name)) {
    DeviceKind.Browser -> Icons.Outlined.Language
    DeviceKind.Phone -> Icons.Outlined.PhoneAndroid
    DeviceKind.Tablet -> Icons.Outlined.TabletAndroid
}

/** Text that leads somewhere, underlined. */
@Composable
fun TextLink(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.heightIn(min = 40.dp).then(if (enabled) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text, color = shelf.muted, fontSize = TextSize.body, lineHeight = 22.sp,
            textDecoration = if (enabled) TextDecoration.Underline else null,
        )
    }
}

@Composable
private fun MetaRow(label: String, value: String, mono: Boolean = false, onClick: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.heightIn(min = 44.dp).clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(vertical = 6.dp).semantics(mergeDescendants = true) {},
    ) {
        Text(label, color = shelf.muted, fontSize = TextSize.bodySmall, lineHeight = 20.sp, modifier = Modifier.width(112.dp))
        Spacer(Modifier.width(Space.m))
        Text(
            value, color = shelf.fg, fontSize = if (mono) TextSize.label else TextSize.bodySmall, lineHeight = 20.sp, fontFamily = if (mono) Mono else null,
            textDecoration = if (onClick != null) TextDecoration.Underline else null, modifier = Modifier.weight(1f),
        )
    }
}
