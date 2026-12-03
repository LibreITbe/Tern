package dev.tern.core.settings

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

private fun parse(json: String): Settings = SettingsJson.decodeFromString(Settings.serializer(), json)

class SettingsTest {
    @Test
    fun swipeActionsDefaultAndChecked() {
        val s = parse("{}")
        assertEquals("archive" to "snooze", s.swipeLeft to s.swipeRight)
        val n = parse("""{"swipeLeft":"read","swipeRight":"rm -rf"}""").normalized()
        assertEquals("read" to "snooze", n.swipeLeft to n.swipeRight)
    }

    @Test
    fun videoServers() {
        assertEquals("https://meet.libreit.be", videoServer("meet.libreit.be"))
        assertEquals("https://meet.libreit.be", videoServer(" https://Meet.LibreIT.be/ "))
        assertEquals("https://example.org/jitsi", videoServer("https://example.org/jitsi/"))
        assertEquals("https://example.org:8443", videoServer("https://example.org:8443"))
        for (bad in listOf(
            "", "http://meet.example.org", "https://u:p@meet.example.org", "https://meet.example.org/?x=1",
            "javascript:alert(1)", "localhost",
        )) {
            assertEquals(DEFAULT_VIDEO_SERVER, videoServer(bad), bad)
        }
        assertEquals(DEFAULT_VIDEO_SERVER, parse("{}").videoServer)
    }

    @Test
    fun missingFieldsTakeDefaults() {
        val s = parse("""{"theme":"dark"}""")
        assertEquals(Theme.DARK, s.theme)
        assertEquals(1, s.previewLines)
        assertTrue(s.includeQuote && s.unifiedViews)
        assertFalse(s.gravatar, "Gravatar is opt-in")
        assertTrue(s.splitInbox, "the inbox is split by default")
        assertTrue(s.notifyNewMail, "new-mail notifications are on by default")
        assertFalse(s.closeToTray, "closing the window quits by default")
        assertEquals(defaultTitleBar(), s.titleBar)
        assertEquals(defaultTitleBar(), Settings(titleBar = "fancy").normalized().titleBar)
        assertTrue(s.syncSettings, "settings sync is on by default")
        assertEquals("right", s.readingPane)
        assertFalse(s.tourSeen)
        assertTrue(s.checkUpdates, "update checks are on by default")
        assertEquals(5, s.labels.size)
    }

    @Test
    fun layoutAndBackdropAreChecked() {
        var s = Settings(readingPane = "left", readingSplit = 95, auroraBackdrop = "url(x)").normalized()
        assertEquals(Triple("right", 80, ""), Triple(s.readingPane, s.readingSplit, s.auroraBackdrop))
        s = Settings(readingPane = "off", auroraBackdrop = "deepSea").normalized()
        assertEquals(Triple("off", 0, "deepSea"), Triple(s.readingPane, s.readingSplit, s.auroraBackdrop))
    }

    @Test
    fun textSizeAndLanguageAreKeptInRange() {
        var s = Settings(textScale = 400, language = "fr").normalized()
        assertEquals(150 to "system", s.textScale to s.language)
        s = Settings(textScale = 10, language = "nl").normalized()
        assertEquals(80 to "nl", s.textScale to s.language)
    }

    @Test
    fun unknownStylesFallBackToGlass() {
        val style = { x: String -> Settings(style = x).normalized().style }
        assertEquals("minimal" to "glass", style("minimal") to style("neon"))
        assertEquals("glass", parse("""{"theme":"dark"}""").style, "settings saved before themes get the default")
    }

    @Test
    fun sidebarWidthIsDefaultOrInRange() {
        val width = { w: Int -> Settings(sidebarWidth = w).normalized().sidebarWidth }
        assertEquals(listOf(0, 180, 300, 480), listOf(width(0), width(50), width(300), width(2000)))
    }

    @Test
    fun normalizingClampsAndRejectsBadColours() {
        val s = Settings(previewLines = 9, markReadDelay = 0, accent = "red; background:url(x)").normalized()
        assertEquals(2 to 1, s.previewLines to s.markReadDelay)
        assertEquals(ACCENTS[0], s.accent)
        assertEquals("#ABCdef", Settings(accent = "#ABCdef").normalized().accent)
        assertEquals("auto", Settings(accent = "auto").normalized().accent)
    }

