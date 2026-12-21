package dev.tern.core.settings

import dev.tern.core.filters.takeChars
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Port of `tern_core::settings`: app preferences (per device, not per account).
 * Same JSON names (camelCase), defaults and [Settings.normalized] as the desktop
 * app, so the synced part (`.tern/settings.json`) is read the same everywhere.
 */

/** Settings JSON: missing fields take defaults, absent values are written as `null`. */
val SettingsJson: Json = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}

@Serializable
enum class Theme { @SerialName("system") SYSTEM, @SerialName("light") LIGHT, @SerialName("dark") DARK }

@Serializable
enum class Density { @SerialName("comfortable") COMFORTABLE, @SerialName("compact") COMPACT }

@Serializable
enum class MarkRead {
    @SerialName("immediately") IMMEDIATELY,
    /** After the conversation stayed open for `markReadDelay` seconds. */
    @SerialName("afterDelay") AFTER_DELAY,
    @SerialName("manually") MANUALLY,
}

@Serializable
enum class ReplyPosition {
    /** Write above the quoted message (top-posting), the common default. */
    @SerialName("above") ABOVE,
    @SerialName("below") BELOW,
}

@Serializable
enum class ReceiptPolicy { @SerialName("ask") ASK, @SerialName("always") ALWAYS, @SerialName("never") NEVER }

/** Accent colours offered in Settings (CSS hex). */
val ACCENTS = listOf("#4f46e5", "#2563eb", "#0d9488", "#16a34a", "#e11d48", "#d97706", "#475569")

/** A search kept as a smart folder (sidebar "Saved searches"). */
@Serializable
data class SavedSearch(
    val name: String,
    /** The search box text (`parse_search` syntax). */
    val query: String,
    /** Search all accounts (null) or only this account. */
    val account: String? = null,
)

/**
 * The title bar a new device starts with. The desktop app picks "integrated" on
 * Windows; everywhere else (Linux, Android) it is the system's.
 */
fun defaultTitleBar(): String = "system"

/** What a sideways swipe on a message row can do ("later" is Reply later). */
val SWIPE_ACTIONS = listOf("archive", "delete", "read", "flag", "snooze", "later", "none")

/** The public Jitsi Meet server: the default until an own one is set. */
const val DEFAULT_VIDEO_SERVER = "https://meet.jit.si"

