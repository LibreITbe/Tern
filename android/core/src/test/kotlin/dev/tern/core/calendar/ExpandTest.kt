package dev.tern.core.calendar

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExpandTest {
    private val fmt = DateTimeFormatter.ofPattern("MM-dd'T'HH:mm'Z'")
    private fun starts(list: List<Occurrence>) =
        list.map { Instant.ofEpochSecond(it.startUtc).atOffset(ZoneOffset.UTC).format(fmt) }

    @Test
    fun aSingleEventInATimeZone() {
        val e = j(
            """{"id": "e1", "title": "Lunch", "start": "2026-12-01T12:30:00",
               "timeZone": "Europe/Amsterdam", "duration": "PT1H"}""",
        )
        val got = occurrences(e, ts("2026-12-01T00:00:00Z"), ts("2026-12-02T00:00:00Z"))
        assertEquals(1, got.size)
        assertEquals(ts("2026-12-01T11:30:00Z"), got[0].startUtc)
        assertEquals(ts("2026-12-01T12:30:00Z"), got[0].endUtc)
        assertTrue(!got[0].recurring && got[0].recurrenceId == null)
        assertTrue(occurrences(e, ts("2026-12-02T00:00:00Z"), ts("2026-12-03T00:00:00Z")).isEmpty())
        // Overlapping the window start counts.
        assertEquals(1, occurrences(e, ts("2026-12-01T12:00:00Z"), ts("2026-12-01T13:00:00Z")).size)
    }

    @Test
    fun weeklyAcrossTheSwitchToSummerTimeKeepsLocalTime() {
        val e = j(
            """{"id": "e1", "title": "Sync", "start": "2027-03-15T10:00:00", "timeZone": "Europe/Amsterdam",
               "duration": "PT1H", "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "weekly", "count": 4}]}""",
        )
        val got = occurrences(e, ts("2027-03-01T00:00:00Z"), ts("2027-05-01T00:00:00Z"))
        assertEquals(listOf("03-15T09:00Z", "03-22T09:00Z", "03-29T08:00Z", "04-05T08:00Z"), starts(got))
        assertEquals("2027-03-29T10:00:00", got[2].recurrenceId)
        assertTrue(got.all { it.recurring && it.endUtc - it.startUtc == 3600L })
        // Only what's in the window.
        val mid = occurrences(e, ts("2027-03-20T00:00:00Z"), ts("2027-03-30T00:00:00Z"))
        assertEquals(listOf("03-22T09:00Z", "03-29T08:00Z"), starts(mid))
    }

    @Test
    fun overridesExcludeMoveChangeAndAddInstances() {
        val e = j(
            """{"id": "e1", "title": "Standup", "start": "2026-12-07T09:00:00", "timeZone": "UTC",
            "duration": "PT15M",
            "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "daily", "count": 5}],
            "recurrenceOverrides": {
                "2026-12-08T09:00:00": {"excluded": true},
                "2026-12-09T09:00:00": {"start": "2026-12-09T11:00:00", "title": "Standup (late)"},
                "2026-12-10T09:00:00": {"locations/l1/name": "Room 9", "duration": "PT30M"},
                "2026-12-20T09:00:00": {}
            },
            "locations": {"l1": {"name": "Room 1"}}}""",
        )
        val got = occurrences(e, ts("2026-12-01T00:00:00Z"), ts("2027-01-01T00:00:00Z"))
        assertEquals(listOf("12-07T09:00Z", "12-09T11:00Z", "12-10T09:00Z", "12-11T09:00Z", "12-20T09:00Z"), starts(got))
        assertEquals("Standup (late)", got[1].title)
        assertEquals("2026-12-09T09:00:00", got[1].recurrenceId, "keeps its original id")
        assertEquals("Room 9" to 1800L, got[2].location to (got[2].endUtc - got[2].startUtc))
        assertEquals("Room 1", got[3].location)
    }

    @Test
    fun allDayEventsAreDates() {
        val e = j(
            """{"id": "e1", "title": "Holiday", "start": "2026-12-24T00:00:00",
               "showWithoutTime": true, "duration": "P2D"}""",
        )
        val got = occurrences(e, ts("2026-12-20T00:00:00Z"), ts("2026-12-31T00:00:00Z"))
        assertEquals(1, got.size)
        assertTrue(got[0].allDay)
        assertEquals("2026-12-24" to "2026-12-26", got[0].startDate to got[0].endDate)
        // No duration: one day.
        val one = j("""{"id": "e2", "start": "2026-12-24T00:00:00", "showWithoutTime": true}""")
        assertEquals("2026-12-25", occurrences(one, ts("2026-12-20T00:00:00Z"), ts("2026-12-31T00:00:00Z"))[0].endDate)
    }

    @Test
    fun untilIntervalAndMonthlyLastFriday() {
        val e = j(
            """{"id": "e1", "start": "2026-01-01T08:00:00", "timeZone": "UTC", "duration": "PT1H",
            "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "daily", "interval": 2, "until": "2026-01-07T23:59:59"}]}""",
        )
        assertEquals(
            listOf("01-01T08:00Z", "01-03T08:00Z", "01-05T08:00Z", "01-07T08:00Z"),
            starts(occurrences(e, ts("2026-01-01T00:00:00Z"), ts("2026-02-01T00:00:00Z"))),
        )
        val lastFriday = j(
            """{"id": "e2", "start": "2026-01-30T16:00:00", "timeZone": "UTC", "duration": "PT1H",
            "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "monthly",
                "byDay": [{"@type": "NDay", "day": "fr", "nthOfPeriod": -1}]}]}""",
        )
        assertEquals(
            listOf("01-30T16:00Z", "02-27T16:00Z", "03-27T16:00Z"),
            starts(occurrences(lastFriday, ts("2026-01-01T00:00:00Z"), ts("2026-04-01T00:00:00Z"))),
        )
    }

    @Test
    fun openEndedRulesAreBoundedByTheWindow() {
        val e = j(
            """{"id": "e1", "start": "2020-01-01T08:00:00", "timeZone": "UTC", "duration": "PT1H",
            "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "daily"}]}""",
        )
        val got = occurrences(e, ts("2026-06-01T00:00:00Z"), ts("2026-06-08T00:00:00Z"))
        assertEquals(7, got.size)
        assertEquals(ts("2026-06-01T08:00:00Z"), utcOf("2026-06-01T10:00:00", "Europe/Amsterdam"))
        assertEquals(3600, offsetAt("Europe/Amsterdam", ts("2026-01-01T00:00:00Z")))
    }

    @Test
    fun stalwartsSingleRecurrenceRuleIsExpanded() {
        // What Stalwart stores for events from iCalendar (CalDAV, parse).
        val e = j(
            """{"id": "e1", "title": "From CalDAV", "start": "2026-12-01T10:00:00",
               "timeZone": "Etc/UTC", "duration": "PT1H",
               "recurrenceRule": {"frequency": "weekly", "count": 3}}""",
        )
        val got = occurrences(e, ts("2026-11-01T00:00:00Z"), ts("2027-01-01T00:00:00Z"))
        assertEquals(listOf("12-01T10:00Z", "12-08T10:00Z", "12-15T10:00Z"), starts(got))
        assertTrue(got[0].recurring)
        val view = eventFromJson(e)
        assertEquals("weekly", view.recurrence!!.frequency)
        // Editing the repeat replaces the single rule with the list.
        val edited = view.copy(recurrence = view.recurrence.copy(count = 5))
        val p = eventPatch(e, edited)
        assertEquals(NULL, p["recurrenceRule"])
        assertEquals(num(5), p["recurrenceRules"].asArr()!![0]["count"])
    }

    // --- more RRULE cases (not in the Rust suite; expected values from RFC 5545 §3.8.5.3
    // examples and python-dateutil, which the `rrule` crate follows) ---------------------

    private fun utcStarts(rule: String, start: String, from: String, to: String): List<String> {
        val e = j(
            """{"id": "x", "start": "$start", "timeZone": "UTC", "duration": "PT1H",
               "recurrenceRules": [$rule]}""",
        )
        return occurrences(e, ts(from), ts(to)).map { it.recurrenceId!! }
    }

    @Test
    fun rfcExamples() {
        // Monthly on the second-to-last Monday? RFC: "monthly on the 1st Friday for 10 occurrences".
        assertEquals(
            listOf("1997-09-05T09:00:00", "1997-10-03T09:00:00", "1997-11-07T09:00:00"),
            utcStarts(
                """{"frequency": "monthly", "count": 3, "byDay": [{"day": "fr", "nthOfPeriod": 1}]}""",
                "1997-09-05T09:00:00", "1997-01-01T00:00:00Z", "1998-12-31T00:00:00Z",
            ),
        )
        // Last weekday of the month (BYSETPOS=-1).
        assertEquals(
            listOf("1997-09-30T09:00:00", "1997-10-31T09:00:00", "1997-11-28T09:00:00"),
            utcStarts(
                """{"frequency": "monthly", "count": 3, "bySetPosition": [-1],
                    "byDay": [{"day": "mo"}, {"day": "tu"}, {"day": "we"}, {"day": "th"}, {"day": "fr"}]}""",
                "1997-09-29T09:00:00", "1997-01-01T00:00:00Z", "1998-12-31T00:00:00Z",
            ),
        )
        // Second-to-last day of the month (BYMONTHDAY=-2).
        assertEquals(
            listOf("1997-09-29T09:00:00", "1997-10-30T09:00:00", "1997-11-29T09:00:00"),
            utcStarts(
                """{"frequency": "monthly", "count": 3, "byMonthDay": [-2]}""",
                "1997-09-28T09:00:00", "1997-01-01T00:00:00Z", "1998-12-31T00:00:00Z",
            ),
        )
        // Monday of week 20 (BYWEEKNO).
        assertEquals(
            listOf("1997-05-12T09:00:00", "1998-05-11T09:00:00", "1999-05-17T09:00:00"),
            utcStarts(
                """{"frequency": "yearly", "count": 3, "byWeekNo": [20], "byDay": [{"day": "mo"}]}""",
                "1997-05-12T09:00:00", "1997-01-01T00:00:00Z", "2000-12-31T00:00:00Z",
            ),
        )
        // Every third year on the 1st, 100th and 200th day (BYYEARDAY).
        assertEquals(
            listOf("1997-01-01T09:00:00", "1997-04-10T09:00:00", "1997-07-19T09:00:00", "2000-01-01T09:00:00"),
            utcStarts(
                """{"frequency": "yearly", "interval": 3, "count": 4, "byYearDay": [1, 100, 200]}""",
                "1997-01-01T09:00:00", "1997-01-01T00:00:00Z", "2001-01-01T00:00:00Z",
            ),
        )
        // Every Tuesday and Thursday in September, weeks starting on Sunday, every other week.
        assertEquals(
            listOf("1997-09-02T09:00:00", "1997-09-04T09:00:00", "1997-09-16T09:00:00", "1997-09-18T09:00:00"),
            utcStarts(
                """{"frequency": "weekly", "interval": 2, "count": 4, "firstDayOfWeek": "su",
                    "byDay": [{"day": "tu"}, {"day": "th"}]}""",
                "1997-09-02T09:00:00", "1997-01-01T00:00:00Z", "1998-01-01T00:00:00Z",
            ),
        )
        // Yearly in March, every Thursday (BYMONTH).
        assertEquals(
            listOf("1997-03-13T09:00:00", "1997-03-20T09:00:00", "1997-03-27T09:00:00", "1998-03-05T09:00:00"),
            utcStarts(
                """{"frequency": "yearly", "count": 4, "byMonth": ["3"], "byDay": [{"day": "th"}]}""",
                "1997-03-13T09:00:00", "1997-01-01T00:00:00Z", "1999-01-01T00:00:00Z",
            ),
        )
        // Daily at 9:00 and 14:30 (BYHOUR/BYMINUTE).
        assertEquals(
            listOf("2026-01-01T09:00:00", "2026-01-01T09:30:00", "2026-01-01T14:00:00", "2026-01-01T14:30:00"),
            utcStarts(
                """{"frequency": "daily", "count": 4, "byHour": [9, 14], "byMinute": [0, 30]}""",
                "2026-01-01T09:00:00", "2026-01-01T00:00:00Z", "2026-02-01T00:00:00Z",
            ),
        )
        // The 31st: months without one are skipped.
        assertEquals(
            listOf("2026-01-31T09:00:00", "2026-03-31T09:00:00", "2026-05-31T09:00:00"),
            utcStarts(
                """{"frequency": "monthly", "count": 3}""",
                "2026-01-31T09:00:00", "2026-01-01T00:00:00Z", "2027-01-01T00:00:00Z",
            ),
        )
    }

    @Test
    fun unreadableRulesShowTheFirstInstanceOnly() {
        // BYMONTHDAY with a weekly rule is refused by the crate.
        assertEquals(
            listOf("2026-01-05T09:00:00"),
            utcStarts(
                """{"frequency": "weekly", "byMonthDay": [5]}""",
                "2026-01-05T09:00:00", "2026-01-01T00:00:00Z", "2026-03-01T00:00:00Z",
            ),
        )
        // UNTIL before the start.
        assertEquals(
            listOf("2026-01-05T09:00:00"),
            utcStarts(
                """{"frequency": "daily", "until": "2025-01-01T00:00:00"}""",
                "2026-01-05T09:00:00", "2026-01-01T00:00:00Z", "2026-03-01T00:00:00Z",
            ),
        )
        assertNull(utcOf("not a date", null))
    }

    @Test
    fun instancesInADaylightSavingGapMoveForward() {
        // 02:30 doesn't exist in Amsterdam on 28 March 2027: that day it's 03:30 CEST.
        val e = j(
            """{"id": "e1", "start": "2027-03-26T02:30:00", "timeZone": "Europe/Amsterdam", "duration": "PT30M",
               "recurrenceRules": [{"frequency": "daily", "count": 3}]}""",
        )
        val got = occurrences(e, ts("2027-03-25T00:00:00Z"), ts("2027-04-01T00:00:00Z"))
        assertEquals(listOf("2027-03-26T02:30:00", "2027-03-27T02:30:00", "2027-03-28T03:30:00"), got.map { it.recurrenceId })
        assertEquals(ts("2027-03-28T01:30:00Z"), got[2].startUtc)
    }
}
