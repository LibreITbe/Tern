package dev.tern.core.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SearchTest {
    @Test
    fun spacesResolveToTheirPeople() {
        val acme = Space(id = "1", name = "Acme Corp", domains = listOf("acme.com"), addresses = listOf("jan@gmail.com"))
        val q = parseSearch("space:\"acme corp\" offer").resolveSpaces(listOf(acme))
        assertEquals(listOf("acme.com", "jan@gmail.com"), q.anyParty)
        assertEquals(listOf("offer"), q.text)
        val none = parseSearch("space:Nope").resolveSpaces(listOf(acme))
        assertEquals(1, none.anyParty.size)
        assertTrue(none.anyParty[0].startsWith('\u0000'))
    }

    @Test
    fun parsesTermsPhrasesAndOperators() {
        val q = parseSearch(
            "lunch \"at noon\" from:carol TO:bob@x.org subject:\"weekly plan\" has:attachment is:unread is:flagged",
        )
        assertEquals(listOf("lunch", "at noon"), q.text)
        assertEquals(listOf("carol"), q.from)
        assertEquals(listOf("bob@x.org"), q.to)
        assertEquals(listOf("weekly plan"), q.subject)
        assertTrue(q.hasAttachment && q.flagged)
        assertEquals(false, q.seen)
    }

    @Test
    fun labelsInTheSearchBox() {
        val q = parseSearch("label:Work tag:\"Project X\" invoice").resolveLabels(defaultLabels())
        assertEquals(listOf("\$label2", "project_x"), q.labels)
        assertEquals(listOf("invoice"), q.text)
    }

    @Test
    fun vipsResolveToAddresses() {
        // Not in the Rust tests: `resolve_vips`.
        assertEquals(listOf("a@x.org"), parseSearch("is:vip").resolveVips(listOf("a@x.org")).anyFrom)
        assertEquals(listOf(MATCHES_NOBODY), parseSearch("is:VIP").resolveVips(emptyList()).anyFrom)
        assertEquals(emptyList(), parseSearch("x").resolveVips(listOf("a@x.org")).anyFrom)
    }

    @Test
    fun datesAreUtcMidnight() {
        assertEquals(0L, parseDate("1970-01-01"))
        assertEquals(1_795_132_800L, parseDate("2026-11-20"))
        assertEquals(1_709_164_800L, parseDate("2024-02-29"))
        val q = parseSearch("before:2026-11-21 after:2026-11-20")
        assertEquals(1_795_132_800L, q.after)
        assertEquals(1_795_219_200L, q.before)
    }

    @Test
    fun unknownOrMalformedOperatorsStayText() {
        val q = parseSearch("before:soon in:inbox is:weird foo: https://x.org")
        assertEquals(listOf("before:soon", "in:inbox", "is:weird", "foo:", "https://x.org"), q.text)
        assertNull(q.before)
    }

    @Test
    fun emptyInputIsEmpty() {
        assertTrue(parseSearch("   ").isEmpty())
        assertFalse(parseSearch("is:read").isEmpty())
    }
}
