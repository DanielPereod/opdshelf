package io.github.danielpereod.opdshelf.ui

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.Error
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.DownloadDone
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.ImageLoader
import coil.compose.AsyncImage
import io.github.danielpereod.opdshelf.R
import io.github.danielpereod.opdshelf.app
import io.github.danielpereod.opdshelf.sync.SyncStatus
import java.util.Locale

@Composable
fun rememberImageLoader(): ImageLoader {
    val context = LocalContext.current
    return remember { ImageLoader.Builder(context).okHttpClient(context.app.api.client).crossfade(android.os.Build.FINGERPRINT != "robolectric").build() }
}

/**
 * A cover; without one, the web's: a muted colour picked from the title, with the title and
 * the author on it, or only the initial where they would not fit.
 */
@Composable
fun Cover(model: Any?, title: String, author: String?, loader: ImageLoader, modifier: Modifier) {
    BoxWithConstraints(modifier.clip(RoundedCornerShape(4.dp)).background(placeholderColor(title)), contentAlignment = Alignment.Center) {
        var loaded by remember(model) { mutableStateOf(false) }
        if (!loaded) {
            val width = maxWidth.value
            val under = maxHeight * 0.05f
            // The fold of the binding along the left edge
            Box(Modifier.fillMaxSize().drawBehind {
                drawRect(Color.Black.copy(alpha = 0.22f), size = size.copy(width = size.width * 0.04f))
                drawRect(Color.White.copy(alpha = 0.08f), Offset(size.width * 0.04f, 0f), size.copy(width = size.width * 0.01f))
            })
            Column(Modifier.padding(horizontal = maxWidth * 0.1f).clearAndSetSemantics {}, horizontalAlignment = Alignment.CenterHorizontally) {
                val serif = androidx.compose.ui.text.font.FontFamily.Serif
                if (width < 72) {
                    Text(title.trim().take(1).uppercase().ifEmpty { "?" }, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, fontFamily = serif)
                } else {
                    // Sized by the cover, as on the web, whatever the system's font size: the caption has the title too
                    val density = androidx.compose.ui.platform.LocalDensity.current
                    val size = with(density) { (width * 0.13f).coerceIn(11f, 20f).dp.toSp() }
                    val small = with(density) { (width * 0.08f).coerceIn(9f, 13f).dp.toSp() }
                    Text(
                        title, color = Color.White, fontSize = size, lineHeight = size * 1.15f, fontWeight = FontWeight.SemiBold, fontFamily = serif,
                        textAlign = TextAlign.Center, maxLines = 5, overflow = TextOverflow.Ellipsis,
                    )
                    if (!author.isNullOrBlank()) {
                        Text(
                            author, color = Color.White.copy(alpha = 0.8f), fontSize = small, lineHeight = small * 1.3f, textAlign = TextAlign.Center,
                            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = under),
                        )
                    }
                }
            }
        }
        if (model != null) {
            AsyncImage(
                model = model, imageLoader = loader, contentDescription = null,
                contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
                onSuccess = { loaded = true },
            )
        }
    }
}

/** The hue of a book without a cover, from its title: the one the web panel gives it. */
fun placeholderHue(title: String): Int {
    var hash = 0u
    title.codePoints().forEach { hash = hash * 31u + it.toUInt() }
    return (hash % 360u).toInt()
}

private fun placeholderColor(title: String) = Color.hsl(placeholderHue(title).toFloat(), 0.16f, 0.34f)

/** Whether every one of [visible] is picked. */
fun allPicked(picked: List<String>, visible: List<String>): Boolean =
    visible.isNotEmpty() && visible.all { it in picked }

/** Select all of [visible], or deselect them all when they are all picked already; picks not shown stay. */
fun toggleAll(picked: List<String>, visible: List<String>): List<String> =
    if (allPicked(picked, visible)) picked - visible.toSet() else (picked + visible).distinct()

