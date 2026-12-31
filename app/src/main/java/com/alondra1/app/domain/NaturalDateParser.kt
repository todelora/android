package com.alondra1.app.domain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatterBuilder
import java.time.format.FormatStyle
import java.util.Locale

/** What quick add read from a typed line: the title and any due date, time, repeat and importance it named. */
data class ParsedTaskInput(
    val title: String,
    val dueDate: LocalDate? = null,
    val dueTime: LocalTime? = null,
    val recurrence: RecurrenceRule? = null,
    val important: Boolean = false,
) {
    val hasSchedule: Boolean get() = dueDate != null || dueTime != null || recurrence != null
}

/**
 * Offline, English-keyword parser for quick add (BL-030, TODO-ADD-01): "Pay rent every month on the 1st", "Call Sam
 * tomorrow at 3pm", "Report next friday !". A port of the Windows `NaturalDateParser` (heygenda-windows
 * Core/Tasks/NaturalDateParser.cs) with the same rules and test vectors; it never contacts a service. A line that would
 * leave no title is kept as typed.
 */
object NaturalDateParser {
    private val dayNames = listOf("sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday")
    private val monthNames = listOf("january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december")
    private val weekdays = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)

    /** [dayFirst]: numeric dates such as 3/12 read day first (from the [locale]'s short date order when null). */
    fun parse(input: String, now: LocalDateTime, locale: Locale = Locale.getDefault(), dayFirst: Boolean? = null): ParsedTaskInput {
        val trimmed = input.trim()
        val today = now.toLocalDate()
        val readDayFirst = dayFirst ?: isDayFirst(locale)
        var text = " $trimmed "
        var date: LocalDate? = null
        var time: LocalTime? = null
        var rule: RecurrenceRule? = null
        var important = false

        importantPattern.find(text)?.let { important = true; text = cut(text, it) }
        everyPattern.find(text)?.let { rule = readRecurrence(it); text = cut(text, it) }
        timePattern.find(text)?.let { m -> readTime(m)?.let { time = it; text = cut(text, m) } }
        for (reader in dateReaders) {
            val m = reader.pattern.find(text) ?: continue
            val value = reader.read(m, today, readDayFirst) ?: continue
            date = value.first
            if (time == null) time = value.second
            text = cut(text, m)
            break
        }

        val title = text.replace(spaces, " ").trim().trim(',', ';', '-').trim()
        if (title.isEmpty()) return ParsedTaskInput(title = trimmed)

        rule?.let { r ->
            val due = date ?: if (r.frequency == Frequency.Weekly && r.daysOfWeek.isNotEmpty()) nextOnOrAfter(today, r.daysOfWeek) else today
            date = due
            rule = r.copy(anchor = due)
        } ?: time?.let { t -> if (date == null) date = if (now.toLocalTime() < t) today else today.plusDays(1) }

        return ParsedTaskInput(title, date, time, rule, important)
    }

    private fun isDayFirst(locale: Locale): Boolean {
        val pattern = DateTimeFormatterBuilder.getLocalizedDateTimePattern(FormatStyle.SHORT, null, IsoChronology.INSTANCE, locale)
        return pattern.firstOrNull { it in "dMy" } == 'd'
    }

    // Patterns (the Windows parser's). Java has no duplicate group names, so alternatives are numbered as on macOS.

    private const val MONTHS = "jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?"
    private fun regex(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)
    private val spaces = Regex("\\s+")
    private val importantPattern = regex("""\s(?:!|!important|!!)\s*$""")
    private val everyPattern = regex(
        """\s(?:(?:repeat(?:s|ing)?\s+)?every\s+(?:(?<other>other)\s+|(?<n>\d{1,3})\s+)?(?<word>days?|weeks?|months?|years?|weekdays?|mon(?:day)?|tue(?:sday)?|wed(?:nesday)?|thu(?:rsday)?|fri(?:day)?|sat(?:urday)?|sun(?:day)?)|(?<word2>daily|weekly|monthly|yearly|annually))\s""",
    )
    private val timePattern = regex(
        """\s(?:at\s+)?(?:(?<noon>noon|midnight)|(?<h>\d{1,2})(?::(?<m>\d{2}))?\s*(?<ap>am|pm|a\.m\.|p\.m\.)|(?:at\s+)(?<h2>\d{1,2}):(?<m2>\d{2})|(?<h3>[01]?\d|2[0-3]):(?<m3>[0-5]\d))\s""",
    )

    private fun MatchResult.g(name: String): String? = runCatching { groups[name]?.value }.getOrNull()

    private class DateReader(val pattern: Regex, val read: (MatchResult, LocalDate, Boolean) -> Pair<LocalDate, LocalTime?>?)

    private val dateReaders: List<DateReader> = listOf(
        DateReader(regex("""\s(?:due\s+|by\s+)?(?:the\s+)?day\s+after\s+tomorrow\s""")) { _, today, _ -> today.plusDays(2) to null },
        DateReader(regex("""\s(?:due\s+|by\s+)?(?<w>today|tonight|tomorrow|tmrw|tmr)\s""")) { m, today, _ ->
            when (m.g("w")?.lowercase()) {
                "today" -> today to null
                "tonight" -> today to LocalTime.of(20, 0)
                else -> today.plusDays(1) to null
            }
        },
        DateReader(regex("""\s(?:due\s+|by\s+)?in\s+(?<n>\d{1,3})\s+(?<u>days?|weeks?|months?|years?)\s""")) { m, today, _ ->
            val n = m.g("n")?.toLongOrNull() ?: return@DateReader null
            when (m.g("u")?.lowercase()?.first()) {
                'd' -> today.plusDays(n) to null
                'w' -> today.plusDays(7 * n) to null
                'm' -> today.plusMonths(n) to null
                else -> today.plusYears(n) to null
            }
        },
        DateReader(regex("""\s(?:due\s+|by\s+)?next\s+(?<u>week|month|year)\s""")) { m, today, _ ->
            when (m.g("u")?.lowercase()) {
                "week" -> Recurrence.weekStart(today).plusDays(7) to null
                "month" -> today.withDayOfMonth(1).plusMonths(1) to null
                else -> LocalDate.of(today.year + 1, 1, 1) to null
            }
        },
        DateReader(regex("""\s(?:due\s+|by\s+)?(?:this\s+)?weekend\s""")) { _, today, _ ->
            (if (today.dayOfWeek == DayOfWeek.SATURDAY || today.dayOfWeek == DayOfWeek.SUNDAY) today else nextOnOrAfter(today, setOf(DayOfWeek.SATURDAY))) to null
        },
        DateReader(regex("""\s(?:due\s+|by\s+|on\s+)?(?<next>next\s+|this\s+)?(?<d>monday|tuesday|wednesday|thursday|friday|saturday|sunday)\s"""), ::readWeekday),
        DateReader(regex("""\s(?:due\s+|by\s+|on\s+|(?<next>next\s+|this\s+))(?<d>mon|tues?|wed|thur?s?|fri|sat|sun)\s"""), ::readWeekday),
        DateReader(regex("""\s(?:due\s+|by\s+|on\s+)?(?<y>\d{4})-(?<mo>\d{1,2})-(?<d>\d{1,2})\s""")) { m, _, _ ->
            build(m.g("y")!!.toInt(), m.g("mo")!!.toInt(), m.g("d")!!.toInt())?.let { it to null }
        },
        DateReader(regex("""\s(?:due\s+|by\s+|on\s+)?(?<mn>$MONTHS)\.?\s+(?<d>\d{1,2})(?:st|nd|rd|th)?(?:,?\s+(?<y>\d{4}))?\s""")) { m, today, _ ->
            fromParts(today, monthIndex(m.g("mn").orEmpty()), m.g("d").orEmpty(), m.g("y"))
        },
        DateReader(regex("""\s(?:due\s+|by\s+|on\s+)?(?:the\s+)?(?<d>\d{1,2})(?:st|nd|rd|th)?\s+(?:of\s+)?(?<mn>$MONTHS)\.?(?:,?\s+(?<y>\d{4}))?\s""")) { m, today, _ ->
            fromParts(today, monthIndex(m.g("mn").orEmpty()), m.g("d").orEmpty(), m.g("y"))
        },
        DateReader(regex("""\s(?:due\s+|by\s+|on\s+)(?<a>\d{1,2})[/.](?<b>\d{1,2})(?:[/.](?<y>\d{2,4}))?\s""")) { m, today, dayFirst ->
            val a = m.g("a").orEmpty()
            val b = m.g("b").orEmpty()
            val month = (if (dayFirst) b else a).toIntOrNull() ?: return@DateReader null
            var year = m.g("y")
            if (year?.length == 2) year = "20$year"
            fromParts(today, month, if (dayFirst) a else b, year)
        },
        DateReader(regex("""\s(?:due\s+|by\s+)?on\s+the\s+(?<d>\d{1,2})(?:st|nd|rd|th)\s""")) { m, today, _ ->
            val day = m.g("d")?.toIntOrNull() ?: return@DateReader null
            build(today.year, today.monthValue, day)?.takeIf { it >= today }?.let { return@DateReader it to null }
            val next = today.withDayOfMonth(1).plusMonths(1)
            build(next.year, next.monthValue, day)?.let { it to null }
        },
    )

    // Readers

    private fun readRecurrence(m: MatchResult): RecurrenceRule {
        val word = (m.g("word") ?: m.g("word2")).orEmpty().lowercase()
        var interval = m.g("n")?.toIntOrNull() ?: 1
        if (m.g("other") != null) interval = 2
        interval = interval.coerceIn(1, 999)
        return when (word) {
            "daily", "day", "days" -> RecurrenceRule(Frequency.Daily, interval)
            "weekly", "week", "weeks" -> RecurrenceRule(Frequency.Weekly, interval)
            "monthly", "month", "months" -> RecurrenceRule(Frequency.Monthly, interval)
            "yearly", "annually", "year", "years" -> RecurrenceRule(Frequency.Yearly, interval)
            "weekday", "weekdays" -> RecurrenceRule(Frequency.Weekly, interval, weekdays)
            else -> RecurrenceRule(Frequency.Weekly, interval, dayIndex(word)?.let(::setOf).orEmpty())
        }
    }

    private fun readTime(m: MatchResult): LocalTime? {
        m.g("noon")?.let { return if (it.equals("noon", ignoreCase = true)) LocalTime.NOON else LocalTime.MIDNIGHT }
        var hour = (m.g("h") ?: m.g("h2") ?: m.g("h3"))?.toIntOrNull() ?: return null
        val minuteText = m.g("m") ?: m.g("m2") ?: m.g("m3")
        val minute = minuteText?.toIntOrNull() ?: 0
        val meridiem = m.g("ap").orEmpty().lowercase()
        if (meridiem.isNotEmpty()) {
            if (hour !in 1..12) return null
            hour = hour % 12 + if (meridiem.startsWith('p')) 12 else 0
        } else if (minuteText == null) {
            return null
        }
        return if (hour in 0..23 && minute in 0..59) LocalTime.of(hour, minute) else null
    }

    @Suppress("UNUSED_PARAMETER")
    private fun readWeekday(m: MatchResult, today: LocalDate, dayFirst: Boolean): Pair<LocalDate, LocalTime?>? {
        val day = dayIndex(m.g("d").orEmpty()) ?: return null
        if (m.g("next")?.trim()?.equals("next", ignoreCase = true) == true) {
            return nextOnOrAfter(Recurrence.weekStart(today).plusDays(7), setOf(day)) to null
        }
        return nextOnOrAfter(today.plusDays(1), setOf(day)) to null
    }

    private fun fromParts(today: LocalDate, month: Int, dayText: String, yearText: String?): Pair<LocalDate, LocalTime?>? {
        val day = dayText.toIntOrNull() ?: return null
        yearText?.toIntOrNull()?.let { year -> return build(year, month, day)?.let { it to null } }
        var date = build(today.year, month, day) ?: return null
        if (date < today) date = build(today.year + 1, month, day) ?: date
        return date to null
    }

    private fun build(year: Int, month: Int, day: Int): LocalDate? =
        if (year in 1900..9999 && month in 1..12 && day >= 1 && day <= YearMonth.of(year, month).lengthOfMonth()) LocalDate.of(year, month, day) else null

    private fun nextOnOrAfter(start: LocalDate, days: Set<DayOfWeek>): LocalDate =
        (0L until 7L).map { start.plusDays(it) }.firstOrNull { it.dayOfWeek in days } ?: start

    /** Sunday-first names as in the Windows parser; java.time numbers Monday 1 .. Sunday 7. */
    private fun dayIndex(text: String): DayOfWeek? {
        val lower = text.lowercase()
        if (lower.length < 3) return null
        val i = dayNames.indexOfFirst { it.startsWith(lower.take(3)) }
        return if (i < 0) null else DayOfWeek.of(if (i == 0) 7 else i)
    }

    private fun monthIndex(text: String): Int {
        val prefix = text.lowercase().take(3)
        return monthNames.indexOfFirst { it.startsWith(prefix) }.coerceAtLeast(0) + 1
    }

    /** Removes the match, leaving a space so the words around it stay apart. */
    private fun cut(text: String, m: MatchResult): String = text.replaceRange(m.range, " ")
}
