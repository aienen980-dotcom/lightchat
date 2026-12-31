package com.lightchat.app.ui.chat

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Formats the "last updated" stamp shown in the conversation drawer.
 *
 * The function is pure so the formatting rules can be unit tested without a
 * device clock or timezone. Today is prefixed with the shared "Today" label and
 * shows the wall-clock time, other days show a short date, and dates from
 * earlier years include the year.
 */
object ChatTimeFormatting {

    fun format(
        timestampMillis: Long,
        nowMillis: Long,
        locale: Locale = Locale.getDefault(),
        timeZone: TimeZone = TimeZone.getDefault(),
        todayLabel: String = "",
    ): String {
        if (timestampMillis <= 0L) return ""
        val now = Calendar.getInstance(timeZone, locale).apply { timeInMillis = nowMillis }
        val then = Calendar.getInstance(timeZone, locale).apply { timeInMillis = timestampMillis }
        val sameYear = now.get(Calendar.YEAR) == then.get(Calendar.YEAR)
        val dayDiff = dayNumber(now) - dayNumber(then)
        val time = formatMillis("HH:mm", then, locale, timeZone)
        return when {
            dayDiff == 0L -> if (todayLabel.isNotEmpty()) "$todayLabel $time" else time
            sameYear -> formatMillis("MM/dd", then, locale, timeZone)
            else -> formatMillis("yyyy/MM/dd", then, locale, timeZone)
        }
    }

    /**
     * Local calendar day index (days since 1970-01-01 in the calendar's zone),
     * continuous across month and year boundaries.
     */
    private fun dayNumber(calendar: Calendar): Long {
        val millis = calendar.timeInMillis
        val localMillis = millis + calendar.timeZone.getOffset(millis)
        return Math.floorDiv(localMillis, MILLIS_PER_DAY)
    }

    /** Local calendar days between two epoch values, positive when [laterMillis] is later. */
    fun calendarDayDifference(earlierMillis: Long, laterMillis: Long, timeZone: TimeZone): Int {
        val earlier = Calendar.getInstance(timeZone).apply { timeInMillis = earlierMillis }
        val later = Calendar.getInstance(timeZone).apply { timeInMillis = laterMillis }
        return (dayNumber(later) - dayNumber(earlier)).toInt()
    }

    private fun formatMillis(pattern: String, calendar: Calendar, locale: Locale, timeZone: TimeZone): String {
        val formatter = SimpleDateFormat(pattern, locale)
        formatter.timeZone = timeZone
        return formatter.format(Date(calendar.timeInMillis))
    }

    private const val MILLIS_PER_DAY = 86_400_000L
}
