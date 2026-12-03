package dev.tern.core.contact

import dev.tern.core.calendar.j
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** vcard.rs tests. */
class VCardTest {
    /** Unfold (RFC 6350 §3.2) for checking. */
    private fun unfold(s: String) = s.replace("\r\n ", "")

    @Test
    fun textIsEscaped() {
        assertEquals("a\\,b\\;c\\\\d\\ne", escapeText("a,b;c\\d\ne"))
        assertEquals("x\\ny\\nz", escapeText("x\r\ny\rz"))
        assertEquals("plain", paramValue("plain"))
        assertEquals("\"a:b\"", paramValue("a:b"))
        assertEquals("say ^'hi^'^^^nok", paramValue("say \"hi\"^\nok"))
    }

    @Test
    fun longLinesFoldAt75OctetsWithoutSplittingCharacters() {
        val line = "NOTE:" + "é".repeat(100)
        val folded = foldLine(line)
        assertTrue(folded.endsWith("\r\n"))
        for (l in folded.removeSuffix("\r\n").split("\r\n")) {
            assertTrue(l.toByteArray(Charsets.UTF_8).size <= 75, "octets: $l")
        }
        assertEquals("$line\r\n", unfold(folded))
        // Short lines stay as they are.
        assertEquals("FN:Ann\r\n", foldLine("FN:Ann"))
        // Exactly 75 octets: no fold.
        val exact = "X".repeat(75)
        assertEquals("$exact\r\n", foldLine(exact))
        val longer = "X".repeat(76)
        assertEquals("${"X".repeat(75)}\r\n X\r\n", foldLine(longer))
    }

    @Test
    fun aFullCardBecomesVcard4() {
        val card = j(
            """{
            "@type": "Card", "version": "1.0", "kind": "individual", "id": "x",
            "uid": "urn:uuid:1",
            "name": {"full": "Dr. Carol Jones", "components": [
                {"kind": "title", "value": "Dr."}, {"kind": "given", "value": "Carol"},
                {"kind": "given2", "value": "Ann"}, {"kind": "surname", "value": "Jones; Smith"}]},
            "nicknames": {"k": {"name": "CJ"}},
            "emails": {
                "e1": {"address": "carol@example.com", "contexts": {"work": true}},
                "e2": {"address": "carol@home.example", "contexts": {"private": true}, "pref": 1}},
            "phones": {"p1": {"number": "+31 6 1234", "features": {"mobile": true}}},
            "organizations": {"o": {"name": "Example, BV", "units": [{"name": "R&D"}]}},
            "titles": {"t": {"name": "Boss", "kind": "title"}, "r": {"name": "Lead", "kind": "role"}},
            "addresses": {"a": {"contexts": {"private": true}, "components": [
                {"kind": "name", "value": "Main St"}, {"kind": "number", "value": "5"},
                {"kind": "locality", "value": "Town"}, {"kind": "postcode", "value": "1234"},
                {"kind": "country", "value": "NL"}]}},
            "anniversaries": {"b": {"kind": "birth", "date": {"@type": "PartialDate", "year": 1980, "month": 2, "day": 3}},
                              "w": {"kind": "wedding", "date": {"@type": "PartialDate", "month": 6, "day": 1}}},
            "links": {"l": {"uri": "https://example.com/"}},
            "keywords": {"friends": true, "a,b": true},
            "notes": {"n": {"note": "Line one\nLine two"}},
            "media": {"m": {"kind": "photo", "blobId": "B1", "mediaType": "image/png"},
                      "logo": {"kind": "logo", "uri": "https://example.com/l.png"}}
        }""",
        )
        val out = cardsToVcard(listOf(card to "data:image/png;base64,AAAA"))
        val text = unfold(out)
        val lines = text.split("\r\n")
        assertEquals("BEGIN:VCARD", lines[0])
        assertEquals("VERSION:4.0", lines[1])
        for (expected in listOf(
            "UID:urn:uuid:1",
            "FN:Dr. Carol Jones",
            "N:Jones\\; Smith;Carol;Ann;Dr.;",
            "NICKNAME:CJ",
            "EMAIL;TYPE=home;PREF=1:carol@home.example",
            "EMAIL;TYPE=work:carol@example.com",
            "TEL;TYPE=cell:+31 6 1234",
            "ORG:Example\\, BV;R&D",
            "TITLE:Boss",
            "ROLE:Lead",
            "ADR;TYPE=home:;;Main St 5;Town;;1234;NL",
            "BDAY:19800203",
            "ANNIVERSARY:--0601",
            "URL:https://example.com/",
            "CATEGORIES:a\\,b,friends",
            "NOTE:Line one\\nLine two",
            "PHOTO:data:image/png;base64,AAAA",
            "LOGO:https://example.com/l.png",
            "END:VCARD",
        )) {
            assertTrue(expected in lines, "missing $expected in\n$text")
        }
        // Preferred address first.
        val home = lines.indexOfFirst { "carol@home" in it }
        val work = lines.indexOfFirst { "carol@example" in it }
        assertTrue(home < work)
        assertFalse(lines.any { it.startsWith("KIND") }, "individual is the default")
        assertTrue(out.endsWith("END:VCARD\r\n"))
    }

