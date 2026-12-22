package io.github.danielpereod.opdshelf.ui

import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.indication
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.CloudOff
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.danielpereod.opdshelf.R
import io.github.danielpereod.opdshelf.app
import io.github.danielpereod.opdshelf.data.LocalBook
import io.github.danielpereod.opdshelf.data.ReadingStats
import io.github.danielpereod.opdshelf.data.StatsChart
import io.github.danielpereod.opdshelf.data.StatsPart
import io.github.danielpereod.opdshelf.data.StatsPeriod
import io.github.danielpereod.opdshelf.data.StatsRange
import io.github.danielpereod.opdshelf.data.byPath
import io.github.danielpereod.opdshelf.data.readingTime
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** "40 min", "2 h 10 min", "13 h": how long was read, as the web panel writes it. */
@Composable
fun durationText(seconds: Long): String {
    val time = readingTime(seconds)
    return when {
        time.hours == 0L -> stringResource(R.string.duration_minutes, time.minutes)
        time.minutes == 0L -> stringResource(R.string.duration_hours, time.hours)
        else -> stringResource(R.string.duration_hours_minutes, time.hours, time.minutes)
    }
}

@Composable
private fun locale(): Locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()

/**
 * The line on My books that leads to the statistics: "Today 40 min · Streak of 12 days",
 * or "No reading yet today" on a server with no reading yet, so the statistics
 * are always one tap away. Nothing until the server answered once.
 */
@Composable
fun StatsStrip(state: StatsState, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val stats = state.stats ?: return
    // Offline with yesterday's numbers, "today" would be wrong: the strip only says when they are from
    val fresh = remember(state.fetchedAt) {
        java.time.Instant.ofEpochMilli(state.fetchedAt).atZone(java.time.ZoneId.systemDefault()).toLocalDate() == LocalDate.now()
    }
    val text = if (fresh && stats.today.seconds <= 0 && stats.streak.current <= 0) {
        stringResource(R.string.stats_no_reading_today)
    } else if (fresh) listOfNotNull(
        stringResource(R.string.stats_today_short, durationText(stats.today.seconds)),
        stats.streak.current.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.stats_streak_short, it, it) },
    ).joinToString(" · ") else stringResource(R.string.reading_stats)
    val detail = if (fresh) stringResource(R.string.reading_stats) else stringResource(R.string.stats_updated, relativeTime(state.fetchedAt))
    Row(
        modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(8.dp)).background(shelf.pane)
            .border(1.dp, shelf.line, RoundedCornerShape(8.dp))
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.reading_stats), onClick = onOpen)
            .padding(start = Space.l, end = Space.s, top = Space.s, bottom = Space.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Icon(Icons.Outlined.BarChart, null, tint = shelf.fg, modifier = Modifier.size(20.dp))
        Column(Modifier.weight(1f)) {
            Text(text, color = shelf.fg, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp)
            Text(detail, color = shelf.muted, fontSize = TextSize.caption, lineHeight = 16.sp)
        }
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = shelf.muted)
    }
}

/** Reading statistics from every device, as the web panel's Statistics page shows them. */
@Composable
fun StatsScreen(library: LibraryViewModel, onBack: () -> Unit, openBook: (LocalBook) -> Unit, modifier: Modifier) {
    val state by library.stats.collectAsState()
    val books by library.books.collectAsState()
    // Read again as reading arrives from any device
    val activity by library.activity.collectAsState()
    LaunchedEffect(activity) { library.loadStats() }
    val stats = state.stats

    Column(modifier.fillMaxSize().background(shelf.bg)) {
        Header(
            stringResource(R.string.statistics), onBack = onBack,
            actions = {
                if (state.loading && stats != null) {
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { Spinner(size = 20.dp) }
                } else if (stats != null) {
                    IconButton(onClick = { library.loadStats() }) {
                        Icon(Icons.Outlined.Refresh, stringResource(R.string.refresh), tint = shelf.fg)
                    }
                }
            },
        )
        when {
            stats == null && state.error != null -> EmptyState(
                icon = Icons.Outlined.CloudOff,
                title = stringResource(R.string.stats_cannot_load),
                text = state.error.orEmpty(),
                action = stringResource(R.string.retry),
                onAction = { library.loadStats() },
            )
            stats == null -> StatsSkeleton()
            stats.isEmpty -> EmptyState(
                icon = Icons.Outlined.BarChart,
                title = stringResource(R.string.stats_empty_title),
                text = stringResource(R.string.stats_empty_text),
            )
            else -> StatsContent(stats, state, library, books, openBook)
        }
    }
}