@Serializable
data class Settings(
    val theme: Theme = Theme.SYSTEM,
    val accent: String = ACCENTS[0],
    val density: Density = Density.COMFORTABLE,
    /** Lines of preview text per message row (0–2). */
    val previewLines: Int = 1,
    val markRead: MarkRead = MarkRead.IMMEDIATELY,
    val markReadDelay: Int = 3,
    /** Address to send from by default, as `account key|identity id` (null: the first of the account). */
    val defaultIdentity: String? = null,
    val replyPosition: ReplyPosition = ReplyPosition.ABOVE,
    val includeQuote: Boolean = true,
    /** Underline spelling mistakes while writing. */
    val spellCheck: Boolean = true,
    /** "All inboxes", "Unread" and "Flagged" on top of the sidebar (with several accounts). */
    val unifiedViews: Boolean = true,
    /** Seconds a sent message is held so it can be undone (0 = off). */
    val undoSendSecs: Int = 10,
    /** What to do when a sender asks for a read receipt. */
    val readReceipts: ReceiptPolicy = ReceiptPolicy.ASK,
    /** Lists show conversations (true) or every message on its own. */
    val threaded: Boolean = true,
    /** The agenda panel on the right of Mail. */
    val agendaPanel: Boolean = false,
    /** "system", "en" or "nl". */
    val language: String = "system",
    /** Text size in percent (80–150). */
    val textScale: Int = 100,
    /** Width of the mail sidebar in CSS pixels (0 = default; else 180–480). */
    val sidebarWidth: Int = 0,
    /** Dark theme: messages without colours of their own (and the composer) dark too. */
    val darkMessages: Boolean = true,
    /** "glass" (default), "aurora", "business", "classic" or "minimal". */
    val style: String = "glass",
    /** Load profile pictures from Gravatar (opt-in). */
    val gravatar: Boolean = false,
    /** Verified company logos (BIMI, opt-in), only for mail whose DMARC check passed. */
    val brandLogos: Boolean = false,
    /** Inbox tabs: All / People / Newsletters / Notifications. */
    val splitInbox: Boolean = true,
    /** Label names and colours (the keywords live on the server's emails). */
    val labels: List<LabelDef> = defaultLabels(),
    /** Searches kept as smart folders in the sidebar. */
    val savedSearches: List<SavedSearch> = emptyList(),
    /** Spaces: a page per client or project. */
    val spaces: List<Space> = emptyList(),
    /** People to keep in touch with. */
    val keepInTouch: List<KeepInTouch> = emptyList(),
    /** A sound with new-mail notifications. */
    val newMailSound: Boolean = false,
    /** Swiping a message row sideways acts on it ([swipeLeft] / [swipeRight]). */
    val swipeActions: Boolean = true,
    /** What a left swipe does: [SWIPE_ACTIONS] (default archive). */
    val swipeLeft: String = "archive",
    /** What a right swipe does: [SWIPE_ACTIONS] (default snooze). */
    val swipeRight: String = "snooze",
    /** Important people (addresses, lower-case): their mail bypasses batched delivery. */
    val vips: List<String> = emptyList(),
    /** New-mail notifications only for VIPs. */
    val vipNotifyOnly: Boolean = false,
    /** Batched delivery: new mail shows and notifies only at these times (`HH:MM`); empty = off. */
    val deliveryTimes: List<String> = emptyList(),
    /** Do not disturb from [quietFrom] to [quietTo] (local `HH:MM`, may pass midnight). */
    val quietHours: Boolean = false,
    val quietFrom: String = "22:00",
    val quietTo: String = "07:00",
    val quietWeekends: Boolean = true,
    /** VIPs still notify during quiet hours. */
    val quietVips: Boolean = true,
    /** Morning briefing at this local time (`HH:MM`); "" = off. */
    val briefing: String = "",
    /** Invoice collector: invoices' PDFs into Files, optionally forwarded. */
    val invoices: InvoiceCollector = InvoiceCollector(),
    /** World clocks in the calendar (IANA zone names). */
    val worldClocks: List<String> = emptyList(),
    /** The Jitsi Meet server for new video calls (`https://host[/path]`). Synced. */
    val videoServer: String = DEFAULT_VIDEO_SERVER,
    /** Quick compose from anywhere ("Ctrl+Alt+M"); empty = off. Per device. */
    val composeShortcut: String = "",
    /** AI assistants may use Tern's data through MCP. Per device, off. */
    val aiAccess: Boolean = false,
    /** … and may save drafts (never send). Per device, off. */
    val aiDrafts: Boolean = false,
    /** Accounts they may see (account keys); empty = all. Per device. */
    val aiAccounts: List<String> = emptyList(),
    /** Windows 11 Mica. Per device. */
    val mica: Boolean = true,
    /** A notification when new mail arrives in an inbox. */
    val notifyNewMail: Boolean = true,
    /** Closing the main window hides it to the tray instead of quitting. */
    val closeToTray: Boolean = false,
    /** Android: keep the connection open in the background. Per device. */
    val stayConnected: Boolean = true,
    /** Android: ask for the fingerprint / face / screen lock. Per device. */
    val appLock: Boolean = false,
    /** 0 (at once), 60 or 300 seconds. Per device. */
    val lockAfter: Int = 60,
    /** Mail of conversations active in the last this many days is kept offline. Per device. */
    val offlineDays: Int = 30,
    /** Phones: fetch offline copies only on Wi-Fi. Per device. */
    val offlineWifiOnly: Boolean = true,
    /** This device keeps its own look ([LOOK]). Per device. */
    val ownLook: Boolean = false,
    /** This device keeps its own notification preferences ([NOTIFY]). Per device. */
    val ownNotifications: Boolean = false,
    /** "integrated" or "system". Per device. */
    val titleBar: String = defaultTitleBar(),
    /** Keep the shared preferences in the user's Files (`.tern/settings.json`). */
    val syncSettings: Boolean = true,
    /** The account whose Files hold the synced preferences (null: the first own account with Files). */
    val syncAccount: String? = null,
    /** Where conversations open: "right", "bottom" or "off". */
    val readingPane: String = "right",
    /** Reading pane at the bottom: the list's share in percent (0 = default; else 20–80). Per device. */
    val readingSplit: Int = 0,
    /** Under the Aurora look: "", "image", "northern", "sunset", "deepSea". */
    val auroraBackdrop: String = "",
    /** The welcome tour was shown (or skipped) on this device. */
    val tourSeen: Boolean = false,
    /** Look for a new version on start and every 6 hours (this device). */
    val checkUpdates: Boolean = true,
) {
    /** Clamp values from storage or the UI into their valid ranges. */
    fun normalized(): Settings {
        val time = { t: String, default: String ->
            parseHourMinute(t)?.let { (h, m) -> hhmm(h, m) } ?: default
        }
        val vipList = vips.map { it.trim().lowercase() }
            .filter { it.contains('@') && it.toByteArray().size <= 254 }
            .sorted().distinct().take(500)
        val times = deliveryTimes.mapNotNull { t -> parseHourMinute(t)?.let { (h, m) -> hhmm(h, m) } }
            .sorted().distinct().take(8)
        // Zone names only (checked again by the UI); they go into no markup.
        val clocks = worldClocks.map { it.trim() }
            .filter { z -> z.isNotEmpty() && z.length <= 64 && z.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "/_+-" } }
            .dedupConsecutive().take(6)
        val hex = accent.trimStart('#')
        val searches = savedSearches.filter { it.name.isNotBlank() && it.query.isNotBlank() }
            .map { it.copy(name = it.name.trim().takeChars(60), query = it.query.trim().takeChars(500)) }
            .take(30)
        return copy(
            titleBar = if (titleBar == "integrated" || titleBar == "system") titleBar else defaultTitleBar(),
            previewLines = previewLines.coerceIn(0, 2),
            offlineDays = if (offlineDays in setOf(0, 7, 30, 90, 365)) offlineDays else 30,
            lockAfter = if (lockAfter in setOf(0, 60, 300)) lockAfter else 60,
            markReadDelay = markReadDelay.coerceIn(1, 30),
            undoSendSecs = undoSendSecs.coerceIn(0, 30),
            textScale = textScale.coerceIn(80, 150),
            sidebarWidth = if (sidebarWidth != 0) sidebarWidth.coerceIn(180, 480) else 0,
            style = if (style in setOf("aurora", "glass", "business", "classic", "minimal")) style else "glass",
            readingPane = if (readingPane in setOf("right", "bottom", "off")) readingPane else "right",
            readingSplit = if (readingSplit != 0) readingSplit.coerceIn(20, 80) else 0,
            auroraBackdrop = if (auroraBackdrop in setOf("", "image", "northern", "sunset", "deepSea")) auroraBackdrop else "",
            swipeLeft = if (swipeLeft in SWIPE_ACTIONS) swipeLeft else "archive",
            swipeRight = if (swipeRight in SWIPE_ACTIONS) swipeRight else "snooze",
            language = if (language in setOf("system", "en", "nl")) language else "system",
            labels = normalizeLabels(labels),
            savedSearches = searches,
            spaces = normalizeSpaces(spaces),
            keepInTouch = normalizeKeepInTouch(keepInTouch),
            vips = vipList,
            deliveryTimes = times,
            worldClocks = clocks,
            videoServer = videoServer(videoServer),
            composeShortcut = composeShortcut.trim().takeChars(64),
            aiAccounts = aiAccounts.filter { it.isNotBlank() }.sorted().distinct(),
            quietFrom = time(quietFrom, "22:00"),
            quietTo = time(quietTo, "07:00"),
            invoices = invoices.normalized(),
            briefing = if (briefing.isEmpty()) briefing else time(briefing, "08:00"),
            // "auto": the system's accent colour (resolved by the app; `#rrggbb` otherwise).
            accent = if (accent != "auto" && !(hex.length == 6 && hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })) {
                ACCENTS[0]
            } else accent,
        )
    }
}

