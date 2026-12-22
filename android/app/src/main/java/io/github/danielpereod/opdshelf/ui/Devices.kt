package io.github.danielpereod.opdshelf.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import io.github.danielpereod.opdshelf.R
import io.github.danielpereod.opdshelf.app
import io.github.danielpereod.opdshelf.data.SyncDevice
import io.github.danielpereod.opdshelf.data.byPath
import io.github.danielpereod.opdshelf.data.inside
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.readium.r2.shared.publication.services.positions

/** A page over the tabs: its title with a way back, and content no wider than is comfortable. */
@Composable
fun PageFrame(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxSize().background(shelf.bg)) {
        Header(title, onBack = onBack, actions = actions)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = MaxContentWidth).fillMaxWidth().padding(horizontal = edgePadding, vertical = Space.l), content = content)
        }
    }
}

/** What a page reads from the server: null while it comes, and why it did not. */
class Loaded<T>(initial: T? = null) {
    var value by mutableStateOf(initial)
    var error by mutableStateOf<String?>(null)
}

/** Reads something from the server again each time one of [keys] changes; what was read stays meanwhile. */
@Composable
fun <T> rememberLoaded(vararg keys: Any?, read: suspend () -> T): Loaded<T> {
    val state = remember { Loaded<T>() }
    val context = LocalContext.current
    LaunchedEffect(*keys) {
        try {
            state.value = read()
            state.error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            state.error = context.describe(e)
        }
    }
    return state
}

/** The spinner, or why nothing came, in the place of a page's content. */
@Composable
fun NotLoaded(error: String?, onRetry: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(420.dp), contentAlignment = Alignment.Center) {
        if (error == null) Spinner()
        else EmptyState(error, stringResource(R.string.retry), onRetry, title = stringResource(R.string.cannot_load_page), icon = Icons.Outlined.CloudOff)
    }
}

