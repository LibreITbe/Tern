package dev.tern.core.calendar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ICalTest {
    /** Unfold and split into lines (for checking). */
    private fun lines(ics: String) = ics.replace("\r\n ", "").split("\r\n").filter { it.isNotEmpty() }

    private fun has(ics: String, line: String) = lines(ics).any { it == line }

    private fun series() = j(
        """{
        "id": "e1", "uid": "standup@test", "@type": "Event", "calendarIds": {"c": true},
        "title": "Standup; daily, short", "description": "Line 1\nLine 2 \\ end",
        "start": "2026-12-01T09:00:00", "timeZone": "Europe/Amsterdam", "duration": "PT15M",
        "locations": {"l": {"@type": "Location", "name": "Room 2"}},
        "virtualLocations": {"v": {"@type": "VirtualLocation", "name": "Video call",
            "uri": "https://meet.jit.si/TernStandup", "features": {"video": true, "audio": true}},
            "x": {"@type": "VirtualLocation", "uri": "javascript:alert(1)"}},
        "updated": "2026-11-20T10:00:00Z", "created": "2026-11-01T08:00:00Z",
        "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "daily", "until": "2026-12-20T23:59:59"}],
        "recurrenceOverrides": {
            "2026-12-03T09:00:00": {"excluded": true},
            "2026-12-04T09:00:00": {"start": "2026-12-04T10:00:00", "title": "Standup (late)"},
            "2026-12-25T09:00:00": {"title": "Extra"}
        },
        "alerts": {
            "a": {"@type": "Alert", "trigger": {"@type": "OffsetTrigger", "offset": "-PT10M"}},
            "b": {"@type": "Alert", "trigger": {"@type": "OffsetTrigger", "offset": "PT0S", "relativeTo": "end"}},
            "c": {"@type": "Alert", "trigger": {"@type": "AbsoluteTrigger", "when": "2026-11-30T08:00:00Z"}}
        },
        "organizerCalendarAddress": "mailto:boss@example.com",
        "participants": {
            "o": {"@type": "Participant", "name": "The Boss", "calendarAddress": "mailto:boss@example.com",
                  "roles": {"owner": true, "attendee": true}, "participationStatus": "accepted"},
            "p": {"@type": "Participant", "name": "Ann, A.", "calendarAddress": "mailto:ann@example.com",
                  "roles": {"attendee": true, "optional": true}, "participationStatus": "tentative",
                  "expectReply": true}
        },
        "status": "confirmed", "freeBusyStatus": "busy", "keywords": {"work": true}
    }""",
    )

    @Test
    fun escapingAndFolding() {
        assertEquals("a\\;b\\,c\\\\d\\ne", icalEscapeText("a;b,c\\d\ne"))
        assertEquals("\"Ann, A.\"", icalParam("Ann, A."))
        assertEquals("Plain Q", icalParam("Plain \"Q\""))
        val out = StringBuilder()
        val long = "SUMMARY:" + "é".repeat(60)
        icalFold(long, out)
        for (l in out.toString().split("\r\n").filter { it.isNotEmpty() }) {
            assertTrue(l.toByteArray(Charsets.UTF_8).size <= 75, "${l.length} octets")
        }
        assertEquals(long, out.toString().replace("\r\n ", "").trimEnd())
    }

    @Test
    fun exportsASeriesWithOverridesAlertsAndPeople() {
        val ics = exportCalendar("Work, mine", listOf(series()), 1_800_000_000)
        assertTrue(ics.startsWith("BEGIN:VCALENDAR\r\nVERSION:2.0\r\n"))
        assertTrue(ics.endsWith("END:VCALENDAR\r\n"))
        assertTrue(has(ics, "X-WR-CALNAME:Work\\, mine"))
        // The zone is defined, with its daylight-saving changes.
        assertTrue(has(ics, "TZID:Europe/Amsterdam"))
        assertTrue(has(ics, "BEGIN:DAYLIGHT"))
        assertTrue(has(ics, "DTSTART:20261025T030000"), ics)
        assertTrue(has(ics, "TZOFFSETFROM:+0200"))
        assertTrue(has(ics, "TZNAME:CET"))
        // The series.
        assertTrue(has(ics, "UID:standup@test"))
        assertTrue(has(ics, "SUMMARY:Standup\\; daily\\, short"))
        assertTrue(has(ics, "DESCRIPTION:Line 1\\nLine 2 \\\\ end"))
        assertTrue(has(ics, "LOCATION:Room 2"))
        assertTrue(has(ics, "CONFERENCE;VALUE=URI;FEATURE=AUDIO,VIDEO;LABEL=Video call:https://meet.jit.si/TernStandup"))
        assertFalse(ics.contains("javascript"))
        assertTrue(has(ics, "DTSTART;TZID=Europe/Amsterdam:20261201T090000"))
        assertTrue(has(ics, "DURATION:PT15M"))
        assertTrue(has(ics, "DTSTAMP:20261120T100000Z"))
        // UNTIL in UTC (23:59:59 in Amsterdam = 22:59:59Z in winter).
        assertTrue(has(ics, "RRULE:FREQ=DAILY;UNTIL=20261220T225959Z"), ics)
        assertTrue(has(ics, "EXDATE;TZID=Europe/Amsterdam:20261203T090000"))
        // An override outside the rule is an extra date; one inside isn't.
        assertTrue(has(ics, "RDATE;TZID=Europe/Amsterdam:20261225T090000"))
        assertFalse(has(ics, "RDATE;TZID=Europe/Amsterdam:20261204T090000"))
        assertTrue(has(ics, "RECURRENCE-ID;TZID=Europe/Amsterdam:20261204T090000"))
        assertTrue(has(ics, "DTSTART;TZID=Europe/Amsterdam:20261204T100000"))
        assertTrue(has(ics, "SUMMARY:Standup (late)"))
        assertEquals(3, lines(ics).count { it == "BEGIN:VEVENT" })
        // Alerts.
        assertTrue(has(ics, "TRIGGER:-PT10M"))
        assertTrue(has(ics, "TRIGGER;RELATED=END:PT0S"))
        assertTrue(has(ics, "TRIGGER;VALUE=DATE-TIME:20261130T080000Z"))
        // People.
        assertTrue(has(ics, "ORGANIZER;CN=The Boss:mailto:boss@example.com"))
        assertTrue(has(ics, "ATTENDEE;CN=The Boss;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:boss@example.com"))
        assertTrue(has(ics, "ATTENDEE;CN=\"Ann, A.\";ROLE=OPT-PARTICIPANT;PARTSTAT=TENTATIVE;RSVP=TRUE:mailto:ann@example.com"))
        assertTrue(has(ics, "STATUS:CONFIRMED"))
        assertTrue(has(ics, "TRANSP:OPAQUE"))
        assertTrue(has(ics, "CATEGORIES:work"))
    }

    @Test
    fun exportsAllDayUtcFloatingAndTasks() {
        val events = listOf(
            j(
                """{"id": "a", "uid": "day@t", "@type": "Event", "title": "Holiday",
               "start": "2027-04-27T00:00:00", "showWithoutTime": true, "duration": "P2D",
               "freeBusyStatus": "free",
               "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "yearly", "until": "2030-04-27T00:00:00"}]}""",
            ),
            // Stalwart's single-rule form.
            j(
                """{"id": "b", "uid": "utc@t", "@type": "Event", "title": "UTC",
               "start": "2026-12-10T15:00:00", "timeZone": "Etc/UTC", "duration": "PT30M",
               "recurrenceRule": {"frequency": "weekly", "count": 2}}""",
            ),
            j(
                """{"id": "c", "uid": "float@t", "@type": "Event", "title": "Floating",
               "start": "2026-12-11T08:00:00", "duration": "PT1H"}""",
            ),
            j(
                """{"id": "d", "@type": "Task", "title": "Do it", "due": "2026-12-12T17:00:00",
               "timeZone": "Europe/Amsterdam", "progress": "completed"}""",
            ),
        )
        val ics = exportCalendar("x", events, 1_800_000_000)
        assertTrue(has(ics, "DTSTART;VALUE=DATE:20270427"))
        assertTrue(has(ics, "DTEND;VALUE=DATE:20270429"))
        assertTrue(has(ics, "RRULE:FREQ=YEARLY;UNTIL=20300427"))
        assertTrue(has(ics, "TRANSP:TRANSPARENT"))
        assertTrue(has(ics, "DTSTART:20261210T150000Z"))
        assertTrue(has(ics, "RRULE:FREQ=WEEKLY;COUNT=2"))
        assertTrue(has(ics, "DTSTART:20261211T080000"))
        assertTrue(has(ics, "BEGIN:VTODO"))
        assertTrue(has(ics, "UID:d@tern"), "a stand-in UID")
        assertTrue(has(ics, "DUE;TZID=Europe/Amsterdam:20261212T170000"))
        assertTrue(has(ics, "STATUS:COMPLETED"))
        // Only zones in use get a VTIMEZONE (UTC needs none).
        assertEquals(1, lines(ics).count { it.startsWith("TZID:") })
        // Stamped with "now" when there's no `updated`.
        assertTrue(has(ics, "DTSTAMP:20270115T080000Z"))
    }

    @Test
    fun zonesWithoutDaylightSaving() {
        val ev = j(
            """{"id": "a", "uid": "t@t", "@type": "Event", "title": "Tokyo",
                "start": "2026-12-10T15:00:00", "timeZone": "Asia/Tokyo", "duration": "PT1H"}""",
        )
        val ics = exportCalendar("x", listOf(ev), 1_800_000_000)
        assertTrue(has(ics, "TZOFFSETTO:+0900"))
        assertFalse(has(ics, "BEGIN:DAYLIGHT"))
    }

    @Test
    fun sniffingAndCounting() {
        assertTrue(looksLikeIcalendar(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "BEGIN:VCALENDAR\r\nVERSION:2.0".toByteArray()))
        assertTrue(looksLikeIcalendar("  begin:vcalendar\n".toByteArray()))
        assertFalse(looksLikeIcalendar("<html><body>BEGIN:VCALENDAR".toByteArray()))
        assertFalse(looksLikeIcalendar(ByteArray(0)))
        val ics = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:a\r\n END\r\nEND:VEVENT\r\n" +
            "BEGIN:VEVENT\r\nUID:aEND\r\nRECURRENCE-ID:20260101T000000\r\nEND:VEVENT\r\n" +
            "BEGIN:VEVENT\r\nUID:b\r\nEND:VEVENT\r\nBEGIN:VTODO\r\nSUMMARY:no uid\r\nEND:VTODO\r\n" +
            "END:VCALENDAR\r\n"
        // "a" + folded "END" = "aEND" (one series with an override), "b", and the task.
        assertEquals(3, countEvents(ics.toByteArray()))
    }

    @Test
    fun calendarNames() {
        val ics = "BEGIN:VCALENDAR\r\nX-WR-CALNAME:Dutch \\, holidays\r\n  2027\r\nEND:VCALENDAR\r\n".toByteArray()
        assertEquals("Dutch , holidays 2027", calendarName(ics))
        assertNull(calendarName("BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n".toByteArray()))
        val round = exportCalendar("Mine; yes", emptyList(), 0)
        assertEquals("Mine; yes", calendarName(round.toByteArray()))
    }
}