    @Test
    fun timesListsAndNestedValuesAreCleaned() {
        val s = Settings(
            deliveryTimes = listOf(" 9:5 ", "13:00", "25:00", "09:05"),
            quietFrom = "nope",
            briefing = "7:30",
            vips = listOf(" Ann@X.org ", "no-at", "ann@x.org"),
            worldClocks = listOf("Europe/Brussels", "<script>", "America/New_York"),
            savedSearches = listOf(SavedSearch(" Bills ", " is:unread "), SavedSearch("", "x")),
            invoices = InvoiceCollector(folder = "../.hidden", forwardTo = "Acc <acc@books.example>"),
            labels = defaultLabels() + LabelDef("\$seen", "Seen", "#000000") + LabelDef("Work2", "W", "#123"),
        ).normalized()
        assertEquals(listOf("09:05", "13:00"), s.deliveryTimes)
        assertEquals("22:00", s.quietFrom)
        assertEquals("07:30", s.briefing)
        assertEquals(listOf("ann@x.org"), s.vips)
        assertEquals(listOf("Europe/Brussels", "America/New_York"), s.worldClocks)
        assertEquals(listOf(SavedSearch("Bills", "is:unread")), s.savedSearches)
        assertEquals(DEFAULT_INVOICE_FOLDER, s.invoices.folder, "a hidden name falls back")
        assertEquals("acc@books.example", s.invoices.forwardTo)
        assertEquals(5, s.labels.size)
    }

    @Test
    fun spacesAndKeepInTouch() {
        assertEquals("libreit.be", cleanDomain(" @LibreIT.be "))
        assertEquals("example.co.uk", cleanDomain("https://www.example.co.uk/contact"))
        assertEquals("acme.com", cleanDomain("info@acme.com"))
        assertNull(cleanDomain("localhost"))
        assertNull(cleanDomain("bad domain.com"))
        assertNull(cleanDomain("a..b"))
        val space = Space(id = "x", name = "Acme", domains = listOf("acme.com"), addresses = listOf("jan.peeters@gmail.com"))
        assertTrue(space.matches("Bob@ACME.com") && space.matches("ops@mail.acme.com") && space.matches("jan.peeters@gmail.com"))
        assertFalse(space.matches("someone@gmail.com") || space.matches("x@notacme.com") || space.matches("x@acme.com.evil.org"))
        assertEquals(1, normalizeSpaces(listOf(space, space, Space(id = "y", name = "Nothing"))).size)
        val kit = normalizeKeepInTouch(
            listOf(KeepInTouch(" Ann@X.org ", "  ", 30), KeepInTouch("ann@x.org", "Ann", 7), KeepInTouch("b@x.org", null, 0)),
        )
        assertEquals(listOf(KeepInTouch("ann@x.org", null, 30)), kit)
    }

    @Test
    fun jsonNamesMatchTheDesktopApp() {
        val json = Settings().toJson()
        for (key in listOf("previewLines", "markReadDelay", "defaultIdentity", "undoSendSecs", "aiAccounts", "syncAccount", "tourSeen")) {
            assertTrue(json.containsKey(key), key)
        }
        assertEquals(JsonPrimitive("system"), json["theme"])
        assertEquals(JsonPrimitive("immediately"), json["markRead"])
    }
}

class SettingsSyncTest {
    private fun meta(device: String, updated: Long, dirty: Boolean) = SyncMeta(device = device, updated = updated, dirty = dirty)