/** The devices that read from this server, where each one is, and what was read last. */
@Composable
fun DevicesScreen(library: LibraryViewModel, onBack: () -> Unit, openConnections: () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val api = context.app.api
    val scope = rememberCoroutineScope()
    val live by library.live.collectAsState()
    val activity by library.activity.collectAsState()
    val progress by context.app.sync.library.collectAsState()
    var attempt by remember { mutableIntStateOf(0) }
    val answer = rememberLoaded(activity, live, attempt) { api.devices() }
    var forgetting by remember { mutableStateOf<SyncDevice?>(null) }
    // Who is connected changes without any event, so it is looked at again now and then
    LifecycleStartEffect(Unit) {
        val job = scope.launch { while (true) { delay(20_000); attempt++ } }
        onStopOrDispose { job.cancel() }
    }

    forgetting?.let { device ->
        val name = device.name.ifEmpty { stringResource(R.string.unknown_device) }
        ConfirmDialog(
            title = stringResource(R.string.forget_title, name), text = stringResource(R.string.forget_text), confirm = stringResource(R.string.forget),
            onConfirm = {
                forgetting = null
                scope.launch {
                    try {
                        api.forgetDevice(device.id)
                        library.say(context.getString(R.string.device_forgotten, name))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        library.say(context.describe(e))
                    }
                    attempt++
                }
            },
            onDismiss = { forgetting = null },
        )
    }

    PageFrame(stringResource(R.string.devices), onBack, modifier, actions = {
        LivePill(live)
        IconButton(onClick = { attempt++; library.syncNow() }) { Icon(Icons.Outlined.Refresh, stringResource(R.string.refresh), tint = shelf.fg) }
    }) {
        val data = answer.value
        if (data == null) {
            NotLoaded(answer.error) { attempt++ }
            return@PageFrame
        }
        val now = data.serverTime
        val books = progress?.books.orEmpty().filter { it.current != null }.sortedByDescending { it.current!!.timestamp }
        val reading by library.reading.collectAsState()
        val connected = data.devices.count { it.live }
        val active = data.devices.count { it.active(now) }
        val last = books.firstOrNull()
        StatTiles(listOf(
            Stat(stringResource(R.string.settings_server), stringResource(if (live) R.string.online else R.string.reconnecting), context.app.settings.serverUrl.substringAfter("://"), ok = live),
            Stat(
                stringResource(R.string.devices), data.devices.size.toString(),
                when {
                    connected > 0 -> pluralStringResource(R.plurals.connected_now, connected, connected)
                    active > 0 -> pluralStringResource(R.plurals.active_lately, active, active)
                    else -> stringResource(R.string.none_connected)
                },
            ),
            Stat(
                stringResource(R.string.books_with_progress), books.count { it.path != null }.toString(),
                stringResource(R.string.in_progress, reading.values.count { !it.finished }),
            ),
            Stat(
                stringResource(R.string.last_activity), last?.let { relativeTime(it.current!!.timestamp * 1000) } ?: "—",
                last?.let { listOfNotNull(it.current!!.device.ifEmpty { null }, it.title).joinToString(" · ") } ?: stringResource(R.string.no_activity),
            ),
        ))

        SectionTitle(stringResource(R.string.devices), Modifier.padding(top = Space.xl))
        if (data.devices.isEmpty()) {
            Card { Text(stringResource(R.string.no_devices), color = shelf.muted, fontSize = TextSize.bodySmall, lineHeight = 20.sp, modifier = Modifier.padding(Space.l)) }
        }
        // Two columns where there is room, as the web
        BoxWithConstraints {
            val columns = if (maxWidth >= 680.dp) 2 else 1
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                data.devices.chunked(columns).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                        row.forEach { DeviceCard(it, now, library, Modifier.weight(1f)) { forgetting = it } }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
        Spacer(Modifier.height(Space.m))
        Card { NavRow(Icons.Outlined.Add, stringResource(R.string.connect_another), stringResource(R.string.connections), onClick = openConnections) }

        SectionTitle(stringResource(R.string.recent_activity), Modifier.padding(top = Space.xl))
        Card {
            if (books.isEmpty()) Text(stringResource(R.string.no_activity), color = shelf.muted, fontSize = TextSize.bodySmall, modifier = Modifier.padding(Space.l))
            books.take(12).forEachIndexed { i, book ->
                if (i > 0) HorizontalDivider(color = shelf.line)
                val at = book.current!!
                val path = book.path
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .then(if (path != null) Modifier.clickable(onClickLabel = stringResource(R.string.details)) { library.showDetail(path) } else Modifier)
                        .padding(horizontal = Space.l, vertical = Space.m),
                ) {
                    Icon(deviceIcon(at.device), null, tint = shelf.muted, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(Space.m))
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(if (at.manual) R.string.activity_marked else R.string.activity_read, at.device.ifEmpty { stringResource(R.string.unknown_device) }, book.title ?: stringResource(R.string.unknown_book)),
                            color = shelf.fg, fontSize = TextSize.bodySmall, lineHeight = 20.sp,
                        )
                        Text(stringResource(R.string.activity_to, percent(at.percentage), relativeTime(at.timestamp * 1000)), color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceCard(device: SyncDevice, now: Long, library: LibraryViewModel, modifier: Modifier, onForget: () -> Unit) {
    val catalog by library.catalog.collectAsState()
    val settings = LocalContext.current.app.settings
    val loader = rememberImageLoader()
    Card(modifier) {
        Row(Modifier.padding(start = Space.l, top = Space.m, end = Space.xs), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(shelf.soft), contentAlignment = Alignment.Center) {
                Icon(deviceIcon(device.name), null, tint = shelf.fg, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.width(Space.m))
            Column(Modifier.weight(1f)) {
                Text(device.name.ifEmpty { stringResource(R.string.unknown_device) }, color = shelf.fg, fontSize = TextSize.body, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp)
                val active = device.active(now)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(if (active) shelf.ok else shelf.lineStrong))
                    Spacer(Modifier.width(6.dp))
                    val seen = device.lastSeen
                    Text(
                        listOfNotNull(
                            if (device.id == settings.deviceId) stringResource(R.string.this_device) else null,
                            when {
                                device.live -> stringResource(R.string.connected_status)
                                active -> stringResource(R.string.active_status)
                                seen == null -> stringResource(R.string.never_synced)
                                else -> stringResource(R.string.last_seen, relativeTime(seen * 1000))
                            },
                        ).joinToString(" · "),
                        color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp,
                    )
                }
            }
            IconButton(onClick = onForget) { Icon(Icons.Outlined.Delete, stringResource(R.string.forget_device, device.name), tint = shelf.muted) }
        }
        Text(
            listOfNotNull(
                pluralStringResource(R.plurals.book_count, device.books, device.books),
                pluralStringResource(R.plurals.positions, device.positions, device.positions),
                if (device.connections > 1) stringResource(R.string.connections_count, device.connections) else null,
            ).joinToString(" · "),
            color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp, modifier = Modifier.padding(horizontal = Space.l, vertical = Space.m),
        )
        if (device.recent.isNotEmpty()) HorizontalDivider(color = shelf.line, modifier = Modifier.padding(horizontal = Space.l))
        device.recent.forEach { recent ->
            val book = recent.path?.let { catalog.byPath(it) }
            Row(
                Modifier.fillMaxWidth()
                    .then(if (book != null) Modifier.clickable(onClickLabel = stringResource(R.string.details)) { library.showDetail(book) } else Modifier)
                    .padding(horizontal = Space.l, vertical = Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val title = recent.title ?: stringResource(R.string.unknown_book)
                Cover(book?.thumbUrl(settings.serverUrl), title, null, loader, Modifier.size(width = 32.dp, height = 48.dp))
                Spacer(Modifier.width(Space.m))
                Column(Modifier.weight(1f)) {
                    Text(title, color = shelf.fg, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    ReadBar(recent.percentage.toFloat(), Modifier.fillMaxWidth())
                    Text(
                        listOfNotNull(percent(recent.percentage), relativeTime(recent.timestamp * 1000), if (recent.manual) stringResource(R.string.set_by_hand) else null).joinToString(" · "),
                        color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp,
                    )
                }
            }
        }
        Spacer(Modifier.height(Space.s))
    }
}

/** "Live" while the server tells its changes as they happen. */
@Composable
private fun LivePill(live: Boolean) {
    Row(
        Modifier.clip(RoundedCornerShape(12.dp)).border(1.dp, if (live) shelf.ok else shelf.lineStrong, RoundedCornerShape(12.dp)).padding(horizontal = Space.s, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(if (live) shelf.ok else shelf.lineStrong))
        Spacer(Modifier.width(6.dp))
        Text(stringResource(if (live) R.string.live else R.string.connecting), color = if (live) shelf.ok else shelf.muted, fontSize = TextSize.caption, fontWeight = FontWeight.SemiBold)
    }
}

/** A number worth seeing at a glance. */
data class Stat(val label: String, val value: String, val detail: String, val ok: Boolean = false)

/**
 * As many tiles in a row as fit at the font's size (4, 2 or 1, never 3 and 1), so no label
 * has to break inside a word; the tiles of a row are as tall as each other.
 */
@Composable
fun StatTiles(tiles: List<Stat>) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val minTile = 150.dp * LocalDensity.current.fontScale
        val fit = ((maxWidth + Space.m) / (minTile + Space.m)).toInt()
        val perRow = if (fit >= 4) 4 else if (fit >= 2) 2 else 1
        Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
            tiles.chunked(perRow).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(Space.m), modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    row.forEach { stat ->
                        Card(Modifier.weight(1f).fillMaxHeight()) {
                            Column(Modifier.padding(Space.l).semantics(mergeDescendants = true) {}) {
                                Text(
                                    stat.label.uppercase(), color = shelf.muted, fontSize = TextSize.overline, fontWeight = FontWeight.Bold,
                                    letterSpacing = 0.8.sp, lineHeight = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(Space.xs))
                                Text(stat.value, color = if (stat.ok) shelf.ok else shelf.fg, fontSize = TextSize.title, fontWeight = FontWeight.Bold, lineHeight = 26.sp)
                                Text(stat.detail, color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    repeat(perRow - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** A row that leads to another screen. */
@Composable
fun NavRow(icon: ImageVector, title: String, text: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = Space.l, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = shelf.fg, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(Space.l))
        Column(Modifier.weight(1f)) {
            Text(title, color = shelf.fg, fontSize = TextSize.body, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp)
            if (text != null) Text(text, color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp)
        }
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = shelf.muted)
    }
}
