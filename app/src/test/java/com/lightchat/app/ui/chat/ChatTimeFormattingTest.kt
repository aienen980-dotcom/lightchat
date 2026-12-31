package com.lightchat.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class ChatTimeFormattingTest {

    private val utc = TimeZone.getTimeZone("UTC")
    private val loc = Locale.US

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        Calendar.getInstance(utc).apply {
            clear()
            set(year, month, day, hour, minute, second)
        }.timeInMillis

    @Test fun `non-positive timestamps format as empty`() {
        assertEquals("", ChatTimeFormatting.format(0L, at(2026, Calendar.JUNE, 15, 10, 0), loc, utc, "Today"))
        assertEquals("", ChatTimeFormatting.format(-5L, at(2026, Calendar.JUNE, 15, 10, 0), loc, utc, "Today"))
    }

    @Test fun `same local day gets today label and wall time`() {
        val now = at(2026, Calendar.JUNE, 15, 10, 30)
        val then = at(2026, Calendar.JUNE, 15, 8, 5)
        assertEquals("Today 08:05", ChatTimeFormatting.format(then, now, loc, utc, "Today"))
    }

    @Test fun `same local day without a label is just the wall time`() {
        val now = at(2026, Calendar.JUNE, 15, 10, 30)
        val then = at(2026, Calendar.JUNE, 15, 0, 0)
        assertEquals("00:00", ChatTimeFormatting.format(then, now, loc, utc, ""))
    }

    @Test fun `yesterday in the same year is a short date`() {
        val now = at(2026, Calendar.JUNE, 15, 0, 5)
        val then = at(2026, Calendar.JUNE, 14, 23, 55)
        assertEquals("06/14", ChatTimeFormatting.format(then, now, loc, utc, "Today"))
    }

    @Test fun `a date in a previous year includes the year`() {
        val now = at(2026, Calendar.JANUARY, 1, 0, 0)
        val then = at(2025, Calendar.DECEMBER, 31, 23, 59)
        assertEquals("2025/12/31", ChatTimeFormatting.format(then, now, loc, utc, "Today"))
    }

    @Test fun `day boundaries are computed in the supplied time zone`() {
        // 2026-06-15 00:30 at UTC+8 is 2026-06-14 16:30 UTC.
        val zone = TimeZone.getTimeZone("GMT+8")
        val now = at(2026, Calendar.JUNE, 15, 1, 0) // 2026-06-15 09:00 GMT+8
        val then = at(2026, Calendar.JUNE, 13, 16, 30) // 2026-06-14 00:30 GMT+8
        assertEquals("06/14", ChatTimeFormatting.format(then, now, loc, zone, "Today"))
        assertEquals(1, ChatTimeFormatting.calendarDayDifference(then, now, zone))
    }

    @Test fun `calendar day difference is one across midnight and zero within a day`() {
        val beforeMidnight = at(2026, Calendar.JUNE, 14, 23, 59)
        val afterMidnight = at(2026, Calendar.JUNE, 15, 0, 1)
        assertEquals(1, ChatTimeFormatting.calendarDayDifference(beforeMidnight, afterMidnight, utc))
        assertEquals(0, ChatTimeFormatting.calendarDayDifference(beforeMidnight, beforeMidnight, utc))
    }

    @Test fun `calendar day difference counts across a year boundary`() {
        val newYearsEve = at(2025, Calendar.DECEMBER, 31, 20, 0)
        val newYearsDay = at(2026, Calendar.JANUARY, 1, 6, 0)
        assertEquals(1, ChatTimeFormatting.calendarDayDifference(newYearsEve, newYearsDay, utc))
    }
}
