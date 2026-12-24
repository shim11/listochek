package com.vishnya.listochek.ui

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryPeriodTest {
    @Test fun presetsUseInclusiveCalendarDates() {
        val today = day(2024, 2, 29)
        assertEquals(HistoryPeriod(day(2024, 2, 23), today), HistoryPeriodPreset.Week.endingAt(today))
        assertEquals(7, HistoryPeriodPreset.Week.endingAt(today).days)
        assertEquals(HistoryPeriod(day(2024, 1, 29), today), HistoryPeriodPreset.Month.endingAt(today))
        assertEquals(HistoryPeriod(day(2023, 2, 28), today), HistoryPeriodPreset.Year.endingAt(today))
    }

    @Test fun presetsKeepSelectedStartAndClampCalendarEnds() {
        val today = day(2025, 3, 1)
        val start = day(2024, 2, 29)
        assertEquals(HistoryPeriod(start, day(2024, 3, 6)), HistoryPeriodPreset.Week.fromStart(start, today))
        assertEquals(HistoryPeriod(start, day(2024, 3, 29)), HistoryPeriodPreset.Month.fromStart(start, today))
        assertEquals(HistoryPeriod(start, day(2025, 2, 28)), HistoryPeriodPreset.Year.fromStart(start, today))
        val january = day(2025, 1, 31)
        assertEquals(HistoryPeriod(january, day(2025, 2, 28)), HistoryPeriodPreset.Month.fromStart(january, today))
        for (preset in HistoryPeriodPreset.entries) {
            assertEquals(HistoryPeriod(today, today), preset.fromStart(today, today))
            val yesterday = day(2025, 2, 28)
            assertEquals(HistoryPeriod(yesterday, today), preset.fromStart(yesterday, today))
        }
    }

    @Test fun manualStartClampsMonthEndsAndToday() {
        val today = day(2025, 1, 10)
        val period = HistoryPeriodPreset.Month.endingAt(today)
        for (date in 28..31) {
            assertEquals(day(2024, 2, minOf(date, 29)), period.startingAt(day(2024, 1, date), today).end)
        }
        assertEquals(day(2023, 2, 28), period.startingAt(day(2023, 1, 31), today).end)
        assertEquals(day(2024, 1, 31), period.startingAt(day(2023, 12, 31), today).end)
        val changed = period.startingAt(day(2024, 12, 31), today)
        assertEquals(HistoryPeriod(day(2024, 12, 31), today), changed)
        assertEquals(1, changed.copy(end = changed.start).days)
    }

    @Test fun localDeletionBoundariesIncludeDstDays() {
        val zone = TimeZone.getTimeZone("America/New_York")
        for ((date, expectedHours) in listOf(day(2024, 3, 10) to 23, day(2024, 11, 3) to 25)) {
            val start = pickerDayStart(date, zone = zone)
            val end = pickerDayStart(date, nextDay = true, zone = zone)
            assertEquals(expectedHours * 3_600_000L, end - start)
            assertEquals(1, HistoryPeriod(date, date).days)
            assertEquals(date, pickerToday(zone, end - 1))
            assertEquals(shiftPickerDay(date, Calendar.DAY_OF_MONTH, 1), pickerToday(zone, end))
        }
    }

    private fun day(year: Int, month: Int, date: Int): Long =
        GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(year, month - 1, date)
        }.timeInMillis
}
