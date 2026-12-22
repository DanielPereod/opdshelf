package io.github.danielpereod.opdshelf.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Reading statistics as the server works them out (`GET /api/stats`), from every device's reading. */
@Serializable
data class ReadingStats(
    val today: TodayStats = TodayStats(),
    @SerialName("total_seconds") val totalSeconds: Long = 0,
    @SerialName("reading_days") val readingDays: Int = 0,
    val streak: Streak = Streak(),
    /** The last 30 days, oldest first, the ones without reading included. */
    val days: List<DayStats> = emptyList(),
    /** The most read books of the last 30 days, most read first. */
    @SerialName("top_books") val topBooks: List<TopBook> = emptyList(),
    /** Books finished in each of the last 12 months, oldest first. */
    val finished: List<MonthStats> = emptyList(),
    /** The bars and totals of the range asked for; null from servers older than ranges. */
    val chart: StatsChart? = null,
    val period: StatsPeriod? = null,
) {
    /** Nothing read on any device yet. */
    val isEmpty: Boolean get() = totalSeconds <= 0 && finished.all { it.count == 0 }

    val last30Seconds: Long get() = days.sumOf { it.seconds }

    /** Days with a full minute of reading or more, as the server counts them for the streak. */
    val readingDaysIn30: Int get() = days.count { it.seconds >= READING_DAY_SECONDS }

    /** Books finished in [year] (e.g. "2026"), as far as the last 12 months go. */
    fun finishedIn(year: String): Int = finished.filter { it.month.startsWith("$year-") }.sumOf { it.count }
}

@Serializable
data class TodayStats(val seconds: Long = 0, val sessions: Int = 0)

@Serializable
data class Streak(val current: Int = 0, val longest: Int = 0)

/** [date] is YYYY-MM-DD. */
@Serializable
data class DayStats(val date: String = "", val seconds: Long = 0)

@Serializable
data class TopBook(
    val document: String = "",
    val title: String? = null,
    val seconds: Long = 0,
    /** Null when the file is no longer in the library. */
    val path: String? = null,
    val authors: String? = null,
)

/** Time read in each [unit] (`day`, `month` or `year`) of a range, oldest first. */
@Serializable
data class StatsChart(val unit: String = "day", val parts: List<StatsPart> = emptyList())

/** [key] is YYYY-MM-DD, YYYY-MM or YYYY. */
@Serializable
data class StatsPart(val key: String = "", val seconds: Long = 0)

@Serializable
data class StatsPeriod(
    val seconds: Long = 0,
    val sessions: Int = 0,
    @SerialName("reading_days") val readingDays: Int = 0,
    val finished: Int = 0,
)

/** The ranges the statistics can be seen in, by the name the server gives them. */
enum class StatsRange(val key: String) { Week("7d"), Month("30d"), Year("12m"), All("all") }

/** [month] is YYYY-MM. */
@Serializable
data class MonthStats(val month: String = "", val count: Int = 0, val books: List<FinishedBook> = emptyList())

@Serializable
data class FinishedBook(val document: String = "", val title: String? = null, val at: Long = 0)

/** The last statistics fetched, kept to show them offline; [fetchedAt] in milliseconds. */
@Serializable
data class CachedStats(val stats: ReadingStats, val fetchedAt: Long, val range: StatsRange = StatsRange.Month)

/**
 * A day counts as a reading day (for the streak and the days read) from this
 * much reading on, as on the server; durations are written in whole minutes
 * read, so a day with "1 min" is always a reading day and 33 s show "0 min".
 */
const val READING_DAY_SECONDS = 60L

/**
 * A duration as the web panel writes it: whole minutes under an hour, then
 * hours and minutes, without "0 min" ("13 h", never "13 h 0 min").
 */
data class ReadingTime(val hours: Long, val minutes: Long)

fun readingTime(seconds: Long): ReadingTime {
    val minutes = seconds.coerceAtLeast(0) / 60
    return if (minutes < 60) ReadingTime(0, minutes) else ReadingTime(minutes / 60, minutes % 60)
}
