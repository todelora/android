package com.alondra1.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Locale

/**
 * BL-030 / TODO-ADD-01: the Windows `NaturalDateParser` test vectors (heygenda-windows `TodoTests.Natural_language_*`,
 * also run on macOS and iOS), with the same clock: Saturday 2026-11-21 10:00.
 */
class NaturalDateParserTest {
    private val now = LocalDateTime.of(2026, 11, 21, 10, 0)
    private fun parse(s: String, dayFirst: Boolean = false) = NaturalDateParser.parse(s, now, Locale.US, dayFirst)
    private fun d(s: String) = LocalDate.parse(s)

    private val vectors = listOf(
        listOf("Call Sam tomorrow at 3pm", "Call Sam", "2026-11-22", "15:00"),
        listOf("Call Sam tomorrow 3pm", "Call Sam", "2026-11-22", "15:00"),
        listOf("Report due friday", "Report", "2026-11-27", null),
        listOf("Report next friday", "Report", "2026-11-27", null),
        listOf("Report next tue", "Report", "2026-11-24", null),
        listOf("Dentist on dec 3", "Dentist", "2026-12-03", null),
        listOf("Taxes 15 April", "Taxes", "2027-04-15", null),
        listOf("Launch 2027-01-05 at 09:30", "Launch", "2027-01-05", "09:30"),
        listOf("Renew passport in 2 weeks", "Renew passport", "2026-12-05", null),
        listOf("Plan sprint next week", "Plan sprint", "2026-11-23", null),
        listOf("Read today", "Read", "2026-11-21", null),
        listOf("Movie tonight", "Movie", "2026-11-21", "20:00"),
        listOf("Standup 9:15", "Standup", "2026-11-22", "09:15"),
        listOf("Buy sun cream", "Buy sun cream", null, null),
        listOf("Sat exam prep", "Sat exam prep", null, null),
        listOf("tomorrow", "tomorrow", null, null),
        listOf("Call the plumber", "Call the plumber", null, null),
    )

    @Test fun datesAndTimes() {
        for ((input, title, date, time) in vectors) {
            val p = parse(input!!)
            assertEquals(input, title, p.title)
            assertEquals(input, date, p.dueDate?.toString())
            assertEquals(input, time, p.dueTime?.toString())
        }
    }

    @Test fun recurrenceImportanceAndNumericDates() {
        val rent = parse("Pay rent every month on the 1st")
        assertEquals("Pay rent", rent.title)
        assertEquals(Frequency.Monthly, rent.recurrence?.frequency)
        assertEquals(d("2026-12-01"), rent.dueDate)
        assertEquals(d("2026-12-01"), rent.recurrence?.anchor)

        val gym = parse("Gym every monday !")
        assertEquals("Gym", gym.title)
        assertTrue(gym.important)
        assertEquals(setOf(DayOfWeek.MONDAY), gym.recurrence?.daysOfWeek)
        assertEquals(d("2026-11-23"), gym.dueDate)

        val payroll = parse("Payroll every 2 weeks")
        assertEquals(2, payroll.recurrence?.interval)
        assertEquals(Frequency.Weekly, payroll.recurrence?.frequency)
        assertEquals(d("2026-11-21"), payroll.dueDate)

        assertEquals(d("2026-12-03"), parse("Party on 3/12", dayFirst = true).dueDate)
        assertEquals(d("2027-03-12"), parse("Party on 3/12", dayFirst = false).dueDate)
        assertEquals(Frequency.Weekly, parse("Review every weekday").recurrence?.frequency)
        assertEquals(5, parse("Review every weekday").recurrence?.daysOfWeek?.size)
        assertEquals(Frequency.Daily, parse("Water plants daily").recurrence?.frequency)
        assertEquals(2, parse("Backup every other day").recurrence?.interval)
        // The locale decides numeric dates when not given.
        assertEquals(d("2026-12-03"), NaturalDateParser.parse("Party on 3/12", now, Locale.UK).dueDate)
        assertEquals(d("2027-03-12"), NaturalDateParser.parse("Party on 3/12", now, Locale.US).dueDate)
    }
}
