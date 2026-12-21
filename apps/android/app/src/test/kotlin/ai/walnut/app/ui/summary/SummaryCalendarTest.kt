package ai.walnut.app.ui.summary

import ai.walnut.app.data.WalnutApiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset

class SummaryCalendarTest {

    @Test
    fun buildCalendarMonthCells_december2026_startsTuesdayWith31Days() {
        val cells = buildCalendarMonthCells(YearMonth.of(2026, 12))
        assertEquals(35, cells.size)
        assertNull(cells[0]) // Monday blank
        assertEquals(LocalDate.of(2026, 12, 1), cells[1])
        assertEquals(LocalDate.of(2026, 12, 31), cells[31])
        assertNull(cells[32])
        assertNull(cells[33])
        assertNull(cells[34])
    }

    @Test
    fun buildCalendarMonthCells_handlesLeapAndNonLeapFebruary() {
        val leapFeb = buildCalendarMonthCells(YearMonth.of(2024, 2))
        assertEquals(0, leapFeb.size % 7)
        assertEquals(29, leapFeb.filterNotNull().size)
        assertEquals(LocalDate.of(2024, 2, 29), leapFeb.filterNotNull().last())

        val normalFeb = buildCalendarMonthCells(YearMonth.of(2026, 2))
        assertEquals(0, normalFeb.size % 7)
        assertEquals(28, normalFeb.filterNotNull().size)
        assertEquals(LocalDate.of(2026, 2, 1), normalFeb[6]) // Feb 1 2026 is Sunday -> index 6
        assertEquals(LocalDate.of(2026, 2, 28), normalFeb.filterNotNull().last())
    }

    @Test
    fun buildCalendarMonthCells_mondayStartHasZeroLeadingBlanks() {
        // 2026-06-01 is Monday
        val cells = buildCalendarMonthCells(YearMonth.of(2026, 6))
        assertEquals(LocalDate.of(2026, 6, 1), cells[0])
        assertEquals(30, cells.filterNotNull().size)
        assertEquals(35, cells.size)
    }

    @Test
    fun extractLocalDate_preservesYearAndMonthAcrossDifferentMonths() {
        val nov12 = LocalDate.of(2026, 11, 12).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val dec12 = LocalDate.of(2026, 12, 12).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

        val d1 = WalnutApiClient.extractLocalDate(nov12, ZoneOffset.UTC)
        val d2 = WalnutApiClient.extractLocalDate(dec12, ZoneOffset.UTC)

        assertEquals(LocalDate.of(2026, 11, 12), d1)
        assertEquals(LocalDate.of(2026, 12, 12), d2)
    }
}
