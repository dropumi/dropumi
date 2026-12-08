// SPDX-License-Identifier: MPL-2.0
//
// The Transfers tab's filters and day sections (apps spec 2, section C).
// Pure: the time zone and the locale (the week's first day, the names in
// the day headers) come from a TransferCalendar, so tests choose them.
// Filters live in memory only; they are never saved.

package io.github.dropumi.appstate

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields
import java.util.Locale

/** The calendar the filters and the day headers follow. */
class TransferCalendar(
    val zone: ZoneId,
    val locale: Locale,
    /** The first day of a week: the locale's own unless given. */
    val firstDayOfWeek: DayOfWeek = WeekFields.of(locale).firstDayOfWeek,
) {
    /** The calendar day [ms] (epoch milliseconds) falls on. */
    fun day(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()

    companion object {
        /** The device's time zone and locale, now. */
        fun current(): TransferCalendar = TransferCalendar(ZoneId.systemDefault(), Locale.getDefault())
    }
}

/** A day's finished transfers, newest first, under a header. */
data class TransferSection(val title: String, val entries: List<HistoryEntry>)

data class TransferFilter(
    val date: DateFilter = DateFilter.All,
    val direction: DirectionFilter = DirectionFilter.ALL,
    val status: StatusFilter = StatusFilter.ALL,
    /** Matched trimmed and case-insensitively against file names and the peer name. */
    val query: String = "",
) {
    sealed interface DateFilter {
        data object All : DateFilter

        data object Today : DateFilter

        /** The locale calendar's week that contains now. */
        data object Week : DateFilter

        /** The calendar month that contains now. */
        data object Month : DateFilter

        /** That calendar day. */
        data class Day(val date: LocalDate) : DateFilter
    }

    enum class DirectionFilter { ALL, RECEIVED, SENT }

    /** NOT_COMPLETED: partial, rejected, cancelled or failed. */
    enum class StatusFilter { ALL, COMPLETED, NOT_COMPLETED }

    /** Any field is not its default. */
    val isActive: Boolean
        get() = date != DateFilter.All ||
            direction != DirectionFilter.ALL ||
            status != StatusFilter.ALL ||
            query.trim().isNotEmpty()

    /** Whether [entry] passes every filter, at [nowMs] in [calendar]. */
    fun matches(entry: HistoryEntry, nowMs: Long, calendar: TransferCalendar): Boolean =
        matchesDate(calendar.day(entry.finishedAtMs), calendar.day(nowMs), calendar) &&
            matchesDirection(entry) &&
            matchesStatus(entry) &&
            matchesQuery(entry)

    /** The matching entries, newest first, grouped by the calendar day they finished on. */
    fun sections(history: List<HistoryEntry>, nowMs: Long, calendar: TransferCalendar): List<TransferSection> {
        val today = calendar.day(nowMs)
        return history
            .filter { matches(it, nowMs, calendar) }
            .sortedByDescending { it.finishedAtMs }
            .groupBy { calendar.day(it.finishedAtMs) }
            .map { (day, entries) -> TransferSection(title(day, today, calendar.locale), entries) }
    }

    private fun matchesDate(day: LocalDate, today: LocalDate, calendar: TransferCalendar): Boolean = when (date) {
        DateFilter.All -> true
        DateFilter.Today -> day == today
        DateFilter.Week -> {
            val start = today.with(TemporalAdjusters.previousOrSame(calendar.firstDayOfWeek))
            !day.isBefore(start) && day.isBefore(start.plusDays(DAYS_PER_WEEK))
        }
        DateFilter.Month -> day.year == today.year && day.month == today.month
        is DateFilter.Day -> day == date.date
    }

    private fun matchesDirection(entry: HistoryEntry): Boolean = when (direction) {
        DirectionFilter.ALL -> true
        DirectionFilter.RECEIVED -> !entry.outgoing
        DirectionFilter.SENT -> entry.outgoing
    }

    private fun matchesStatus(entry: HistoryEntry): Boolean = when (status) {
        StatusFilter.ALL -> true
        StatusFilter.COMPLETED -> entry.outcome == HistoryEntry.Outcome.COMPLETED
        StatusFilter.NOT_COMPLETED -> entry.outcome != HistoryEntry.Outcome.COMPLETED
    }

    private fun matchesQuery(entry: HistoryEntry): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        return entry.peerName.contains(q, ignoreCase = true) ||
            entry.fileNames.any { it.contains(q, ignoreCase = true) } ||
            // A received file's final name, where the folder renamed it.
            entry.savedAs.any { it.contains(q, ignoreCase = true) }
    }

    companion object {
        private const val DAYS_PER_WEEK = 7L

        /** "Today", "Yesterday", "Mon 27 Oct", or "Mon 27 Oct 2025" outside the current year. */
        fun title(day: LocalDate, today: LocalDate, locale: Locale): String = when (day) {
            today -> "Today"
            today.minusDays(1) -> "Yesterday"
            else -> {
                val pattern = if (day.year == today.year) "EEE d MMM" else "EEE d MMM yyyy"
                DateTimeFormatter.ofPattern(pattern, locale).format(day)
            }
        }

        /** The picked day as its chip shows it ("27 Oct"). */
        fun dayLabel(day: LocalDate, locale: Locale): String = DateTimeFormatter.ofPattern("d MMM", locale).format(day)
    }
}
