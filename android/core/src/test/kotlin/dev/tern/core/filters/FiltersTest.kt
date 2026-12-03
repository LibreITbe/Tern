package dev.tern.core.filters

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FiltersTest {
    private fun cond(field: Field, op: Op, value: String) = Condition(field, op, value)

    private fun invoices() = Rule(
        name = "Invoices",
        conditions = listOf(cond(Field.SUBJECT, Op.CONTAINS, "invoice")),
        actions = listOf(Action.Stop, Action.Move("m42", "Projects"), Action.MarkRead),
    )

    private fun assertContains(s: String, part: String) = assertTrue(s.contains(part), s)

    @Test
    fun aRuleBecomesSieveInASafeOrder() {
        val s = sieveScript(Filters(rules = listOf(invoices())), emptyList())
        assertTrue(s.startsWith("# tern-filters: {"), s)
        assertContains(s, """require ["fileinto", "imap4flags", "mailboxid"];""")
        assertContains(
            s,
            "# Invoices\nif header :contains \"subject\" \"invoice\" {\n    addflag \"\\\\Seen\";\n    fileinto :mailboxid \"m42\" \"Projects\";\n    stop;\n}",
        )
    }

    @Test
    fun conditionsAndActions() {
        val rule = Rule(
            name = "Boss",
            any = true,
            conditions = listOf(
                cond(Field.FROM, Op.IS, "boss@work.example"),
                cond(Field.TO, Op.NOT_CONTAINS, "list"),
                cond(Field.BODY, Op.CONTAINS, "urgent"),
                cond(Field.SUBJECT, Op.IS_NOT, "x"),
                cond(Field.SUBJECT, Op.CONTAINS, "   "), // empty: ignored
            ),
            actions = listOf(Action.Forward("me@home.example", true), Action.Flag, Action.Delete),
        )
        val s = sieveScript(Filters(rules = listOf(rule)), emptyList())
        assertContains(s, """require ["body", "copy", "fileinto", "imap4flags", "special-use"];""")
        assertContains(
            s,
            """if anyof(address :all :is "from" "boss@work.example", not header :contains ["to", "cc"] "list", body :text :contains "urgent", not header :is "subject" "x") {""",
        )
        val flag = s.indexOf("addflag")
        val fwd = s.indexOf("redirect :copy \"me@home.example\";")
        val trash = s.indexOf("fileinto :specialuse \"\\\\Trash\" \"Trash\";")
        assertTrue(flag in 0 until fwd && fwd < trash)
    }

    @Test
    fun stringsAreEscaped() {
        val rule = Rule(
            name = "Evil\n}\nkeep;",
            conditions = listOf(cond(Field.SUBJECT, Op.CONTAINS, """a "quote" \ back""")),
            actions = listOf(Action.Flag),
        )
        val s = sieveScript(Filters(rules = listOf(rule)), emptyList())
        assertContains(s, """"a \"quote\" \\ back"""")
        // The name is a comment on one line: it can't inject commands.
        assertContains(s, "# Evil } keep;\n")
        assertFalse(s.contains("\nkeep;"), s)
    }

    @Test
    fun disabledAndIncompleteRulesAreLeftOut() {
        val off = invoices().copy(enabled = false)
        val empty = Rule(name = "Nothing")
        val f = Filters(rules = listOf(off, empty))
        assertFalse(f.needsScript())
        val s = sieveScript(f, emptyList())
        assertFalse(s.contains("if "), s)
        assertFalse(s.contains("require"), s)
        // But they are kept (in the JSON) for editing.
        assertEquals(f, filtersFromScript(s))
    }

    @Test
    fun outOfOfficeComesFirstAndSkipsRobots() {
        val f = Filters(
            rules = listOf(invoices()),
            vacation = Vacation(
                enabled = true,
                fromDate = "2026-12-20",
                toDate = "2027-01-04",
                subject = "Away",
                text = "Back on the 5th.\nRegards",
            ),
        )
        val s = sieveScript(f, listOf("alice@example.com"))
        assertTrue(s.contains("\"date\"") && s.contains("\"relational\"") && s.contains("\"vacation\""), s)
        assertTrue(s.indexOf("vacation :days 3") < s.indexOf("# Invoices"), "replies even to filed mail")
        assertContains(s, """currentdate :value "ge" "date" "2026-12-20"""")
        assertContains(s, """currentdate :value "le" "date" "2027-01-04"""")
        assertContains(s, """not exists ["list-id", "list-unsubscribe", "auto-submitted"]""")
        assertContains(s, ":subject \"Away\" :addresses [\"alice@example.com\"] \"Back on the 5th.\nRegards\";")
    }

    @Test
    fun extraSieveIsAppendedWithItsRequiresFirst() {
        val f = Filters(
            rules = listOf(invoices()),
            extra = "require \"reject\";\nif size :over 10M { reject \"too big\"; }",
        )
        assertTrue(f.needsScript())
        val s = sieveScript(f, emptyList())
        assertTrue(s.indexOf("require \"reject\";") < s.indexOf("# Invoices"))
        assertTrue(s.trimEnd().endsWith("if size :over 10M { reject \"too big\"; }"), s)
    }

    @Test
    fun roundTripAndForeignScripts() {
        val f = Filters(rules = listOf(invoices()), extra = "# hi")
        assertEquals(f, filtersFromScript(sieveScript(f, emptyList())))
        assertNull(filtersFromScript("require \"fileinto\";\nkeep;"))
    }

    @Test
    fun jsonMatchesTheDesktopApp() {
        // The first line as the Rust (serde) version writes it.
        val f = Filters(rules = listOf(invoices()))
        val line = sieveScript(f, emptyList()).lines().first()
        assertEquals(
            "# tern-filters: {\"rules\":[{\"name\":\"Invoices\",\"enabled\":true,\"any\":false," +
                "\"conditions\":[{\"field\":\"subject\",\"op\":\"contains\",\"value\":\"invoice\"}]," +
                "\"actions\":[{\"type\":\"stop\"},{\"type\":\"move\",\"mailboxId\":\"m42\",\"mailboxName\":\"Projects\"},{\"type\":\"markRead\"}]}]," +
                "\"vacation\":{\"enabled\":false,\"fromDate\":null,\"toDate\":null,\"subject\":\"\",\"text\":\"\"}," +
                "\"extra\":\"\",\"screener\":{\"enabled\":false,\"allowed\":[],\"blocked\":[],\"mailboxId\":\"\",\"mailboxName\":\"\"}," +
                "\"masked\":[]}",
            line,
        )
    }

    @Test
    fun validation() {
        assertNull(validate(Filters(rules = listOf(invoices()))))
        val noCond = invoices().copy(conditions = emptyList())
        assertEquals("Invoices: add a condition", validate(Filters(rules = listOf(noCond))))
        val badForward = invoices().copy(name = "", actions = listOf(Action.Forward("nope", true)))
        assertTrue(validate(Filters(rules = listOf(badForward)))!!.startsWith("Rule 1:"))
        var v = Filters(vacation = Vacation(enabled = true))
        assertNotNull(validate(v), "needs a text")
        v = v.copy(vacation = v.vacation.copy(text = "away", fromDate = "2026-1-5"))
        assertNotNull(validate(v), "padded dates only")
        v = v.copy(vacation = v.vacation.copy(fromDate = "2026-02-01", toDate = "2026-01-01"))
        assertNotNull(validate(v), "order")
        v = v.copy(vacation = v.vacation.copy(toDate = "2026-02-03"))
        assertNull(validate(v))
    }

    private fun screenerOn() = Screener(
        enabled = true,
        allowed = listOf("Ann@Example.com", "friends.example"),
        blocked = listOf("spam@bad.example", "@worse.example"),
        mailboxId = "scr1",
        mailboxName = "Screener",
    )

    @Test
    fun screenerBlocksFirstThenScreensLast() {
        val f = Filters(
            rules = listOf(invoices()),
            vacation = Vacation(enabled = true, text = "away"),
            screener = screenerOn(),
            extra = "# by hand",
        )
        assertTrue(f.needsScript())
        val s = sieveScriptWith(f, listOf("me@mine.example"), listOf("bob@contacts.example"))
        assertContains(s, "\"variables\"")
        val blocked = s.indexOf("# Blocked senders")
        val vacation = s.indexOf("# Out of office")
        val rule = s.indexOf("# Invoices")
        val screen = s.indexOf("# Screener")
        val extra = s.indexOf("\n# by hand")
        assertTrue(blocked in 0 until vacation && vacation < rule && rule < screen && screen < extra)
        assertContains(
            s,
            "if anyof(address :all :is \"from\" [\"spam@bad.example\"], address :domain :is \"from\" [\"worse.example\"]) {\n    addflag \"\\\\Seen\";\n    fileinto :specialuse \"\\\\Trash\" \"Trash\";\n    stop;\n}",
        )
        // A rule that files marks the mail, so the screener leaves it alone.
        assertContains(s, "fileinto :mailboxid \"m42\" \"Projects\";\n    set \"tern_filed\" \"1\";\n    stop;")
        assertContains(
            s,
            "if allof(string :is \"\${tern_filed}\" \"\", not header :is \"x-spam-status\" \"Yes\", not header :contains \"x-spam-score\" \"spam,\", not anyof(address :all :is \"from\" [\"ann@example.com\", \"me@mine.example\", \"bob@contacts.example\"], address :domain :is \"from\" [\"friends.example\"])) {\n    fileinto :mailboxid \"scr1\" \"Screener\";\n    stop;\n}",
        )
        // Known people aren't stored: the JSON holds only the user's lists.
        assertFalse(s.lines().first().contains("bob@contacts.example"))
        assertEquals(f, filtersFromScript(s))
    }

    @Test
    fun screenerOffKeepsBlockingAndRulesUntouched() {
        val f = Filters(rules = listOf(invoices()), screener = screenerOn().copy(enabled = false))
        val s = sieveScriptWith(f, emptyList(), listOf("bob@contacts.example"))
        assertContains(s, "# Blocked senders")
        assertTrue(!s.contains("# Screener") && !s.contains("tern_filed") && !s.contains("variables"))
        assertFalse(s.contains("bob@contacts.example"))
        // Off with nobody blocked: no script needed for it.
        val plain = Filters(screener = Screener(allowed = listOf("ann@example.com")))
        assertFalse(plain.needsScript())
        assertFalse(sieveScript(plain, emptyList()).contains("if "))
    }

    @Test
    fun screenerWithNobodyApprovedAndFlagOnlyRules() {
        val flagOnly = Rule(
            name = "Flag boss",
            conditions = listOf(cond(Field.FROM, Op.CONTAINS, "boss")),
            actions = listOf(Action.Flag),
        )
        val forwardAway = Rule(
            name = "Away",
            conditions = listOf(cond(Field.SUBJECT, Op.CONTAINS, "x")),
            actions = listOf(Action.Forward("a@b.example", false)),
        )
        val f = Filters(rules = listOf(flagOnly, forwardAway), screener = Screener(enabled = true, mailboxId = "scr1"))
        val s = sieveScript(f, emptyList())
        // Flagging alone doesn't file: the screener still applies (with the flag).
        assertContains(s, "# Flag boss\nif header :contains \"from\" \"boss\" {\n    addflag \"\\\\Flagged\";\n}")
        assertContains(s, "redirect \"a@b.example\";\n    set \"tern_filed\" \"1\";")
        // No list at all: no empty string list (invalid Sieve).
        assertFalse(s.substringAfter('\n').contains("[]"), s)
        assertContains(
            s,
            "if allof(string :is \"\${tern_filed}\" \"\", not header :is \"x-spam-status\" \"Yes\", not header :contains \"x-spam-score\" \"spam,\") {",
        )
        // Without a folder yet (not saved through the server), nothing is screened.
        val noBox = f.copy(screener = f.screener.copy(mailboxId = ""))
        assertFalse(sieveScript(noBox, emptyList()).contains("# Screener"))
    }

    @Test
    fun oldScriptsWithoutScreenerReadAsOff() {
        val old = """# tern-filters: {"rules":[],"vacation":{"enabled":false,"fromDate":null,"toDate":null,"subject":"","text":""},"extra":""}
keep;"""
        assertEquals(Screener(), filtersFromScript(old)!!.screener)
        val partial = """# tern-filters: {"screener":{"enabled":true,"blocked":["x@y.example"]}}"""
        val f = filtersFromScript(partial)!!
        assertTrue(f.screener.enabled && f.screener.allowed.isEmpty())
        assertEquals(listOf("x@y.example"), f.screener.blocked)
    }

    @Test
    fun senderEntriesAndDecisions() {
        assertEquals(SenderEntry.Address("ann@example.com"), senderEntry(" Ann@Example.COM "))
        assertEquals(SenderEntry.Domain("example.com"), senderEntry("@Example.com"))
        assertEquals(SenderEntry.Domain("example.com"), senderEntry("example.com"))
        for (bad in listOf("", "nodot", "a b@c.d", "\"x\"@y.z", "ex\"ample.com", ".com")) {
            assertNull(senderEntry(bad), bad)
        }
        var s = Screener().decide("Ann@example.com", false)
        assertEquals(listOf("ann@example.com"), s.blocked)
        s = s.decide("ann@EXAMPLE.com", true)
        assertTrue(s.blocked.isEmpty())
        assertEquals(listOf("ann@example.com"), s.allowed)
        val f = Filters(screener = Screener(allowed = listOf("nope")))
        assertEquals("Screener: not an address or domain: nope", validate(f))
    }

    @Test
    fun knownPeopleAreTrimmedToFit() {
        val f = Filters(screener = Screener(enabled = true, mailboxId = "scr1"))
        val known = (0 until 2000).map { "person$it@example.com" }
        val (full, all) = sieveScriptFitting(f, emptyList(), known, 1_000_000)
        assertEquals(2000, all)
        val (fits, n) = sieveScriptFitting(f, emptyList(), known, 20_000)
        assertTrue(fits.length <= 20_000 && n < 2000 && n > 500, "$n")
        assertTrue(full.length > 20_000)
        // The most relevant (first) ones stay.
        assertTrue(fits.contains("person0@example.com") && !fits.contains("person1999@"))
    }

    @Test
    fun aRuleFromAMessageMatchesTheSenderAddress() {
        val rule = senderRule("Mail from Bob", " Bob@Example.com ", Action.Move("m7", "Bob"))!!
        assertEquals(listOf(cond(Field.FROM, Op.IS, "bob@example.com")), rule.conditions)
        var f = Filters().addRuleOnce(rule)!!
        assertNull(f.addRuleOnce(rule), "not twice")
        assertEquals(1, f.rules.size)
        var s = sieveScript(f, emptyList())
        assertContains(
            s,
            "# Mail from Bob\nif address :all :is \"from\" \"bob@example.com\" {\n    fileinto :mailboxid \"m7\" \"Bob\";\n}",
        )
        val read = senderRule("r", "bob@example.com", Action.MarkRead)!!
        val delete = senderRule("d", "bob@example.com", Action.Delete)!!
        f = f.addRuleOnce(read)!!.addRuleOnce(delete)!!
        s = sieveScript(f, emptyList())
        assertContains(s, "if address :all :is \"from\" \"bob@example.com\" {\n    addflag \"\\\\Seen\";\n}")
        assertContains(s, "fileinto :specialuse \"\\\\Trash\" \"Trash\";")
        assertNull(validate(f))
        // Only one plain address, and only these actions.
        assertNull(senderRule("x", "a@b.example, c@d.example", Action.MarkRead))
        assertNull(senderRule("x", "@b.example", Action.MarkRead))
        assertNull(senderRule("x", "bob@example.com", Action.Stop))
    }
}

class MaskedTest {
    @Test
    fun tagsAndAddresses() {
        assertEquals("webshop-unicorn-k7x", tagFor("Webshop Ünïcorn!", "K7x"))
        assertEquals("ab", tagFor("  ", "ab"))
        assertEquals(24, tagFor("x".repeat(60), "").length)
        assertEquals("shop.2", maskedTag(" Shop.2 "))
        for (bad in listOf("", "a b", "a+b", ".a", "a..b", "ä", "x".repeat(41))) assertNull(maskedTag(bad), bad)
        assertEquals("matija+shop-k7x@libreit.be", maskedAddress("matija@libreit.be", "shop-k7x"))
        assertEquals("m+new@x.be", maskedAddress("m+old@x.be", "new"))
        assertEquals("shop", tagOf("Matija+Shop@LibreIT.be", "matija@libreit.be"))
        assertNull(tagOf("matija@libreit.be", "matija@libreit.be"))
        assertNull(tagOf("other+shop@libreit.be", "matija@libreit.be"))
        assertNull(tagOf("matija+@libreit.be", "matija@libreit.be"))
    }

    @Test
    fun switchedOffAddressesGoToTrash() {
        var f = Filters(masked = listOf(MaskedAddress("shop", "Shop", 1, false)))
        assertFalse(f.needsScript(), "only switched-off ones need a script")
        assertFalse(sieveScript(f, emptyList()).contains("envelope"))
        f = f.copy(masked = f.masked + MaskedAddress(tag = "news-ab1", blocked = true))
        assertTrue(f.needsScript())
        val s = sieveScript(f, emptyList())
        assertTrue(s.contains("\"envelope\"") && s.contains("\"subaddress\""), s)
        assertTrue(s.contains("if envelope :detail :is \"to\" [\"news-ab1\"] {"), s)
        // Back from the stored JSON.
        assertEquals(f, filtersFromScript(s))
        assertNull(validate(f))
        f = f.copy(masked = f.masked + MaskedAddress(tag = "SHOP"))
        assertNotNull(validate(f), "same tag twice")
    }
}
