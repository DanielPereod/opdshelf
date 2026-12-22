package io.github.danielpereod.opdshelf.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.danielpereod.opdshelf.R
import io.github.danielpereod.opdshelf.app
import io.github.danielpereod.opdshelf.data.ApiKey
import io.github.danielpereod.opdshelf.data.LocalBook
import io.github.danielpereod.opdshelf.data.NewApiKey
import io.github.danielpereod.opdshelf.data.byPath
import io.github.danielpereod.opdshelf.data.tree
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Repeated books, and what was kept of books that are gone, as the web panel's Maintenance. */
@Composable
fun MaintenanceScreen(library: LibraryViewModel, actions: Actions, openBook: (LocalBook) -> Unit, onBack: () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val api = context.app.api
    val scope = rememberCoroutineScope()
    val catalog by library.catalog.collectAsState()
    val server by library.server.collectAsState()
    val loader = rememberImageLoader()
    var attempt by remember { mutableIntStateOf(0) }
    val state = rememberLoaded(attempt) { api.maintenance() }
    var cleaning by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun change(action: String, vararg fields: Pair<String, String>) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                state.value = api.changeMaintenance(action, *fields)
                if (action == "clean") {
                    library.say(context.getString(R.string.cleaned))
                    library.refresh()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                library.say(context.describe(e))
            } finally {
                busy = false
            }
        }
    }
    cleaning?.let { what ->
        ConfirmDialog(
            title = stringResource(R.string.clean_title), text = stringResource(R.string.clean_text), confirm = stringResource(R.string.clean),
            onConfirm = { cleaning = null; change("clean", "what" to what) }, onDismiss = { cleaning = null },
        )
    }

    PageFrame(stringResource(R.string.maintenance), onBack, modifier, actions = {
        IconButton(onClick = { attempt++ }) { Icon(Icons.Outlined.Refresh, stringResource(R.string.refresh), tint = shelf.fg) }
    }) {
        val data = state.value
        if (data == null) {
            NotLoaded(state.error) { attempt++ }
            return@PageFrame
        }
        SectionTitle(stringResource(R.string.duplicates)) {
            if (data.groups.isNotEmpty()) Text(pluralStringResource(R.plurals.groups, data.groups.size, data.groups.size), color = shelf.muted, fontSize = TextSize.label)
        }
        Note(stringResource(R.string.duplicates_text))
        if (data.dismissedCount > 0) TextButton(onClick = { change("undismiss") }) {
            Text(stringResource(R.string.show_dismissed, data.dismissedCount), color = shelf.fg, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold)
        }
        if (data.groups.isEmpty()) Card { DoneLine(stringResource(R.string.no_duplicates)) }
        Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
            data.groups.forEach { group ->
                Card {
                    Row(Modifier.padding(start = Space.l, end = Space.xs), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(if (group.same) R.string.same_file else R.string.same_title), color = shelf.fg, fontSize = TextSize.bodySmall,
                            fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { change("dismiss", "key" to group.key) }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Icon(Icons.Outlined.Check, null, tint = shelf.fg, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(Space.xs))
                            Text(stringResource(R.string.keep_all), color = shelf.fg, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    group.books.forEach { copy ->
                        HorizontalDivider(color = shelf.line)
                        val book = catalog.byPath(copy.path)
                        Row(
                            Modifier.fillMaxWidth().then(if (book != null) Modifier.clickable(onClickLabel = stringResource(R.string.details)) { library.showDetail(book) } else Modifier)
                                .padding(start = Space.l, end = Space.s, top = Space.m, bottom = Space.xs),
                        ) {
                            Cover(book?.thumbUrl(context.app.settings.serverUrl), copy.title, null, loader, Modifier.size(width = 44.dp, height = 66.dp))
                            Spacer(Modifier.width(Space.m))
                            Column(Modifier.weight(1f)) {
                                Text(copy.title, color = shelf.fg, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp)
                                if (copy.authors.isNotEmpty()) Text(copy.authors, color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp)
                                Text(copy.path, color = shelf.muted, fontSize = TextSize.caption, lineHeight = 18.sp, fontFamily = Mono)
                                val day = runCatching {
                                    java.time.OffsetDateTime.parse(copy.modified).format(java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM))
                                }.getOrNull()
                                Text(listOfNotNull(copy.format, formatSize(copy.bytes), day).joinToString(" · "), color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp)
                                if (book != null) Row(Modifier.align(Alignment.End)) {
                                    TextButton(onClick = { library.read(book, openBook) }, modifier = Modifier.heightIn(min = 48.dp)) {
                                        Text(stringResource(R.string.read), color = shelf.fg, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold)
                                    }
                                    if (server?.readOnly != true) TextButton(onClick = { actions.delete(listOf(book)) { attempt++ } }, modifier = Modifier.heightIn(min = 48.dp)) {
                                        Text(stringResource(R.string.delete), color = shelf.danger, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        SectionTitle(stringResource(R.string.leftovers), Modifier.padding(top = Space.xl))
        Note(stringResource(R.string.leftovers_text))
        if (data.emptyLibrary) Band(stringResource(R.string.leftovers_empty_library), Icons.Outlined.ErrorOutline, Modifier.padding(bottom = Space.m))
        if (data.unreadable > 0) Band(pluralStringResource(R.plurals.leftovers_unreadable, data.unreadable, data.unreadable), Icons.Outlined.ErrorOutline, Modifier.padding(bottom = Space.m))
        Card {
            data.orphans.forEach { orphan ->
                val name = orphanNames[orphan.what] ?: return@forEach
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = Space.l, end = Space.xs), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(name), color = shelf.fg, fontSize = TextSize.bodySmall, modifier = Modifier.weight(1f))
                    Text(orphan.count.toString(), color = shelf.fg, fontSize = TextSize.label, fontFamily = Mono, fontWeight = FontWeight.SemiBold)
                    CleanButton(R.string.clean, orphan.count > 0 && !data.emptyLibrary) { cleaning = orphan.what }
                }
                HorizontalDivider(color = shelf.line)
            }
            Row(Modifier.fillMaxWidth().padding(end = Space.xs), horizontalArrangement = Arrangement.End) {
                CleanButton(R.string.clean_all, data.orphanTotal > 0 && !data.emptyLibrary) { cleaning = "all" }
            }
        }
    }
}

private val orphanNames = mapOf(
    "metadata" to R.string.orphan_metadata, "covers" to R.string.orphan_covers, "progress" to R.string.orphan_progress,
    "highlights" to R.string.orphan_highlights, "bookmarks" to R.string.bookmarks, "marks" to R.string.orphan_marks,
)

@Composable
private fun CleanButton(label: Int, enabled: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(stringResource(label), color = if (enabled) shelf.danger else shelf.muted, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun DoneLine(text: String) {
    Row(Modifier.padding(Space.l), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.CheckCircle, null, tint = shelf.ok, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(Space.m))
        Text(text, color = shelf.fg, fontSize = TextSize.bodySmall)
    }
}

@Composable
private fun Note(text: String) = Text(text, color = shelf.muted, fontSize = TextSize.bodySmall, lineHeight = 20.sp, modifier = Modifier.padding(bottom = Space.m))

/** How other apps connect to this server, and the keys that let them read it without the password. */
@Composable
fun ConnectionsScreen(library: LibraryViewModel, onBack: () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val api = context.app.api
    val settings = context.app.settings
    val scope = rememberCoroutineScope()
    val server by library.server.collectAsState()
    var attempt by remember { mutableIntStateOf(0) }
    val keys = rememberLoaded(attempt) { api.apiKeys() }
    var name by rememberSaveable { mutableStateOf("") }
    // Shown once, and gone with the screen
    var made by remember { mutableStateOf<NewApiKey?>(null) }
    var revoking by remember { mutableStateOf<ApiKey?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun change(run: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                run()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                library.say(context.describe(e))
            } finally {
                busy = false
                attempt++
            }
        }
    }
    revoking?.let { key ->
        ConfirmDialog(
            title = stringResource(R.string.revoke_title, key.name), text = stringResource(R.string.revoke_text), confirm = stringResource(R.string.revoke),
            onConfirm = {
                revoking = null
                change {
                    api.revokeApiKey(key.id)
                    if (made?.key?.id == key.id) made = null
                    library.say(context.getString(R.string.key_revoked))
                }
            },
            onDismiss = { revoking = null },
        )
    }

    PageFrame(stringResource(R.string.connections), onBack, modifier) {
        SectionTitle(stringResource(R.string.opds_title))
        Note(stringResource(R.string.opds_text))
        CopyRow(stringResource(R.string.opds_address), settings.serverUrl + "/")
        if (settings.username.isNotEmpty()) {
            Spacer(Modifier.height(Space.s))
            Text(stringResource(R.string.opds_user, settings.username), color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp)
        }

        // KOReader syncs through the OPDShelf plugin, which the web panel hands out set up for this server
        SectionTitle(stringResource(R.string.koreader_title), Modifier.padding(top = Space.xl))
        Note(stringResource(R.string.koreader_plugin))
        CopyRow(stringResource(R.string.koreader_manual), settings.serverUrl)

        SectionTitle(stringResource(R.string.api_keys), Modifier.padding(top = Space.xl))
        Note(stringResource(R.string.api_keys_text))
        if (server?.auth == false) Note(stringResource(R.string.api_keys_open))
        made?.let { key ->
            Text(stringResource(R.string.api_key_once), color = shelf.fg, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp)
            Spacer(Modifier.height(Space.s))
            CopyRow(key.key.name, key.secret, secret = true)
            Spacer(Modifier.height(Space.s))
            Note(stringResource(R.string.api_key_header))
        }
        Card {
            val list = keys.value
            when {
                list == null && keys.error == null -> Box(Modifier.fillMaxWidth().padding(Space.l), Alignment.Center) { Spinner() }
                list == null -> Text(keys.error.orEmpty(), color = shelf.danger, fontSize = TextSize.bodySmall, lineHeight = 20.sp, modifier = Modifier.padding(Space.l))
                list.isEmpty() -> Text(stringResource(R.string.no_api_keys), color = shelf.muted, fontSize = TextSize.bodySmall, modifier = Modifier.padding(Space.l))
                // Newest first
                else -> list.reversed().forEachIndexed { i, key ->
                    if (i > 0) HorizontalDivider(color = shelf.line)
                    Row(Modifier.fillMaxWidth().padding(start = Space.l, end = Space.xs, top = Space.s, bottom = Space.s), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Key, null, tint = shelf.muted, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(Space.m))
                        Column(Modifier.weight(1f)) {
                            Text(key.name, color = shelf.fg, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp)
                            Text(
                                stringResource(R.string.key_created, relativeTime(key.created * 1000)) + " · " +
                                    (key.lastUsed?.let { stringResource(R.string.key_used, relativeTime(it * 1000)) } ?: stringResource(R.string.key_unused)),
                                color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp,
                            )
                        }
                        TextButton(onClick = { revoking = key }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(stringResource(R.string.revoke), color = shelf.danger, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(Space.l))
        val create = { if (name.isNotBlank()) change { made = api.createApiKey(name.trim()); name = "" } }
        Row(verticalAlignment = Alignment.Bottom) {
            LabeledField(
                stringResource(R.string.key_name), name, { name = it.take(80) }, placeholder = stringResource(R.string.key_name_hint),
                imeAction = androidx.compose.ui.text.input.ImeAction.Done, onImeAction = create, modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(Space.s))
            PrimaryButton(stringResource(R.string.create), create, enabled = name.isNotBlank() && !busy, height = 56.dp)
        }
    }
}

/** A value to use somewhere else, with a button that copies it. */
@Composable
private fun CopyRow(label: String, value: String, secret: Boolean = false) {
    val context = LocalContext.current
    val copied = stringResource(R.string.copied)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(shelf.soft).padding(start = Space.l, end = Space.xs, top = Space.s, bottom = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
            Text(label, color = shelf.muted, fontSize = TextSize.caption, lineHeight = 16.sp)
            Text(value, color = shelf.fg, fontSize = TextSize.bodySmall, lineHeight = 20.sp, fontFamily = Mono)
        }
        IconButton(onClick = {
            val clip = android.content.ClipData.newPlainText(label, value)
            // Android 13+ shows what is copied, unless told it is a secret
            if (secret) clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
            context.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(clip)
            android.widget.Toast.makeText(context, copied, android.widget.Toast.LENGTH_SHORT).show()
        }) { Icon(Icons.Outlined.ContentCopy, stringResource(R.string.copy), tint = shelf.fg) }
    }
}

/** The server itself: its version, where its files are and how it notices new books. */
@Composable
fun ServerScreen(library: LibraryViewModel, onBack: () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val counts by library.counts.collectAsState()
    var attempt by remember { mutableIntStateOf(0) }
    val state = rememberLoaded(attempt) { context.app.api.server() }
    val links = LocalUriHandler.current
    PageFrame(stringResource(R.string.this_server), onBack, modifier) {
        val info = state.value
        if (info == null) {
            NotLoaded(state.error) { attempt++ }
            return@PageFrame
        }
        InfoRow(stringResource(R.string.server), context.app.settings.serverUrl)
        InfoRow(stringResource(R.string.version), info.version)
        InfoRow(
            stringResource(R.string.channel),
            when (info.channel) { "stable" -> stringResource(R.string.channel_stable); "beta" -> stringResource(R.string.channel_beta); else -> info.channel },
        )
        InfoRow(stringResource(R.string.books), (counts.all + counts.articles).toString())
        InfoRow(stringResource(R.string.books_folder), info.booksDir)
        InfoRow(stringResource(R.string.data_folder), info.dataDir)
        InfoRow(stringResource(R.string.files), stringResource(if (info.readOnly) R.string.files_read_only else R.string.files_writable))
        InfoRow(
            stringResource(R.string.watching),
            if (info.watch) pluralStringResource(R.plurals.watching_on, info.scanMinutes, info.scanMinutes) else stringResource(R.string.watching_off),
        )
        Spacer(Modifier.height(Space.l))
        SecondaryButton(stringResource(R.string.documentation), { links.openUri("https://github.com/DanielPereod/opdshelf/tree/main/docs") }, icon = Icons.AutoMirrored.Outlined.OpenInNew)
    }
}
