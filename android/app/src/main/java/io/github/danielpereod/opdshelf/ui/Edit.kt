package io.github.danielpereod.opdshelf.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.danielpereod.opdshelf.R
import io.github.danielpereod.opdshelf.app
import io.github.danielpereod.opdshelf.data.BookEdit
import io.github.danielpereod.opdshelf.data.BookFields
import io.github.danielpereod.opdshelf.data.CatalogBook
import io.github.danielpereod.opdshelf.data.CoverChange
import io.github.danielpereod.opdshelf.data.FoundBook
import io.github.danielpereod.opdshelf.data.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** The details of a book, to correct them by hand or from its ISBN. The book's file is never changed. */
@Composable
fun EditTab(library: LibraryViewModel, book: CatalogBook, onDirty: (Boolean) -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current
    val api = context.app.api
    val scope = rememberCoroutineScope()
    val loader = rememberImageLoader()
    var saved by remember(book.path) { mutableStateOf<BookEdit?>(null) }
    // What is typed survives turning the screen
    var fields by rememberSaveable(book.path, stateSaver = fieldsSaver) { mutableStateOf<BookFields?>(null) }
    var cover by remember(book.path) { mutableStateOf<CoverChange>(CoverChange.Keep) }
    var isbn by remember(book.path) { mutableStateOf("") }
    var failed by remember(book.path) { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var looking by remember { mutableStateOf(false) }
    var found by remember(book.path) { mutableStateOf<FoundBook?>(null) }
    var notFound by remember(book.path) { mutableStateOf<String?>(null) }
    var useCover by remember { mutableStateOf(true) }
    var restoring by remember { mutableStateOf(false) }

    LaunchedEffect(book.path, attempt) {
        if (saved != null) return@LaunchedEffect
        failed = null
        try {
            val edit = api.bookEdit(book.path)
            saved = edit
            if (fields == null) fields = edit.fields
            isbn = edit.isbn.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed = context.describe(e)
        }
    }
    val now = fields
    val before = saved
    if (now == null || before == null) {
        if (failed != null) EmptyState(
            failed!!, stringResource(R.string.retry), { attempt++ }, title = stringResource(R.string.edit_cannot_load), icon = Icons.Outlined.CloudOff,
        ) else Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) { Spinner() }
        return
    }
    val dirty = now != before.fields || cover != CoverChange.Keep
    LaunchedEffect(dirty) { onDirty(dirty) }

    /** Runs a change of the server; the list and the details then say what it answered. */
    fun change(message: Int, run: suspend () -> BookEdit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                run()
                library.edited()
                library.say(context.getString(message))
                onDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                library.say(context.describe(e))
            } finally {
                busy = false
            }
        }
    }
    fun lookUp() {
        if (isbn.isBlank() || looking) return
        looking = true
        found = null
        notFound = null
        scope.launch {
            try {
                found = api.lookup(isbn.trim())
            } catch (e: CancellationException) {
                throw e
            } catch (e: io.github.danielpereod.opdshelf.data.HttpError) {
                notFound = when (e.code) {
                    400 -> context.getString(R.string.isbn_invalid)
                    404 -> context.getString(R.string.isbn_not_found)
                    else -> context.describe(e)
                }
            } catch (e: Exception) {
                notFound = context.describe(e)
            } finally {
                looking = false
            }
        }
    }
    val pickCover = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            val picture = readCover(context, uri)
            if (picture != null) cover = picture else library.say(context.getString(R.string.cover_unreadable))
        }
    }
    if (restoring) ConfirmDialog(
        title = stringResource(R.string.restore_title), text = stringResource(R.string.restore_text), confirm = stringResource(R.string.restore),
        onConfirm = { restoring = false; change(R.string.details_restored) { api.resetEdit(book.path) } }, onDismiss = { restoring = false },
    )

    Column(Modifier.fillMaxSize().imePadding()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(
                Modifier.widthIn(max = ReadableWidth).fillMaxWidth().padding(horizontal = edgePadding, vertical = Space.l),
                verticalArrangement = Arrangement.spacedBy(Space.l),
            ) {
                Row(verticalAlignment = Alignment.Bottom) {
                    LabeledField(
                        "ISBN", isbn, { isbn = it }, placeholder = "978…", keyboardType = KeyboardType.Ascii, autoCorrect = false,
                        imeAction = androidx.compose.ui.text.input.ImeAction.Search, onImeAction = { lookUp() }, modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(Space.s))
                    if (looking) Column(Modifier.size(56.dp), Arrangement.Center, Alignment.CenterHorizontally) { Spinner() }
                    else SecondaryButton(stringResource(R.string.look_up), { lookUp() }, height = 56.dp, icon = Icons.Outlined.Search)
                }
                Text(notFound ?: stringResource(R.string.isbn_help), color = if (notFound != null) shelf.danger else shelf.muted, fontSize = TextSize.caption, lineHeight = 16.sp)
                found?.let { f ->
                    Card {
                        Row(Modifier.padding(Space.m)) {
                            f.coverUrl?.let {
                                Cover(it, f.title.orEmpty(), f.authors.firstOrNull(), loader, Modifier.size(width = 60.dp, height = 90.dp))
                                Spacer(Modifier.width(Space.m))
                            }
                            Column(Modifier.weight(1f)) {
                                Text(f.source, color = shelf.muted, fontSize = TextSize.caption, lineHeight = 16.sp)
                                Text(f.title.orEmpty(), color = shelf.fg, fontSize = TextSize.body, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp)
                                Text(
                                    listOfNotNull(f.authors.joinToString(", ").ifEmpty { null }, f.publisher, f.date).joinToString(" · "),
                                    color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp, maxLines = 3, overflow = TextOverflow.Ellipsis,
                                )
                                if (f.coverUrl != null) Row(
                                    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(useCover, role = Role.Checkbox) { useCover = it },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(useCover, null, colors = CheckboxDefaults.colors(checkmarkColor = shelf.inverse))
                                    Spacer(Modifier.width(Space.s))
                                    Text(stringResource(R.string.use_this_cover), color = shelf.fg, fontSize = TextSize.bodySmall)
                                }
                                PrimaryButton(stringResource(R.string.fill_form), {
                                    fields = now.filledWith(f)
                                    if (useCover && f.coverUrl != null) cover = CoverChange.Found(f.coverUrl)
                                    found = null
                                })
                            }
                        }
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    val shown: Any? = when (val c = cover) {
                        CoverChange.Keep -> book.coverUrl(context.app.settings.serverUrl)
                        CoverChange.FromFile -> null
                        is CoverChange.Found -> c.url
                        is CoverChange.Upload -> remember(c) { java.nio.ByteBuffer.wrap(c.bytes) }
                    }
                    Cover(shown, now.title, now.authors.substringBefore(';'), loader, Modifier.size(width = 96.dp, height = 144.dp))
                    Spacer(Modifier.width(Space.l))
                    Column {
                        SecondaryButton(
                            stringResource(R.string.upload_image),
                            { pickCover.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }, icon = Icons.Outlined.Image,
                        )
                        if (cover == CoverChange.Keep) TextButton(onClick = { cover = CoverChange.FromFile }) {
                            Text(stringResource(R.string.use_file_cover), color = shelf.fg, fontSize = TextSize.bodySmall)
                        } else {
                            if (cover == CoverChange.FromFile) Text(stringResource(R.string.file_cover_later), color = shelf.muted, fontSize = TextSize.caption, lineHeight = 16.sp, modifier = Modifier.padding(top = Space.s))
                            TextButton(onClick = { cover = CoverChange.Keep }) { Text(stringResource(R.string.keep_cover), color = shelf.fg, fontSize = TextSize.bodySmall) }
                        }
                    }
                }

                LabeledField(stringResource(R.string.field_title), now.title, { fields = now.copy(title = it) })
                LabeledField(stringResource(R.string.field_authors), now.authors, { fields = now.copy(authors = it) }, help = stringResource(R.string.field_authors_help))
                Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    LabeledField(stringResource(R.string.meta_series), now.series, { fields = now.copy(series = it) }, modifier = Modifier.weight(2f))
                    LabeledField(stringResource(R.string.field_number), now.seriesIndex, { fields = now.copy(seriesIndex = it) }, placeholder = "1", keyboardType = KeyboardType.Decimal, modifier = Modifier.weight(1f))
                }
                LabeledField(stringResource(R.string.meta_publisher), now.publisher, { fields = now.copy(publisher = it) })
                Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    LabeledField(
                        stringResource(R.string.field_date), now.date, { fields = now.copy(date = it) }, placeholder = "2024-05-31",
                        isError = !now.validDate, help = if (now.validDate) null else stringResource(R.string.field_date_help), modifier = Modifier.weight(1f),
                    )
                    LabeledField(
                        stringResource(R.string.meta_language), now.language, { fields = now.copy(language = it) }, placeholder = "es", autoCorrect = false,
                        isError = !now.validLanguage, help = if (now.validLanguage) null else stringResource(R.string.field_language_help), modifier = Modifier.weight(1f),
                    )
                }
                LabeledField(stringResource(R.string.field_identifier), now.identifier, { fields = now.copy(identifier = it) }, autoCorrect = false)
                LabeledField(stringResource(R.string.meta_subjects), now.subjects, { fields = now.copy(subjects = it) }, help = stringResource(R.string.field_subjects_help))
                LabeledField(stringResource(R.string.field_description), now.description, { fields = now.copy(description = it) }, minLines = 5)
                Text(stringResource(R.string.edit_note_file), color = shelf.muted, fontSize = TextSize.caption, lineHeight = 16.sp)
                if (before.edited) SecondaryButton(stringResource(R.string.restore), { restoring = true }, icon = Icons.Outlined.Restore)
            }
        }
        HorizontalDivider(color = shelf.line)
        Row(
            Modifier.fillMaxWidth().background(shelf.pane).padding(horizontal = edgePadding, vertical = Space.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(if (dirty) stringResource(R.string.unsaved) else "", color = shelf.muted, fontSize = TextSize.label, modifier = Modifier.weight(1f))
            PrimaryButton(
                stringResource(if (busy) R.string.saving else R.string.save), { change(R.string.details_saved) { api.saveEdit(book.path, now, cover) } },
                enabled = dirty && !busy && now.validDate && now.validLanguage, height = 48.dp,
            )
        }
    }
}

private val fieldsSaver = androidx.compose.runtime.saveable.Saver<BookFields?, String>(
    save = { fields -> fields?.let { json.encodeToString(BookFields.serializer(), it) } },
    restore = { json.decodeFromString(BookFields.serializer(), it) },
)

/** A picture of this device as a cover: JPEG and at most 1600 px tall, whatever it was; null if it cannot be read. */
private suspend fun readCover(context: Context, uri: Uri): CoverChange.Upload? = withContext(Dispatchers.IO) {
    runCatching {
        fun open() = context.contentResolver.openInputStream(uri)!!
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outHeight / (sample * 2) >= 1600) sample *= 2
        val picture = open().use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) } ?: return@runCatching null
        val scale = 1600f / picture.height
        val fitted = if (scale < 1f) Bitmap.createScaledBitmap(picture, (picture.width * scale).toInt().coerceAtLeast(1), 1600, true) else picture
        val out = ByteArrayOutputStream()
        fitted.compress(Bitmap.CompressFormat.JPEG, 88, out)
        CoverChange.Upload(out.toByteArray(), "image/jpeg")
    }.getOrNull()
}