private val rangeNames = mapOf(
    StatsRange.Week to R.string.range_week, StatsRange.Month to R.string.range_month, StatsRange.Year to R.string.range_year, StatsRange.All to R.string.range_all,
)
private val periodNames = mapOf(
    StatsRange.Week to R.string.stats_last_7, StatsRange.Month to R.string.stats_last_30, StatsRange.Year to R.string.stats_last_12, StatsRange.All to R.string.stats_all_time,
)
private val finishedNames = mapOf(
    StatsRange.Week to R.string.stats_in_7, StatsRange.Month to R.string.stats_in_30, StatsRange.Year to R.string.stats_in_12, StatsRange.All to R.string.stats_in_all,
)
private val topNames = mapOf(
    StatsRange.Week to R.string.stats_top_7, StatsRange.Month to R.string.stats_top_books, StatsRange.Year to R.string.stats_top_12, StatsRange.All to R.string.stats_top_all,
)

@Composable
private fun StatsContent(stats: ReadingStats, state: StatsState, library: LibraryViewModel, books: List<LocalBook>, openBook: (LocalBook) -> Unit) {
    val locale = locale()
    val settings = LocalContext.current.app.settings
    // Servers older than ranges only know the last 30 days
    val range = if (stats.chart == null) StatsRange.Month else state.range
    var chosen by remember { mutableStateOf(settings.statsRange) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = MaxContentWidth).fillMaxWidth().padding(horizontal = edgePadding, vertical = Space.l)) {
            // Shown offline from the last time, and says from when
            if (state.error != null) {
                Band(stringResource(R.string.stats_offline, relativeTime(state.fetchedAt)), Icons.Outlined.CloudOff, action = stringResource(R.string.retry), onAction = { library.loadStats() })
                Spacer(Modifier.height(Space.l))
            }
            if (stats.chart != null) {
                Segmented(StatsRange.entries.map { stringResource(rangeNames.getValue(it)) }, chosen.ordinal, Modifier.horizontalScroll(rememberScrollState())) {
                    chosen = StatsRange.entries[it]
                    library.setStatsRange(chosen)
                }
                Spacer(Modifier.height(Space.l))
            }

            val period = stats.period ?: StatsPeriod(
                seconds = stats.last30Seconds, readingDays = stats.readingDaysIn30, finished = stats.finishedIn(LocalDate.now().year.toString()),
            )
            StatTiles(listOf(
                Stat(stringResource(R.string.stats_today), durationText(stats.today.seconds), pluralStringResource(R.plurals.stats_sessions, stats.today.sessions, stats.today.sessions)),
                Stat(
                    stringResource(R.string.stats_streak), pluralStringResource(R.plurals.stats_days, stats.streak.current, stats.streak.current),
                    stringResource(R.string.stats_longest, pluralStringResource(R.plurals.stats_days, stats.streak.longest, stats.streak.longest)),
                ),
                Stat(
                    stringResource(periodNames.getValue(range)), durationText(period.seconds),
                    pluralStringResource(R.plurals.stats_average, period.readingDays, durationText(if (period.readingDays > 0) period.seconds / period.readingDays else 0), period.readingDays),
                ),
                Stat(
                    stringResource(R.string.stats_finished), period.finished.toString(),
                    if (stats.period == null) stringResource(R.string.stats_in_year, LocalDate.now().year.toString()) else stringResource(finishedNames.getValue(range)),
                ),
            ))

            val chart = stats.chart ?: StatsChart("day", stats.days.map { StatsPart(it.date, it.seconds) })
            SectionTitle(
                stringResource(when (chart.unit) { "month" -> R.string.stats_time_month; "year" -> R.string.stats_time_year; else -> R.string.stats_per_day }),
                Modifier.padding(top = Space.xl),
            )
            val dayFull = remember(locale) { DateTimeFormatter.ofPattern("EEEE d MMMM", locale) }
            val monthFull = remember(locale) { DateTimeFormatter.ofPattern("LLLL yyyy", locale) }
            val monthLetter = remember(locale) { DateTimeFormatter.ofPattern("LLLLL", locale) }
            val weekday = remember(locale) { DateTimeFormatter.ofPattern("EEE", locale) }
            fun name(key: String) = runCatching {
                when (chart.unit) { "day" -> LocalDate.parse(key).format(dayFull); "month" -> YearMonth.parse(key).format(monthFull); else -> key }
            }.getOrDefault(key)
            val last = chart.parts.lastIndex
            fun tick(i: Int, key: String) = runCatching {
                when {
                    chart.unit == "year" -> key
                    chart.unit == "month" -> if (last < 24 || key.endsWith("-01")) (if (last < 24) YearMonth.parse(key).format(monthLetter) else key.take(4)) else ""
                    last < 7 -> LocalDate.parse(key).format(weekday)
                    // Every few days on a month, ending today
                    (last - i) % 5 == 0 -> LocalDate.parse(key).dayOfMonth.toString()
                    else -> ""
                }
            }.getOrDefault("")
            BarChart(
                bars = chart.parts.mapIndexed { i, part ->
                    Bar(part.seconds, tick(i, part.key), name(part.key), if (part.seconds > 0) durationText(part.seconds) else stringResource(R.string.nothing_read))
                },
                scale = { durationText(it) },
            )

            SectionTitle(stringResource(topNames.getValue(range)), Modifier.padding(top = Space.xl))
            Card {
                if (stats.topBooks.isEmpty()) Text(stringResource(R.string.nothing_read_range), color = shelf.muted, fontSize = TextSize.bodySmall, modifier = Modifier.padding(Space.l))
                val most = stats.topBooks.maxOfOrNull { it.seconds }?.coerceAtLeast(1) ?: 1
                val catalog by library.catalog.collectAsState()
                val loader = rememberImageLoader()
                stats.topBooks.forEachIndexed { i, top ->
                    if (i > 0) HorizontalDivider(color = shelf.line)
                    val book = top.path?.let { catalog.byPath(it) }
                    val local = books.firstOrNull { it.document == top.document }
                    val title = top.title ?: local?.title ?: stringResource(R.string.unknown_book)
                    Row(
                        Modifier.fillMaxWidth()
                            .then(
                                if (book == null && local == null) Modifier
                                else Modifier.clickable(onClickLabel = stringResource(R.string.details)) { if (book != null) library.showDetail(book) else library.showDetail(local!!) },
                            )
                            .padding(start = Space.l, end = Space.xs, top = Space.s, bottom = Space.s),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Cover(book?.thumbUrl(settings.serverUrl), title, null, loader, Modifier.size(width = 40.dp, height = 60.dp))
                        Spacer(Modifier.width(Space.m))
                        Column(Modifier.weight(1f)) {
                            Text(title, color = shelf.fg, fontSize = TextSize.bodySmall, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            top.authors?.let { Text(it, color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            Spacer(Modifier.height(Space.xs))
                            ReadBar(top.seconds.toFloat() / most, Modifier.fillMaxWidth())
                        }
                        Spacer(Modifier.width(Space.m))
                        Text(durationText(top.seconds), color = shelf.muted, fontSize = TextSize.label, lineHeight = 18.sp)
                        if (book != null || local != null) IconButton(onClick = { if (local != null) openBook(local) else library.read(book!!, openBook) }) {
                            Icon(Icons.AutoMirrored.Outlined.MenuBook, stringResource(R.string.read_title, title), tint = shelf.fg, modifier = Modifier.size(20.dp))
                        } else Spacer(Modifier.width(Space.m))
                    }
                }
            }

            SectionTitle(stringResource(R.string.stats_per_month), Modifier.padding(top = Space.xl))
            val unknown = stringResource(R.string.unknown_book)
            BarChart(
                bars = stats.finished.map { m ->
                    val month = runCatching { YearMonth.parse(m.month) }.getOrNull()
                    val titles = m.books.joinToString(", ") { it.title ?: unknown }
                    Bar(
                        m.count.toLong(), month?.format(monthLetter).orEmpty(), month?.format(monthFull) ?: m.month,
                        pluralStringResource(R.plurals.book_count, m.count, m.count) + if (titles.isEmpty()) "" else ": $titles",
                    )
                },
                scale = { it.toString() },
                // A flat line with "0 books" says nothing: a sentence instead
                empty = stringResource(R.string.stats_finished_empty),
            )

            Spacer(Modifier.height(Space.xl))
            Text(
                stringResource(R.string.stats_explained), color = shelf.muted, fontSize = TextSize.caption, lineHeight = 16.sp,
            )
            if (state.error == null && state.fetchedAt > 0) {
                Spacer(Modifier.height(Space.s))
                Text(
                    stringResource(R.string.stats_updated, relativeTime(state.fetchedAt)),
                    color = shelf.muted, fontSize = TextSize.caption, lineHeight = 16.sp,
                )
            }
            Spacer(Modifier.height(Space.xl))
        }
    }
}

/** A bar of a chart: its value, a short [tick] under it (or none), and what it says when picked. */
private data class Bar(val value: Long, val tick: String, val name: String, val said: String)

/**
 * Bars over time, drawn with plain boxes. The one picked with a tap says its date and value
 * over the chart; at first, the last one with something. Each bar reads out its own.
 */
@Composable
private fun BarChart(bars: List<Bar>, scale: @Composable (Long) -> String, empty: String? = null) {
    if (bars.isEmpty() || (empty != null && bars.all { it.value <= 0 })) {
        Card { Text(empty.orEmpty(), color = shelf.muted, fontSize = TextSize.bodySmall, lineHeight = 20.sp, modifier = Modifier.padding(Space.l)) }
        return
    }
    var picked by remember(bars.map { it.name }) { mutableIntStateOf(bars.indexOfLast { it.value > 0 }.takeIf { it >= 0 } ?: bars.lastIndex) }
    val max = bars.maxOf { it.value }.coerceAtLeast(1)
    val bar = bars[picked.coerceIn(bars.indices)]
    Card {
        Column(Modifier.padding(Space.l)) {
            Text(
                androidx.compose.ui.text.buildAnnotatedString {
                    append(bar.name + " · ")
                    pushStyle(androidx.compose.ui.text.SpanStyle(color = shelf.fg, fontWeight = FontWeight.Bold))
                    append(bar.said)
                },
                color = shelf.muted, fontSize = TextSize.bodySmall, lineHeight = 20.sp, modifier = Modifier.clearAndSetSemantics {},
            )
            Spacer(Modifier.height(Space.l))
            // Each bar says its own value, so the scale is for the eyes only
            Text(scale(max), color = shelf.muted, fontSize = TextSize.caption, lineHeight = 16.sp, modifier = Modifier.clearAndSetSemantics {})
            HorizontalDivider(color = shelf.line, modifier = Modifier.padding(top = Space.xs))
            Row(Modifier.fillMaxWidth().height(140.dp).selectableGroup(), verticalAlignment = Alignment.Bottom) {
                bars.forEachIndexed { i, one ->
                    val description = stringResource(R.string.stats_bar, one.name, one.said)
                    BoxWithConstraints(
                        Modifier.weight(1f).fillMaxHeight().selectable(i == picked, interactionSource = null, indication = null, role = Role.RadioButton) { picked = i }
                            .semantics { contentDescription = description },
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        val height = if (one.value > 0) maxOf(maxHeight * (one.value.toFloat() / max), 3.dp) else 2.dp
                        Box(
                            Modifier.padding(horizontal = 1.dp).widthIn(max = 28.dp).fillMaxWidth().height(height)
                                .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                                .background(if (one.value <= 0) shelf.lineStrong.copy(alpha = 0.4f) else if (i == picked) shelf.fg else shelf.muted),
                        )
                    }
                }
            }
            HorizontalDivider(thickness = 1.dp, color = shelf.lineStrong)
            Row(Modifier.fillMaxWidth().padding(top = Space.xs)) {
                bars.forEachIndexed { i, one ->
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        // Wider than its bar when it has to be: its neighbours have none
                        Text(
                            one.tick, color = if (i == picked) shelf.fg else shelf.muted, fontSize = TextSize.overline, lineHeight = 14.sp, maxLines = 1, softWrap = false,
                            fontWeight = if (i == picked) FontWeight.Bold else null, modifier = Modifier.wrapContentWidth(unbounded = true).clearAndSetSemantics {},
                        )
                    }
                }
            }
        }
    }
}

/** Grey shapes where the numbers will be, while the server answers for the first time. */
@Composable
private fun StatsSkeleton() {
    val pulse = androidx.compose.animation.core.rememberInfiniteTransition(label = "skeleton")
    val alpha by pulse.animateFloat(
        0.5f, 1f,
        androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween<Float>(800), androidx.compose.animation.core.RepeatMode.Reverse),
        label = "alpha",
    )
    val loading = stringResource(R.string.loading)
    val block = Modifier.graphicsLayer { this.alpha = alpha }.clip(RoundedCornerShape(8.dp)).background(shelf.line)
    Column(
        Modifier.fillMaxSize().padding(horizontal = edgePadding, vertical = Space.l).semantics { contentDescription = loading },
        verticalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        repeat(2) {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                Box(block.weight(1f).height(96.dp))
                Box(block.weight(1f).height(96.dp))
            }
        }
        Spacer(Modifier.height(Space.l))
        Box(block.fillMaxWidth().height(180.dp))
    }
}
