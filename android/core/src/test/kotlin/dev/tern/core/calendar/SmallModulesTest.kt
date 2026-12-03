package dev.tern.core.calendar

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** alerts.rs tests. */
class AlertsTest {
    @Test
    fun remindersBeforeEachInstance() {
        val e = j(
            """{"id": "e1", "title": "Standup", "start": "2026-12-07T09:00:00", "timeZone": "UTC",
            "duration": "PT15M", "recurrenceRules": [{"frequency": "daily", "count": 3}],
            "alerts": {"a1": {"trigger": {"@type": "OffsetTrigger", "offset": "-PT10M"}}}}""",
        )
        val due = dueAlerts(e, null, ts("2026-12-08T08:00:00Z"), ts("2026-12-08T09:00:00Z"))
        assertEquals(1, due.size)
        assertEquals(ts("2026-12-08T08:50:00Z"), due[0].at)
        assertEquals("e1/2026-12-08T09:00:00/a1", due[0].key)
        // Different instances have different keys.
        val next = dueAlerts(e, null, ts("2026-12-09T08:00:00Z"), ts("2026-12-09T09:00:00Z"))
        assertNotEquals(due[0].key, next[0].key)
    }

    @Test
    fun defaultsAbsoluteEndedAndCancelled() {
        val cal = j("""{"defaultAlertsWithTime": {"d": {"trigger": {"offset": "-PT1H"}}}}""")
        val e = j(
            """{"id": "e1", "start": "2026-12-07T10:00:00", "timeZone": "UTC", "duration": "PT1H",
                       "useDefaultAlerts": true}""",
        )
        val due = dueAlerts(e, cal, ts("2026-12-07T00:00:00Z"), ts("2026-12-08T00:00:00Z"))
        assertEquals(ts("2026-12-07T09:00:00Z"), due[0].at)
        assertEquals("e1/-/d", due[0].key)

        val abs = j(
            """{"id": "e2", "start": "2026-12-07T10:00:00", "timeZone": "UTC", "duration": "PT1H",
            "alerts": {"x": {"trigger": {"@type": "AbsoluteTrigger", "when": "2026-12-06T18:00:00Z"}},
                       "y": {"trigger": {"offset": "PT5M", "relativeTo": "end"}},
                       "z": {"trigger": {"offset": "-PT5M"}, "acknowledged": "2026-12-07T09:55:00Z"}}}""",
        )
        val due2 = dueAlerts(abs, null, ts("2026-12-06T00:00:00Z"), ts("2026-12-08T00:00:00Z"))
        assertEquals(listOf(ts("2026-12-06T18:00:00Z"), ts("2026-12-07T11:05:00Z")), due2.map { it.at })

        val cancelled = abs.set("status", str("cancelled"))
        assertTrue(dueAlerts(cancelled, null, ts("2026-12-06T00:00:00Z"), ts("2026-12-08T00:00:00Z")).isEmpty())
        val none = j("""{"id": "e3", "start": "2026-12-07T10:00:00"}""")
        assertTrue(dueAlerts(none, null, 0, Long.MAX_VALUE / 2).isEmpty())
    }
}

/** task.rs tests. */
class TaskTest {
    private fun server() = j(
        """{"id": "t1", "@type": "Task", "calendarIds": {"c": true}, "title": "Buy milk",
            "due": "2026-11-27T10:00:00", "timeZone": "Europe/Amsterdam",
            "x-other": "kept", "priority": 1}""",
    )

    @Test
    fun readsAndPatchesOnlyChanges() {
        val t = taskFromJson(server())
        assertEquals("Buy milk", t.title)
        assertEquals("2026-11-27T10:00:00", t.due)
        assertFalse(t.done)
        assertEquals("c", t.calendarId)
        assertTrue(taskPatch(server(), t).isEmpty())
        assertEquals(jo("""{"progress": "completed"}"""), taskPatch(server(), t.copy(done = true)))
        val p = taskPatch(server(), t.copy(due = null))
        assertEquals(NULL to NULL, p["due"] to p["timeZone"])
    }