    @Test
    fun aDeviceWithItsOwnLookKeepsItAndPassesTheSharedOneOn() {
        val windows = Settings(style = "aurora", theme = Theme.DARK, undoSendSecs = 20)
        val shared = SettingsFile.of(windows, meta("win", 10, false))
        // The phone keeps Business but takes the other preferences.
        val phone = Settings(style = "business", threaded = false, ownLook = true, notifyNewMail = false, ownNotifications = true)
        val step = syncStep(phone, meta("phone", 5, false), shared)
        val next = (step as? SyncStep.Apply)?.settings ?: fail("the newer file applies")
        assertEquals("business", next.style)
        assertFalse(next.threaded, "\"Show mail as\" stays as set on the phone")
        assertFalse(next.notifyNewMail, "so do its notifications")
        assertEquals(phone.theme, next.theme)
        assertEquals(20, next.undoSendSecs)
        // Its part has no look, and a later upload writes the shared look back.
        assertFalse(next.syncedPart().containsKey("style"))
        val phoneMeta = meta("phone", 20, true).copy(sharedLook = lookPart(shared.settings))
        val upload = SettingsFile.of(next, phoneMeta)
        assertEquals(JsonPrimitive("aurora"), upload.settings["style"])
        assertEquals(JsonPrimitive(true), upload.settings["threaded"])
        assertEquals(JsonPrimitive(true), upload.settings["notifyNewMail"])
        // In step: the look on the server is not a reason to upload again.
        val base = SettingsFile.of(next, meta("win", 20, false))
        val inStep = base.copy(settings = JsonObject(base.settings + lookPart(shared.settings)))
        assertEquals(SyncStep.Nothing, syncStep(next, meta("phone", 20, false), inStep))
    }

    @Test
    fun onlyDeviceIndependentPreferencesTravel() {
        val s = Settings(
            sidebarWidth = 300, closeToTray = true, readingSplit = 40, auroraBackdrop = "sunset",
            tourSeen = true, syncAccount = "a@b",
        )
        val part = s.syncedPart()
        for (deviceOnly in listOf("sidebarWidth", "closeToTray", "readingSplit", "auroraBackdrop", "tourSeen", "syncSettings", "syncAccount")) {
            assertFalse(part.containsKey(deviceOnly), deviceOnly)
        }
        assertTrue(part.containsKey("theme") && part.containsKey("undoSendSecs") && part.containsKey("readingPane"))
        assertEquals(SYNCED.size, part.size, "every synced key is a real field")
    }

    @Test
    fun applyingKeepsDeviceFieldsAndSkipsBadValues() {
        val local = Settings(sidebarWidth = 300, auroraBackdrop = "image")
        val remote = Settings(theme = Theme.DARK, accent = "#e11d48", sidebarWidth = 200).syncedPart().toMutableMap()
        remote["previewLines"] = JsonPrimitive("lots")
        remote["sidebarWidth"] = JsonPrimitive(222)
        remote["futureThing"] = JsonPrimitive(true)
        remote["textScale"] = JsonPrimitive(900)
        val next = local.withSynced(JsonObject(remote))
        assertEquals(Theme.DARK, next.theme)
        assertEquals("#e11d48", next.accent)
        assertEquals(300, next.sidebarWidth, "device field kept")
        assertEquals("image", next.auroraBackdrop)
        assertEquals(1, next.previewLines, "unreadable value keeps ours")
        assertEquals(150, next.textScale, "values are normalized")
    }

    @Test
    fun newerFileWinsAndOwnWritesAreIgnored() {
        val local = Settings()
        val theirs = Settings(theme = Theme.LIGHT)
        val file = SettingsFile.of(theirs, meta("other", 2000, false))
        // A new device (never synced) takes the server's preferences.
        assertEquals(SyncStep.Apply(theirs), syncStep(local, meta("me", 0, false), file))
        // Ours changed later: ours wins and is uploaded.
        assertEquals(SyncStep.Upload, syncStep(local, meta("me", 3000, true), file))
        // Our own write coming back.
        val mine = SettingsFile.of(local, meta("me", 3000, false))
        assertEquals(SyncStep.Nothing, syncStep(local, meta("me", 3000, false), mine))
        // No file yet: create it.
        assertEquals(SyncStep.Upload, syncStep(local, meta("me", 0, false), null))
        // Newer but the same preferences: nothing to change.
        val same = SettingsFile.of(local, meta("other", 9000, false))
        assertEquals(SyncStep.Nothing, syncStep(local, meta("me", 3000, false), same))
    }

    @Test
    fun fileRoundTripsAndRejectsOthers() {
        val f = SettingsFile.of(Settings(), meta("me", 5, false))
        assertEquals(f, SettingsFile.parse(f.toBytes()))
        assertNull(SettingsFile.parse("{\"something\":1}".toByteArray()))
        assertNull(SettingsFile.parse("not json".toByteArray()))
    }
}
