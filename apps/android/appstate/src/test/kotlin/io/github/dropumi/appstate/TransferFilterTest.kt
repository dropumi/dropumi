// SPDX-License-Identifier: MPL-2.0
//
// The Transfers filters and day sections (apps spec 2, section C), on a
// fixed time zone, locale and "now".
package io.github.dropumi.appstate

import io.github.dropumi.appstate.TransferFilter.DateFilter
import io.github.dropumi.appstate.TransferFilter.DirectionFilter
import io.github.dropumi.appstate.TransferFilter.StatusFilter
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferFilterTest {
    private val zone: ZoneId = ZoneId.of("Asia/Jakarta")
    private val uk = TransferCalendar(zone, Locale.UK)
    private val us = TransferCalendar(zone, Locale.US)

    private fun ms(year: Int, month: Int, day: Int, hour: Int = 12, minute: Int = 0): Long =
        LocalDateTime.of(year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun entry(
        id: String,
        atMs: Long,
        outgoing: Boolean = false,
        outcome: HistoryEntry.Outcome = HistoryEntry.Outcome.COMPLETED,
        peer: String = "Studio Mac",
        files: List<String> = listOf("photo.heic"),
    ) = HistoryEntry(
        id = id,
        outgoing = outgoing,
        peerName = peer,
        peerVerified = true,
        fileNames = files,
        totalBytes = 1u,
        outcome = outcome,
        summary = "",
        finishedAtMs = atMs,
        savedAs = emptyList(),
    )

    private fun ids(filter: TransferFilter, history: List<HistoryEntry>, now: Long, calendar: TransferCalendar = uk) =
        filter.sections(history, now, calendar).flatMap { s -> s.entries.map { it.id } }

    // Thursday 30 October 2025, 09:00.
    private val now = ms(2025, 10, 30, 9)

    @Test
    fun midnightSeparatesYesterdayFromToday() {
        val history = listOf(
            entry("late", ms(2025, 10, 29, 23, 59)),
            entry("early", ms(2025, 10, 30, 0, 0)),
        )
        assertEquals(listOf("early"), ids(TransferFilter(date = DateFilter.Today), history, now))
        val sections = TransferFilter().sections(history, now, uk)
        assertEquals(listOf("Today", "Yesterday"), sections.map { it.title })
        assertEquals(listOf(listOf("early"), listOf("late")), sections.map { s -> s.entries.map { it.id } })
    }

    @Test
    fun weekStartsOnTheLocaleCalendarsFirstDay() {
        assertEquals(DayOfWeek.MONDAY, uk.firstDayOfWeek)
        assertEquals(DayOfWeek.SUNDAY, us.firstDayOfWeek)
        val history = listOf(
            entry("sat", ms(2025, 10, 25, 23, 59)),
            entry("sun", ms(2025, 10, 26, 10)),
            entry("mon", ms(2025, 10, 27, 0, 0)),
            entry("thu", ms(2025, 10, 30, 8)),
        )
        val week = TransferFilter(date = DateFilter.Week)
        // Monday locale: Mon 27 Oct to Sun 2 Nov.
        assertEquals(listOf("thu", "mon"), ids(week, history, now, uk))
        // Sunday locale: Sun 26 Oct to Sat 1 Nov.
        assertEquals(listOf("thu", "mon", "sun"), ids(week, history, now, us))
        // On a Sunday, a Monday-first week began six days earlier.
        val sunday = ms(2025, 11, 2, 9)
        assertEquals(listOf("thu", "mon"), ids(week, history, sunday, uk))
        assertEquals(emptyList<String>(), ids(week, history, sunday, us))
    }

    @Test
    fun monthIsTheCalendarMonthContainingNow() {
        val history = listOf(
            entry("sep30", ms(2025, 9, 30, 23, 59)),
            entry("oct1", ms(2025, 10, 1, 0, 0)),
            entry("oct31", ms(2025, 10, 31, 23, 59)),
            entry("nov1", ms(2025, 11, 1, 0, 0)),
            entry("lastYear", ms(2024, 10, 15)),
        )
        assertEquals(listOf("oct31", "oct1"), ids(TransferFilter(date = DateFilter.Month), history, now))
    }

    @Test
    fun aPickedDayIsThatCalendarDay() {
        val history = listOf(
            entry("before", ms(2025, 10, 26, 23, 59)),
            entry("start", ms(2025, 10, 27, 0, 0)),
            entry("end", ms(2025, 10, 27, 23, 59)),
            entry("after", ms(2025, 10, 28, 0, 0)),
        )
        val filter = TransferFilter(date = DateFilter.Day(LocalDate.of(2025, 10, 27)))
        assertEquals(listOf("end", "start"), ids(filter, history, now))
        assertEquals("27 Oct", TransferFilter.dayLabel(LocalDate.of(2025, 10, 27), Locale.UK))
    }

    @Test
    fun directionAndStatus() {
        val history = listOf(
            entry("inOk", ms(2025, 10, 30, 8), outgoing = false),
            entry("outOk", ms(2025, 10, 30, 7), outgoing = true),
            entry("outPartial", ms(2025, 10, 30, 6), outgoing = true, outcome = HistoryEntry.Outcome.PARTIAL),
            entry("inRejected", ms(2025, 10, 30, 5), outcome = HistoryEntry.Outcome.REJECTED),
            entry("inCancelled", ms(2025, 10, 30, 4), outcome = HistoryEntry.Outcome.CANCELLED),
            entry("outFailed", ms(2025, 10, 30, 3), outgoing = true, outcome = HistoryEntry.Outcome.FAILED),
        )
        assertEquals(
            listOf("inOk", "inRejected", "inCancelled"),
            ids(TransferFilter(direction = DirectionFilter.RECEIVED), history, now),
        )
        assertEquals(
            listOf("outOk", "outPartial", "outFailed"),
            ids(TransferFilter(direction = DirectionFilter.SENT), history, now),
        )
        assertEquals(listOf("inOk", "outOk"), ids(TransferFilter(status = StatusFilter.COMPLETED), history, now))
        assertEquals(
            listOf("outPartial", "inRejected", "inCancelled", "outFailed"),
            ids(TransferFilter(status = StatusFilter.NOT_COMPLETED), history, now),
        )
        assertEquals(
            listOf("outPartial", "outFailed"),
            ids(TransferFilter(direction = DirectionFilter.SENT, status = StatusFilter.NOT_COMPLETED), history, now),
        )
    }

    @Test
    fun queryMatchesFileNamesAndThePeerNameIgnoringCase() {
        val history = listOf(
            entry("lease", ms(2025, 10, 30, 8), peer = "Maya's phone", files = listOf("IMG_2041.heic", "Lease-draft.pdf")),
            entry("studio", ms(2025, 10, 30, 7), peer = "Studio Mac", files = listOf("Beach-trip.mov")),
        )
        assertEquals(listOf("lease"), ids(TransferFilter(query = "lease"), history, now))
        assertEquals(listOf("lease"), ids(TransferFilter(query = "  img_2041  "), history, now))
        assertEquals(listOf("studio"), ids(TransferFilter(query = "STUDIO"), history, now))
        assertEquals(listOf("lease"), ids(TransferFilter(query = "maya"), history, now))
        assertEquals(emptyList<String>(), ids(TransferFilter(query = "nothing"), history, now))
        assertEquals(listOf("lease", "studio"), ids(TransferFilter(query = "   "), history, now))
        val renamed = entry("renamed", ms(2025, 10, 30, 6)).copy(savedAs = listOf("photo (2).heic"))
        assertEquals(listOf("renamed"), ids(TransferFilter(query = "(2)"), history + renamed, now))
    }

    @Test
    fun sectionTitles() {
        val today = LocalDate.of(2025, 10, 30)
        assertEquals("Today", TransferFilter.title(today, today, Locale.UK))
        assertEquals("Yesterday", TransferFilter.title(LocalDate.of(2025, 10, 29), today, Locale.UK))
        assertEquals("Mon 27 Oct", TransferFilter.title(LocalDate.of(2025, 10, 27), today, Locale.UK))
        assertEquals("Mon 27 Oct", TransferFilter.title(LocalDate.of(2025, 10, 27), today, Locale.US))
        assertEquals("Sun 27 Oct 2024", TransferFilter.title(LocalDate.of(2024, 10, 27), today, Locale.UK))
        // Yesterday across a year boundary is still "Yesterday".
        assertEquals("Yesterday", TransferFilter.title(LocalDate.of(2024, 12, 31), LocalDate.of(2025, 1, 1), Locale.UK))
    }

    @Test
    fun sectionsAreNewestFirstAndGroupedByDay() {
        val history = listOf(
            entry("a", ms(2025, 10, 27, 9)),
            entry("b", ms(2025, 10, 30, 7)),
            entry("c", ms(2025, 10, 27, 18)),
            entry("d", ms(2025, 10, 30, 8)),
        )
        val sections = TransferFilter().sections(history, now, uk)
        assertEquals(listOf("Today", "Mon 27 Oct"), sections.map { it.title })
        assertEquals(listOf(listOf("d", "b"), listOf("c", "a")), sections.map { s -> s.entries.map { it.id } })
    }

    @Test
    fun activeWhenAnyFieldIsNotItsDefault() {
        assertFalse(TransferFilter().isActive)
        assertFalse(TransferFilter(query = "  ").isActive)
        assertTrue(TransferFilter(date = DateFilter.Today).isActive)
        assertTrue(TransferFilter(direction = DirectionFilter.SENT).isActive)
        assertTrue(TransferFilter(status = StatusFilter.COMPLETED).isActive)
        assertTrue(TransferFilter(query = "x").isActive)
    }
}
