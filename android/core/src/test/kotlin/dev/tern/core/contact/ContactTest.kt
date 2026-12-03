package dev.tern.core.contact

import dev.tern.core.calendar.asObj
import dev.tern.core.calendar.get
import dev.tern.core.calendar.j
import dev.tern.core.calendar.jo
import dev.tern.core.calendar.num
import dev.tern.core.calendar.remove
import dev.tern.core.calendar.str
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContactTest {
    /** The card Stalwart returned in our experiments (photo already a blob). */
    private fun carol() = jo(
        """{
        "@type": "Card", "version": "1.0", "kind": "individual", "id": "b",
        "uid": "urn:uuid:1",
        "addressBookIds": {"b": true},
        "name": {"full": "Carol Jones", "isOrdered": true, "components": [
            {"kind": "title", "value": "Dr."},
            {"kind": "given", "value": "Carol"}, {"kind": "surname", "value": "Jones"}]},
        "emails": {
            "e1": {"address": "carol@example.com", "contexts": {"work": true}},
            "e2": {"address": "carol.home@example.org", "contexts": {"private": true}, "pref": 1}},
        "phones": {"p1": {"number": "+31 6 1234 5678", "features": {"mobile": true, "text": true}}},
        "organizations": {"o1": {"name": "Example BV", "units": [{"name": "R&D"}]}},
        "notes": {"n1": {"note": "Met at FOSDEM"}},
        "media": {"m1": {"kind": "photo", "blobId": "blob1", "mediaType": "image/png"},
                  "logo": {"kind": "logo", "uri": "https://example.com/l.png"}},
        "nicknames": {"k1": {"name": "CJ"}}
    }""",
    )

    @Test
    fun cardsBecomeContacts() {
        val c = contactFromCard(carol())
        assertEquals("b", c.id)
        assertEquals(listOf("b"), c.addressBookIds)
        assertEquals("Carol Jones", c.displayName)
        assertEquals("Carol" to "Jones", c.given to c.surname)
        // Preferred address first.
        assertEquals(listOf("carol.home@example.org", "carol@example.com"), c.addresses())
        assertEquals(Label.HOME, c.emails[0].label)
        assertEquals(Label.WORK, c.emails[1].label)
        assertEquals(Label.MOBILE, c.phones[0].label)
        assertEquals("Example BV", c.organization)
        assertEquals("Met at FOSDEM", c.note)
        val photo = c.photo!!
        assertEquals("m1" to "blob1", photo.key to photo.blobId)
    }

    @Test
    fun namesFallBackSensibly() {
        assertEquals("x@y.z", contactFromCard(j("""{"id": "x", "emails": {"a": {"address": "x@y.z"}}}""")).displayName)
        assertEquals("ACME", contactFromCard(j("""{"id": "x", "organizations": {"a": {"name": "ACME"}}}""")).displayName)
        val c = contactFromCard(j("""{"id": "x", "name": {"full": "Prince"}}"""))
        assertEquals("Prince", c.displayName)
        assertEquals("prince", c.sortName())
    }

    @Test
    fun unchangedContactsMakeEmptyPatches() {
        assertTrue(patchFor(carol(), contactFromCard(carol())).isEmpty())
    }

    @Test
    fun editsPatchOnlyWhatChangedAndKeepOtherFields() {
        val c0 = contactFromCard(carol())
        val c = c0.copy(
            emails = c0.emails.mapIndexed { i, e -> if (i == 1) e.copy(value = "carol@new.example") else e }, // the work address (key e1)
            phones = listOf(c0.phones[0].copy(label = Label.WORK)),
            note = "  ",
        )
        val p = patchFor(carol(), c)
        assertEquals(listOf("emails", "notes", "phones"), p.keys.sorted())
        // Keys kept; the preferred (first) entry stays marked.
        assertEquals(num(1), p["emails"]["e2"]["pref"])
        assertEquals(str("carol@new.example"), p["emails"]["e1"]["address"])
        assertEquals(j("""{"work": true}"""), p["emails"]["e1"]["contexts"])
        // The phone keeps its other features, loses "mobile", gains the work context.
        assertEquals(j("""{"text": true}"""), p["phones"]["p1"]["features"])
        assertEquals(j("""{"work": true}"""), p["phones"]["p1"]["contexts"])
        assertEquals(JsonNull, p["notes"], "emptied note is removed")
    }

    @Test
    fun newEntriesGetFreeKeysAndRemovedOnesGo() {
        val c0 = contactFromCard(carol())
        val c = c0.copy(
            emails = c0.emails.drop(1) + ContactEntry(null, " new@example.com ", Label.OTHER),
            organization = "Other Corp",
        )
        val p = patchFor(carol(), c)
        val emails = p["emails"].asObj()!!
        assertEquals(2, emails.size)
        assertNull(emails["e2"], "removed")
        assertEquals(str("new@example.com"), emails["e3"]["address"], "e1/e2 taken")
        // Organization keeps its key and units.
        assertEquals(str("Other Corp"), p["organizations"]["o1"]["name"])
        assertEquals(str("R&D"), (p["organizations"]["o1"]["units"] as kotlinx.serialization.json.JsonArray)[0]["name"])
    }

    @Test
    fun nameAndPhotoChanges() {
        var c = contactFromCard(carol()).copy(surname = "Smith", newPhoto = "data:image/jpeg;base64,AAAA")
        var p = patchFor(carol(), c)
        assertEquals(str("Carol Smith"), p["name"]["full"])
        assertEquals(JsonNull, p["media/m1"], "old photo removed")
        assertEquals(str("image/jpeg"), p["media/p1"]["mediaType"])
        assertNull(p["media/logo"], "the logo stays")

        c = c.copy(newPhoto = "")
        p = patchFor(carol(), c)
        assertEquals(JsonNull, p["media/m1"])
        assertTrue(p.keys.all { it != "media/p1" })

        // A card without media gets the whole map.
        val bare = contactFromCard(j("""{"id": "x"}""")).copy(newPhoto = "data:image/png;base64,AA")
        p = patchFor(j("""{"id": "x"}"""), bare)
        assertEquals(str("photo"), p["media"]["p1"]["kind"])
    }

    @Test
    fun newCards() {
        val c = Contact(
            given = " Dave ",
            emails = listOf(
                ContactEntry(null, "dave@example.com", Label.WORK),
                ContactEntry(null, "", Label.HOME),
            ),
            phones = listOf(ContactEntry(null, "123", Label.MOBILE)),
        )
        val card = cardForNew(c, "book1")
        assertEquals(j("""{"book1": true}"""), card["addressBookIds"])
        assertEquals(str("Dave"), card["name"]["full"])
        assertEquals(j("""{"e1": {"address": "dave@example.com", "contexts": {"work": true}}}"""), card["emails"])
        assertEquals(j("""{"mobile": true}"""), card["phones"]["p1"]["features"])
        assertTrue(card["notes"] == null && card["media"] == null)
        // Round trip.
        val back = contactFromCard(card)
        assertEquals("Dave", back.displayName)
        assertEquals(Label.WORK, back.emails[0].label)
    }

    @Test
    fun addressBooks() {
        val b = addressBookFromJson(
            j("""{"id": "b", "name": "Personal", "isDefault": true, "sortOrder": 2, "myRights": {"mayWrite": false}}"""),
        )
        assertEquals(AddressBook("b", "Personal", isDefault = true, sortOrder = 2, mayWrite = false), b)
    }

    // --- groups ---------------------------------------------------------------------

    private fun team() = jo(
        """{"@type": "Card", "version": "1.0", "kind": "group", "id": "g", "uid": "urn:uuid:g",
        "addressBookIds": {"b": true},
        "name": {"full": "Team", "x-other": 1},
        "members": {"urn:uuid:1": true, "urn:uuid:2": true},
        "keywords": {"keep": true}}""",
    )

    @Test
    fun groupCardsBecomeGroups() {
        val g = contactFromCard(team())
        assertTrue(g.isGroup)
        assertEquals("Team", g.displayName)
        assertEquals("urn:uuid:g", g.uid)
        assertEquals(listOf("urn:uuid:1", "urn:uuid:2"), g.members)
        val c = contactFromCard(carol())
        assertFalse(c.isGroup)
        assertEquals("urn:uuid:1", c.uid)
    }

    @Test
    fun groupEditsPatchOnlyNamesAndChangedMembers() {
        val g0 = contactFromCard(team())
        val g = g0.copy(displayName = " Team 2 ", members = g0.members.filter { it != "urn:uuid:1" } + "urn:uuid:3")
        assertEquals(
            j("""{"name/full": "Team 2", "members/urn:uuid:1": null, "members/urn:uuid:3": true}"""),
            patchFor(team(), g),
        )
        // Unchanged: nothing to send (order doesn't matter).
        val same = g0.copy(members = g0.members.reversed())
        assertTrue(patchFor(team(), same).isEmpty())
    }

    @Test
    fun aGroupWithoutMembersGetsTheWholeMap() {
        val card = team().remove("members")
        val g = contactFromCard(card).copy(members = listOf("urn:uuid:9"))
        assertEquals(j("""{"members": {"urn:uuid:9": true}}"""), patchFor(card, g))
        // Uids that can't be a patch path also get the whole map.
        val g2 = contactFromCard(team()).let { it.copy(members = it.members + "odd/uid") }
        val patch = patchFor(team(), g2)
        assertEquals(JsonPrimitive(true), patch["members"]["odd/uid"])
        assertEquals(JsonPrimitive(true), patch["members"]["urn:uuid:1"])
    }

    @Test
    fun newGroupsAreGroupCards() {
        val g = Contact(displayName = "Book club", isGroup = true, uid = "urn:uuid:new", members = listOf("urn:uuid:1"))
        val card = cardForNew(g, "b")
        assertEquals(str("group"), card["kind"])
        assertEquals(str("urn:uuid:new"), card["uid"])
        assertEquals(j("""{"full": "Book club"}"""), card["name"])
        assertEquals(j("""{"urn:uuid:1": true}"""), card["members"])
        assertNull(card["emails"])
        assertEquals("Book club", g.cleaned().displayName)
    }

    @Test
    fun newUidsLookLikeUuidsAndDiffer() {
        val a = newUid()
        val b = newUid()
        assertNotEquals(a, b)
        assertTrue(a.startsWith("urn:uuid:"))
        val hex = a.substring("urn:uuid:".length)
        assertEquals(36, hex.length)
        assertEquals("4", hex.substring(14, 15))
    }

    // --- import -----------------------------------------------------------------------

    @Test
    fun importedVcard3PreferencesBecomePref() {
        // What Stalwart's ContactCard/parse made of a vCard 3.0 EMAIL;TYPE=INTERNET,WORK,PREF.
        val card = j(
            """{"id": "x", "emails": {
            "k1": {"address": "a@b.c", "contexts": {"internet": true, "work": true, "pref": true}},
            "k2": {"address": "d@e.f", "contexts": {"internet": true}}}}""",
        )
        assertEquals(
            j(
                """{"emails": {
                "k1": {"address": "a@b.c", "contexts": {"work": true}, "pref": 1},
                "k2": {"address": "d@e.f"}}}""",
            ),
            normalizeImported(card),
        )
    }

    @Test
    fun mergingAddsWhatIsNewAndRemovesNothing() {
        val existing = carol()
        val imported = j(
            """{"@type": "Card", "uid": "other",
            "name": {"full": "Carol Jones-Smith"},
            "emails": {"e1": {"address": "CAROL@example.com"}, "k2": {"address": "new@example.com", "pref": 1}},
            "phones": {"p1": {"number": "+31612345678"}},
            "anniversaries": {"k1": {"kind": "birth", "date": {"year": 1980}}},
            "media": {"k1": {"kind": "photo", "uri": "data:image/png;base64,AA"}},
            "keywords": {"vip": true}}""",
        )
        assertEquals(
            j(
                """{
                "name": {"full": "Carol Jones-Smith"},
                "emails/k2": {"address": "new@example.com"},
                "anniversaries": {"k1": {"kind": "birth", "date": {"year": 1980}}},
                "keywords": {"vip": true}
            }""",
            ),
            mergePatch(existing, imported),
        )
        // A clashing key gets a new one.
        assertEquals(
            j("""{"notes/n1-2": {"note": "Second note"}}"""),
            mergePatch(existing, j("""{"notes": {"n1": {"note": "Second note"}}}""")),
        )
    }

    @Test
    fun birthdaysReadAndPatch() {
        assertEquals(Birthday(1990, 5, 12), parseBirthday("1990-05-12"))
        assertEquals(Birthday(null, 2, 29), parseBirthday("--02-29"))
        assertNull(parseBirthday("2023-02-29"))
        assertEquals(Birthday(2024, 2, 29), parseBirthday("2024-02-29"))
        assertNull(parseBirthday("1990-13-01"))
        val card = j(
            """{"id": "c1", "anniversaries": {
            "w": {"@type": "Anniversary", "kind": "wedding", "date": {"@type": "PartialDate", "year": 2010, "month": 6, "day": 1}},
            "x": {"@type": "Anniversary", "kind": "birth", "date": {"@type": "PartialDate", "month": 3, "day": 7}}}}""",
        )
        var c = contactFromCard(card)
        assertEquals("--03-07", c.birthday)
        c = c.copy(birthday = "1985-03-07")
        val patch = patchFor(card, c)
        assertEquals(num(1985), patch["anniversaries/x"]["date"]["year"])
        assertEquals(1, patch.size)
        c = c.copy(birthday = "")
        assertEquals(JsonNull, patchFor(card, c)["anniversaries/x"])
        // No anniversaries yet: the whole map; Timestamp dates are read too.
        val plain = j("""{"id": "c2"}""")
        val d = contactFromCard(plain).copy(birthday = "2001-12-24")
        assertEquals(num(12), patchFor(plain, d)["anniversaries"]["b1"]["date"]["month"])
        val ts = j("""{"anniversaries": {"b": {"kind": "birth", "date": {"@type": "Timestamp", "utc": "1970-01-02T00:00:00Z"}}}}""")
        assertEquals("1970-01-02", contactFromCard(ts).birthday)
    }

    @Test
    fun titlesReadAndPatch() {
        val card = j(
            """{"id": "c1", "titles": {
            "r": {"@type": "Title", "kind": "role", "name": "Project lead"},
            "j": {"@type": "Title", "kind": "title", "name": "Engineer"}}}""",
        )
        var c = contactFromCard(card)
        assertEquals("Engineer", c.title)
        c = c.copy(title = "Senior engineer")
        val patch = patchFor(card, c)
        assertEquals(1, patch.size)
        assertEquals(str("Senior engineer"), patch["titles/j/name"])
        c = c.copy(title = "")
        assertEquals(JsonNull, patchFor(card, c)["titles/j"])
        // Only a role: a new title beside it; nothing at all: the whole map.
        val role = j("""{"id": "c2", "titles": {"t1": {"kind": "role", "name": "Chair"}}}""")
        var d = contactFromCard(role)
        assertEquals("", d.title)
        d = d.copy(title = "CEO")
        assertEquals(str("CEO"), patchFor(role, d)["titles/t2"]["name"])
        val plain = j("""{"id": "c3"}""")
        val e = contactFromCard(plain).copy(title = "CEO")
        assertEquals(str("title"), patchFor(plain, e)["titles"]["t1"]["kind"])
        assertEquals(str("CEO"), cardForNew(e, "ab")["titles"]["t1"]["name"])
    }
}