    @Test
    fun newTasks() {
        val v = cardForNewTask(Task(title = " Call Bob "), "c")
        assertEquals(jo("""{"@type": "Task", "calendarIds": {"c": true}, "title": "Call Bob"}"""), v)
        assertTrue(isTask(v) && !isTask(j("""{"@type": "Event"}""")))
    }
}

/** freebusy.rs tests. */
class FreeBusyTest {
    private fun b(start: Long, end: Long) = Busy(start, end)

    @Test
    fun proposalsSpreadOverHalfDays() {
        val zone = ZoneId.systemDefault()
        fun at(d: Int, h: Int, m: Int): Long {
            val ldt = LocalDateTime.of(2026, 11, d, h, m)
            return zone.rules.getValidOffsets(ldt).minOf { ldt.toEpochSecond(it) }
        }
        // Monday 30 November 07:10; busy 08:00–10:00 and all Tuesday morning.
        val tue = at(30, 8, 0) + 86_400
        val busy = mergeBusy(listOf(b(at(30, 8, 0), at(30, 10, 0)), b(tue, tue + 4 * 3600)))
        val got = proposeSlots(busy, at(30, 7, 10), 3600, 4)
        val want = listOf(at(30, 10, 0), at(30, 13, 0), at(30, 12, 0) + 86_400, at(30, 8, 0) + 2 * 86_400)
        assertEquals(want, got)
        assertTrue(proposeSlots(busy, at(30, 7, 10), 3600, 0).isEmpty())
    }

    @Test
    fun availabilityLists() {
        val list = j(
            """[
            {"utcStart": "2026-12-02T09:00:00Z", "utcEnd": "2026-12-02T11:00:00Z", "busyStatus": "confirmed"},
            {"utcStart": "2026-12-02T10:30:00Z", "utcEnd": "2026-12-02T12:00:00Z", "busyStatus": "tentative"},
            {"utcStart": "2026-12-02T14:00:00Z", "utcEnd": "2026-12-02T15:00:00Z", "busyStatus": "free"},
            {"utcStart": "bad", "utcEnd": "2026-12-02T15:00:00Z"}
        ]""",
        ).asArr()!!
        assertEquals(listOf(b(1_796_202_000, 1_796_212_800)), busyFromAvailability(list))
    }

    @Test
    fun busyFromCachedEvents() {
        fun ev(id: String, extra: String): kotlinx.serialization.json.JsonElement {
            var v = jo(
                """{"id": "$id", "@type": "Event", "calendarIds": {"c": true},
                "start": "2026-12-02T09:00:00", "timeZone": "Etc/UTC", "duration": "PT1H"}""",
            )
            for ((k, x) in jo(extra)) v = v.with(k, x)
            return v
        }
        val events = listOf(
            ev("busy", "{}"),
            ev("free", """{"freeBusyStatus": "free"}"""),
            ev("cancelled", """{"status": "cancelled"}"""),
            ev("allday", """{"showWithoutTime": true, "duration": "P1D"}"""),
            ev("hidden", """{"calendarIds": {"h": true}}"""),
            ev("declined", """{"start": "2026-12-02T15:00:00"}"""),
        )
        val cals = listOf(j("""{"id": "h", "includeInAvailability": "none"}"""))
        val got = busyFromEvents(events, cals, 1_796_169_600, 1_796_256_000) { it["id"].isStr("declined") }
        assertEquals(listOf(b(1_796_202_000, 1_796_205_600)), got)
    }

    @Test
    fun utcTexts() {
        assertEquals("1970-01-01T00:00:00Z", utcText(0))
        assertEquals("2026-12-02T09:00:00Z", utcText(1_796_202_000))
    }

    @Test
    fun merging() {
        assertEquals(
            listOf(b(0, 30), b(50, 60)),
            mergeBusy(listOf(b(50, 60), b(0, 10), b(5, 20), b(20, 30), b(40, 40))),
        )
    }

