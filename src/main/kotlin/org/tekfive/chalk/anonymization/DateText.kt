package org.tekfive.chalk.anonymization

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale

/** Reads a date the way it was written and writes one back the same way. */
internal object DateText {
    private val YEAR = Regex("(?<!\\d)(1[6-9]\\d{2}|2\\d{3})(?!\\d)")

    private val NUMBERS = Regex("(\\d{1,2})[/-](\\d{1,2})[/-]\\d{4}")
    private const val MONTHS = 12
    private const val LONGEST_MONTH = 31

    private val MONTH_FIRST = formats("MM/dd/uuuu", "M/d/uuuu", "MM-dd-uuuu")
    private val DAY_FIRST = formats("dd/MM/uuuu", "d/M/uuuu", "dd-MM-uuuu")
    private val UNAMBIGUOUS = formats(
        "uuuu-MM-dd",
        "uuuu/MM/dd",
        "MMMM d, uuuu",
        "MMM d, uuuu",
        "d MMMM uuuu",
        "d MMM uuuu",
    )

    private fun formats(vararg patterns: String): List<DateTimeFormatter> {
        return patterns.map { DateTimeFormatter.ofPattern(it, Locale.US).withResolverStyle(ResolverStyle.STRICT) }
    }

    /** The first four-digit year written in [text], or null when it has none. */
    fun yearOf(text: String): Int? {
        val match = YEAR.find(text)
            ?: return null
        return match.value.toInt()
    }

    /**
     * Which way the dates among [texts] are written as numbers. True when one of them can only be day first,
     * such as 13/01/2027, and none can only be month first. False for the reverse. Null when none says or two
     * disagree.
     */
    fun isDayFirst(texts: List<String?>): Boolean? {
        var hasDayFirst = false
        var hasMonthFirst = false
        for (text in texts) {
            if (text == null) {
                continue
            }
            val match = NUMBERS.matchEntire(text.trim())
                ?: continue
            val first = match.groupValues[1].toInt()
            val second = match.groupValues[2].toInt()
            if (first in MONTHS + 1..LONGEST_MONTH && second in 1..MONTHS) {
                hasDayFirst = true
            }
            if (second in MONTHS + 1..LONGEST_MONTH && first in 1..MONTHS) {
                hasMonthFirst = true
            }
        }
        if (hasDayFirst == hasMonthFirst) {
            return null
        }
        return hasDayFirst
    }

    /**
     * Moves the date that [text] is by [days] and writes it in the form it had. Null when [text] is not a date in
     * a form this reads.
     *
     * A date written as numbers is tried month first and then day first, or the other way round with
     * [isDayFirst]. A reading with a month above 12 is not a date, so the order only decides a date that both
     * readings accept, such as 03/04/2027.
     */
    fun shift(text: String, days: Long, isDayFirst: Boolean): String? {
        val date = text.trim()
        var shifted = shiftDateTime(date, days)
        if (shifted == null) {
            shifted = shiftDate(date, days, isDayFirst)
        }
        if (shifted == null) {
            return null
        }
        val start = text.indexOf(date)
        return text.substring(0, start) + shifted + text.substring(start + date.length)
    }

    private fun shiftDateTime(date: String, days: Long): String? {
        try {
            return OffsetDateTime.parse(date).plusDays(days).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        } catch (_: DateTimeParseException) {
            // Not a date and time with an offset. The next form is tried.
        }
        try {
            return LocalDateTime.parse(date).plusDays(days).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
        } catch (_: DateTimeParseException) {
            return null
        }
    }

    private fun shiftDate(date: String, days: Long, isDayFirst: Boolean): String? {
        val ordered = if (isDayFirst) {
            DAY_FIRST + MONTH_FIRST
        } else {
            MONTH_FIRST + DAY_FIRST
        }
        for (format in UNAMBIGUOUS + ordered) {
            try {
                return LocalDate.parse(date, format).plusDays(days).format(format)
            } catch (_: DateTimeParseException) {
                continue
            }
        }
        return null
    }
}