    @Test
    fun groupsListTheirMembers() {
        val group = j(
            """{"kind": "group", "uid": "urn:uuid:g", "name": {"full": "Team"},
            "members": {"urn:uuid:b": true, "urn:uuid:a": true, "urn:uuid:gone": false}}""",
        )
        val text = unfold(cardsToVcard(listOf(group to null)))
        assertTrue("KIND:group\r\n" in text)
        assertTrue("FN:Team\r\n" in text)
        assertTrue("MEMBER:urn:uuid:a\r\nMEMBER:urn:uuid:b\r\n" in text)
        assertFalse("gone" in text)
    }

    @Test
    fun photosWithoutADownloadAreLeftOutAndNamesFallBack() {
        val card = j("""{"emails": {"e": {"address": "x@y.z"}}, "media": {"m": {"kind": "photo", "blobId": "B"}}}""")
        val text = cardsToVcard(listOf(card to null))
        assertTrue("FN:x@y.z\r\n" in text)
        assertFalse("PHOTO" in text)
        val two = cardsToVcard(listOf(j("""{"name": {"full": "A"}}""") to null, j("""{"name": {"full": "B"}}""") to null))
        assertEquals(2, Regex("BEGIN:VCARD").findAll(two).count())
    }
}

/** dupes.rs tests. */
class DupesTest {
    private fun c(name: String, emails: List<String>, phones: List<String>): Contact {
        val i = name.indexOf(' ')
        val (given, surname) = if (i < 0) name to "" else name.substring(0, i) to name.substring(i + 1)
        return Contact(
            displayName = name,
            given = given,
            surname = surname,
            emails = emails.map { ContactEntry("k", it, Label.WORK) },
            phones = phones.map { ContactEntry("p", it, Label.MOBILE) },
        )
    }

    @Test
    fun findsGroups() {
        val list = listOf(
            c("Eva Smit", listOf("eva@northwind.example"), emptyList()),
            c("E. Smit", listOf("EVA@northwind.example"), listOf("0470/12.34.56")),
            c("Eva", emptyList(), listOf("+32 470 12 34 56")),
            c("Jan Peeters", listOf("jan@a.example"), emptyList()),
            c("Jan Peeters", listOf("jan@b.example"), emptyList()),
            c("Jan", listOf("other@c.example"), emptyList()),
            c("Ann Lee", listOf("ann@x.example"), emptyList()),
        )
        assertEquals(
            listOf(
                DuplicateGroup(listOf(0, 1, 2), DuplicateReason.EMAIL),
                DuplicateGroup(listOf(3, 4), DuplicateReason.NAME),
            ),
            duplicateGroups(list),
        )
    }

    @Test
    fun mergesDetails() {
        val keep = c("Eva Smit", listOf("eva@northwind.example"), listOf("0470 12 34 56")).copy(organization = "")
        val other = c("Eva Smit", listOf("EVA@northwind.example", "eva@home.example"), listOf("+32 470 12 34 56", "03 123 45 67"))
            .copy(organization = "Northwind", title = "CFO", note = "Met at FOSDEM")
        val m = mergeContacts(keep, listOf(other))
        assertEquals(listOf("eva@northwind.example", "eva@home.example"), m.emails.map { it.value })
        assertNull(m.emails[1].key, "a new entry for the server")
        assertEquals(2, m.phones.size, "the same mobile number isn't added twice")
        assertEquals("Northwind" to "CFO", m.organization to m.title)
        assertEquals("Met at FOSDEM", m.note)
    }
}