    @Test
    fun firstFreeSlot() {
        val h = 3600L
        val busy = mergeBusy(listOf(b(9 * h, 10 * h), b(10 * h, 11 * h + 900), b(13 * h, 14 * h)))
        // From 9:00, one hour: 11:15 is the end of the busy run, rounded up to 11:30.
        assertEquals(11 * h + 1800, freeSlot(busy, 9 * h, 24 * h, h, 1800) { _, _ -> true })
        // Two hours don't fit before 13:00: after it.
        assertEquals(14 * h, freeSlot(busy, 9 * h, 24 * h, 2 * h, 1800) { _, _ -> true })
        // Working hours until 14:00 only: nothing.
        assertNull(freeSlot(busy, 9 * h, 24 * h, 2 * h, 1800) { _, e -> e <= 14 * h })
        // Already free.
        assertEquals(7 * h + 900, freeSlot(busy, 7 * h + 1, 24 * h, h, 900) { _, _ -> true })
    }
}

/** meeting.rs tests. */
class MeetingTest {
    @Test
    fun safeLinksOnly() {
        assertEquals("https://meet.jit.si/TernRoom", safeLink(" https://meet.jit.si/TernRoom "))
        assertEquals("https://Meet.example.org/x", safeLink("HTTPS://Meet.example.org/x"))
        for (bad in listOf(
            "http://meet.jit.si/x",
            "javascript:alert(1)",
            "https://user@evil.example/x",
            "https://meet.jit.si/a b",
            "https://localhost/x",
            "https://exa mple.org",
            "https://evil.example\\@good.example/",
            "file:///etc/passwd",
        )) {
            assertNull(safeLink(bad), bad)
        }
    }

    @Test
    fun knownServices() {
        val cases = listOf(
            "https://meet.jit.si/TernBlueFox" to "jitsi",
            "https://meet.jit.si/" to null,
            "https://8x8.vc/vpaas-magic/room" to "jitsi",
            "https://us02web.zoom.us/j/81234567890?pwd=abc" to "zoom",
            "https://zoom.us/" to null,
            "https://teams.microsoft.com/l/meetup-join/19%3ameeting_abc%40thread.v2/0" to "teams",
            "https://teams.live.com/meet/9876543210" to "teams",
            "https://meet.google.com/abc-defg-hij" to "meet",
            "https://acme.webex.com/meet/jdoe" to "webex",
            "https://whereby.com/team-room" to "whereby",
            "https://example.org/j/123" to null,
        )
        for ((url, want) in cases) assertEquals(want, providerOf(url), url)
    }

    @Test
    fun findsLinksInText() {
        val text = "Join: <https://us02web.zoom.us/j/812?pwd=x>. Agenda at https://example.org/a."
        assertEquals(MeetingLink("https://us02web.zoom.us/j/812?pwd=x", "zoom"), findMeetingLink(text))
        assertEquals(
            MeetingLink("https://meet.google.com/abc-defg-hij", "meet"),
            findMeetingLink("Call: https://meet.google.com/abc-defg-hij, see you"),
        )
        assertNull(findMeetingLink("Notes at https://example.org/notes"))
        assertNull(findMeetingLink("ＨＴＴＰＳ://ünïcode https://"))
    }

    @Test
    fun eventLinks() {
        val own = j(
            """{
            "virtualLocations": {
                "a": { "@type": "VirtualLocation", "uri": "tel:+3212345" },
                "v": { "@type": "VirtualLocation", "uri": "https://meet.libreit.be/TernRoom",
                       "features": { "video": true } }
            },
            "description": "https://meet.google.com/abc-defg-hij"
        }""",
        )
        assertEquals(MeetingLink("https://meet.libreit.be/TernRoom", "other"), meetingLink(own))
        val invite = j(
            """{
            "locations": { "l": { "name": "Microsoft Teams Meeting" } },
            "description": "Click here to join https://teams.microsoft.com/l/meetup-join/19%3a1/0\nMore"
        }""",
        )
        assertEquals("teams", meetingLink(invite)?.provider)
        assertNull(meetingLink(j("""{ "title": "Lunch" }""")))
    }
}