private fun hhmm(h: Int, m: Int) = "${h.toString().padStart(2, '0')}:${m.toString().padStart(2, '0')}"

/** `H:MM` / `HH:MM` (trimmed) → hour and minute, if valid. */
private fun parseHourMinute(t: String): Pair<Int, Int>? {
    val s = t.trim()
    val colon = s.indexOf(':').takeIf { it >= 0 } ?: return null
    val h = s.substring(0, colon).rustU32() ?: return null
    val m = s.substring(colon + 1).rustU32() ?: return null
    return if (h < 24 && m < 60) h to m else null
}

/** Rust's `str::parse::<u32>` (an optional `+`, then digits). */
private fun String.rustU32(): Int? {
    val d = removePrefix("+")
    if (d.isEmpty() || !d.all { it in '0'..'9' }) return null
    return d.toLongOrNull()?.takeIf { it <= Int.MAX_VALUE }?.toInt()
}

/** Rust's `Vec::dedup`: drops consecutive duplicates only. */
private fun <T> List<T>.dedupConsecutive(): List<T> =
    filterIndexed { i, v -> i == 0 || this[i - 1] != v }

/**
 * A Jitsi server address as typed ("meet.example.org", "https://…/jitsi/") →
 * `https://host[:port][/path]`; anything else (http, user names, queries, odd
 * hosts) falls back to the public server.
 */
fun videoServer(input: String): String {
    val t = input.trim()
    val withScheme = if (t.contains("://")) t else "https://$t"
    if (withScheme.length > 200) return DEFAULT_VIDEO_SERVER
    val u = withScheme.toHttpUrlOrNull() ?: return DEFAULT_VIDEO_SERVER
    val hostOk = u.host.contains('.') && u.host.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '-' }
    if (u.scheme != "https" || !hostOk || u.username.isNotEmpty() || u.password.isNotEmpty() ||
        u.encodedQuery != null || u.encodedFragment != null
    ) {
        return DEFAULT_VIDEO_SERVER
    }
    return u.toString().trimEnd('/')
}