fun formatSize(bytes: Long?): String? {
    if (bytes == null || bytes <= 0) return null
    val units = listOf("B", "KB", "MB", "GB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return if (unit == 0) "$bytes B" else String.format(Locale.getDefault(), "%.1f %s", value, units[unit])
}

/** How long ago a time was, in the unit it is said in. */
sealed interface Age {
    data object JustNow : Age
    data class Minutes(val n: Int) : Age
    data class Hours(val n: Int) : Age
    data class Days(val n: Int) : Age
    /** A week or more: said as a date. */
    data object Older : Age
}

/** [millis] against [now]: under a minute (or in the future, from a clock ahead) is just now. */
fun ageOf(millis: Long, now: Long): Age {
    val seconds = (now - millis) / 1000
    return when {
        seconds < 60 -> Age.JustNow
        seconds < 3600 -> Age.Minutes((seconds / 60).toInt())
        seconds < 86400 -> Age.Hours((seconds / 3600).toInt())
        seconds < 7 * 86400 -> Age.Days((seconds / 86400).toInt())
        else -> Age.Older
    }
}

/**
 * "just now", "5 minutes ago", "3 days ago", or a date, in the device's
 * language and in lower case, as it goes in the middle of a sentence
 * ("Changes synced 4 minutes ago"); never "0 minutes ago".
 */
@Composable
fun relativeTime(millis: Long): String = when (val age = ageOf(millis, System.currentTimeMillis())) {
    Age.JustNow -> stringResource(R.string.time_just_now)
    is Age.Minutes -> pluralStringResource(R.plurals.time_minutes_ago, age.n, age.n)
    is Age.Hours -> pluralStringResource(R.plurals.time_hours_ago, age.n, age.n)
    is Age.Days -> pluralStringResource(R.plurals.time_days_ago, age.n, age.n)
    Age.Older -> DateUtils.formatDateTime(
        androidx.compose.ui.platform.LocalContext.current, millis,
        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH,
    )
}

/** "42 %" or "42%", as the device's language writes percentages. */
fun percent(fraction: Double): String =
    java.text.NumberFormat.getPercentInstance(Locale.getDefault()).format(fraction.coerceIn(0.0, 1.0))

/** What a tile's bar shows: how far it downloaded, else read (full when finished); null for no bar. */
fun tileBar(downloading: Float?, finished: Boolean, progress: Double?): Float? = when {
    downloading != null -> downloading
    finished -> 1f
    progress != null -> progress.toFloat()
    else -> null
}

/** A book of a grid: its cover, with how far it was read on it, title and author. */
@Composable
fun BookTile(
    title: String,
    authors: List<String>,
    cover: Any?,
    loader: ImageLoader,
    onClick: () -> Unit,
    progress: Double? = null,
    downloaded: Boolean = false,
    onDownload: (() -> Unit)? = null,
    downloading: Float? = null,
    onLongClick: (() -> Unit)? = null,
    menu: List<MenuAction> = emptyList(),
    finished: Boolean = false,
    /** Null outside selection mode; otherwise whether this tile is picked. */
    selected: Boolean? = null,
    longClickLabel: String? = null,
) {
    Column(
        Modifier.clip(RoundedCornerShape(6.dp))
            .combinedClickable(
                role = if (selected != null) Role.Checkbox else Role.Button, onClick = onClick, onLongClick = onLongClick,
                onLongClickLabel = onLongClick?.let { longClickLabel ?: stringResource(R.string.details) },
            )
            .semantics(mergeDescendants = true) { if (selected != null) this.selected = selected },
    ) {
        Box {
            val scale by androidx.compose.animation.core.animateFloatAsState(if (selected == true) 0.92f else 1f, label = "pick")
            Cover(
                cover, title, authors.firstOrNull(), loader,
                Modifier.fillMaxWidth().aspectRatio(2f / 3f).graphicsLayer { scaleX = scale; scaleY = scale }
                    .then(if (selected == true) Modifier.border(3.dp, shelf.fg, RoundedCornerShape(6.dp)) else Modifier),
            )
            if (selected != null) PickMark(selected, Modifier.align(Alignment.TopStart).padding(CoverBadgeInset))
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(CoverBadgeInset), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (downloaded || downloading != null) {
                        val description = stringResource(R.string.downloaded_mark)
                        Box(
                            Modifier.size(20.dp).clip(CircleShape).background(OnCover).semantics { contentDescription = description },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (downloading != null) androidx.compose.material3.CircularProgressIndicator(Modifier.size(12.dp), color = Color.White, strokeWidth = 1.5.dp)
                            else Icon(Icons.Outlined.DownloadDone, null, tint = Color.White, modifier = Modifier.size(12.dp))
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    val said = if (finished) stringResource(R.string.finished_short) else progress?.takeIf { it > 0 }?.let { percent(it) }
                    if (said != null) {
                        Text(
                            said, color = Color.White, fontSize = TextSize.overline, lineHeight = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                            modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(OnCover).padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                tileBar(downloading, finished, progress?.takeIf { it > 0 })?.let { bar ->
                    Box(Modifier.fillMaxWidth().height(ReadBarHeight).clip(RoundedCornerShape(2.dp)).background(Color(0x99000000))) {
                        Box(Modifier.fillMaxHeight().fillMaxWidth(bar.coerceIn(0f, 1f)).clip(RoundedCornerShape(2.dp)).background(Color.White))
                    }
                }
            }
            if (onDownload != null) {
                Box(Modifier.align(Alignment.TopStart).size(48.dp).clickable(role = Role.Button, onClick = onDownload)) {
                    Icon(
                        Icons.Outlined.Download, stringResource(R.string.download_book, title), tint = Color.White,
                        modifier = Modifier.padding(4.dp).size(CoverBadgeSize).clip(RoundedCornerShape(6.dp)).background(OnCover).padding(4.dp),
                    )
                }
            }
            if (menu.isNotEmpty() && selected == null) {
                MoreMenu(stringResource(R.string.more_options, title), menu, Modifier.align(Alignment.TopEnd), onImage = true)
            }
        }
        Spacer(Modifier.height(Space.s))
        Text(title, color = shelf.fg, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 20.sp)
        ByLine(authors, TextSize.label)
    }
}

/** Who wrote a book, or that nobody says so, as the web panel points out. */
@Composable
fun ByLine(authors: List<String>, size: androidx.compose.ui.unit.TextUnit) {
    if (authors.isNotEmpty()) {
        Text(authors.joinToString(", "), color = shelf.muted, fontSize = size, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    } else Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.Error, null, tint = shelf.fg, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(Space.xs))
        Text(stringResource(R.string.no_author), color = shelf.fg, fontSize = size, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** Whether a book is picked, while selecting. */
@Composable
fun PickMark(selected: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier.size(28.dp).clip(CircleShape).background(if (selected) shelf.fg else shelf.bg.copy(alpha = 0.85f)).border(2.dp, shelf.fg, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) Icon(Icons.Outlined.Check, null, tint = shelf.inverse, modifier = Modifier.size(18.dp))
    }
}

/** Content that is read again when pulled down. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun Refreshable(refreshing: Boolean, onRefresh: () -> Unit, content: @Composable () -> Unit) {
    // Only a pull shows the wheel: reading again on its own is silent
    var pulled by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(refreshing) { if (!refreshing) pulled = false }
    val pull = androidx.compose.material3.pulltorefresh.rememberPullToRefreshState()
    androidx.compose.material3.pulltorefresh.PullToRefreshBox(
        isRefreshing = refreshing && pulled, onRefresh = { pulled = true; onRefresh() }, state = pull, modifier = Modifier.fillMaxSize(),
        indicator = {
            androidx.compose.material3.pulltorefresh.PullToRefreshDefaults.Indicator(
                state = pull, isRefreshing = refreshing && pulled, modifier = Modifier.align(Alignment.TopCenter),
                containerColor = shelf.pane, color = shelf.fg,
            )
        },
    ) { content() }
}

/** One line saying whether reading positions reached the server, with a retry. */
@Composable
fun SyncLine(status: SyncStatus, onSync: () -> Unit, modifier: Modifier = Modifier) {
    val (icon, text) = when {
        status.syncing -> Icons.Outlined.CloudUpload to stringResource(R.string.sync_sending)
        status.pending > 0 && status.failing ->
            Icons.Outlined.CloudOff to pluralStringResource(R.plurals.sync_pending_offline, status.pending, status.pending)
        status.pending > 0 -> Icons.Outlined.CloudUpload to pluralStringResource(R.plurals.sync_pending, status.pending, status.pending)
        status.lastSync > 0 -> Icons.Outlined.CloudDone to stringResource(R.string.sync_done, relativeTime(status.lastSync))
        else -> Icons.Outlined.CloudDone to stringResource(R.string.sync_ready)
    }
    Row(
        modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(8.dp)).background(shelf.soft)
            .padding(start = Space.l, end = Space.xs, top = Space.xs, bottom = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Icon(icon, null, tint = shelf.fg, modifier = Modifier.size(20.dp))
        Text(text, color = shelf.fg, fontSize = TextSize.label, lineHeight = 18.sp, modifier = Modifier.weight(1f))
        SyncButton(status, onSync)
    }
}

/** Sync now, as an icon: a spinner while sending. Fits the header and grows with no text. */
@Composable
fun SyncButton(status: SyncStatus, onSync: () -> Unit) {
    if (status.syncing) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { Spinner(size = 20.dp) }
    } else {
        androidx.compose.material3.IconButton(onClick = onSync) {
            Icon(
                if (status.pending > 0 && status.failing) Icons.Outlined.CloudOff else Icons.Outlined.Sync,
                stringResource(R.string.sync_now), tint = shelf.fg,
            )
        }
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {}) {
    Row(modifier.fillMaxWidth().padding(top = Space.s, bottom = Space.m), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text, color = shelf.fg, fontSize = TextSize.body, fontWeight = FontWeight.Bold, lineHeight = 20.sp,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        trailing()
    }
}

@Composable
fun Gap(size: Int) = Spacer(Modifier.width(size.dp).height(size.dp))