/** birthdays.rs tests. */
class BirthdaysTest {
    @Test
    fun daysInARange() {
        val tz = ZoneOffset.ofHours(1)
        fun ts(y: Int, m: Int, d: Int) = LocalDate.of(y, m, d).atStartOfDay().toEpochSecond(tz)
        val days = birthdayDaysIn(tz, 1990, 5, 12, ts(2026, 1, 1), ts(2028, 1, 1))
        assertEquals(2, days.size)
        assertEquals(LocalDate.of(2026, 5, 12), days[0].date)
        assertEquals(36, days[0].age)
        assertEquals(86_400L, days[0].end - days[0].start)
        // 29 February in a non-leap year; no year = no age.
        val leap = birthdayDaysIn(tz, null, 2, 29, ts(2027, 2, 1), ts(2027, 3, 1))
        assertEquals(LocalDate.of(2027, 2, 28), leap[0].date)
        assertNull(leap[0].age)
        // Not before birth.
        assertTrue(birthdayDaysIn(tz, 2030, 1, 1, ts(2026, 1, 1), ts(2027, 1, 1)).isEmpty())
    }
}

/** batch.rs tests. */
class BatchTest {
    private val tz = ZoneOffset.ofHours(1)
    private fun at(d: Int, h: Int, m: Int) = ZonedDateTime.of(2026, 11, d, h, m, 0, 0, tz)

    @Test
    fun quietHoursPassMidnightAndCoverWeekends() {
        // 2026-11-26 is a Thursday.
        assertTrue(isQuietIn("22:00", "07:00", false, at(26, 23, 30)))
        assertTrue(isQuietIn("22:00", "07:00", false, at(26, 6, 59)))
        assertFalse(isQuietIn("22:00", "07:00", false, at(26, 7, 0)))
        assertFalse(isQuietIn("22:00", "07:00", false, at(26, 12, 0)))
        assertTrue(isQuietIn("12:00", "13:00", false, at(26, 12, 30)))
        assertTrue(isQuietIn("22:00", "07:00", true, at(28, 12, 0)))
        assertFalse(isQuietIn("22:00", "07:00", false, at(28, 12, 0)))
        assertFalse(isQuietIn("09:00", "09:00", false, at(26, 9, 0)))
    }

    @Test
    fun latestPassedSlot() {
        val slots = listOf("09:00", "13:00", "17:00")
        assertEquals(at(26, 13, 0).toEpochSecond(), lastSlotIn(slots, at(26, 14, 30)))
        assertEquals(at(26, 13, 0).toEpochSecond(), lastSlotIn(slots, at(26, 13, 0)))
        // Before the first slot: yesterday's last.
        assertEquals(at(25, 17, 0).toEpochSecond(), lastSlotIn(slots, at(26, 7, 0)))
        assertNull(lastSlotIn(emptyList(), at(26, 7, 0)))
        assertEquals(545, parseSlot("9:05"))
        assertNull(parseSlot("25:00"))
    }

    @Test
    fun nextWeekdayNineOClockInTheirZone() {
        // Thursday 26 Nov 2026 20:00 in Brussels (UTC+1) = 14:00 in New York (UTC-5).
        val now = at(26, 20, 0).toEpochSecond()
        val ny = ZoneOffset.ofHours(-5)
        assertEquals(ZonedDateTime.of(2026, 11, 27, 9, 0, 0, 0, ny).toEpochSecond(), theirMorning(now, -300))
        // Tokyo (UTC+9): already Friday 04:00 there → Friday 09:00.
        val tokyo = ZoneOffset.ofHours(9)
        assertEquals(ZonedDateTime.of(2026, 11, 27, 9, 0, 0, 0, tokyo).toEpochSecond(), theirMorning(now, 540))
        // Friday evening → Monday.
        val fri = at(27, 20, 0).toEpochSecond()
        assertEquals(ZonedDateTime.of(2026, 11, 30, 9, 0, 0, 0, tz).toEpochSecond(), theirMorning(fri, 60))
        assertEquals(60, utcOffsetMinutes("2026-11-26T08:13:00+01:00"))
        assertEquals(-330, utcOffsetMinutes("2026-11-26T08:13:00-05:30"))
        assertEquals(0, utcOffsetMinutes("2026-11-26T08:13:00Z"))
    }
}
