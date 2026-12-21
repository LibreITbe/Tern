package dev.tern.core.settings

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Port of `tern_core::settings_sync`: preferences that follow the user between
 * devices, a small JSON file in the user's own server storage (JMAP Files,
 * `.tern/settings.json`).
 *
 * Only the fields in [SYNCED] travel; things about this device never do.
 * Conflicts: the newest file wins as a whole (`updated`, milliseconds), and a
 * device ignores its own writes.
 */

/** Folder (top level of the user's Files) and file name. */
const val SETTINGS_FOLDER = ".tern"
const val SETTINGS_FILE = "settings.json"

/** Preferences (camelCase JSON names) that are synced. New fields are per device until added here. */
val SYNCED: List<String> = listOf(
    "theme", "accent", "density", "previewLines", "markRead", "markReadDelay", "defaultIdentity",
    "replyPosition", "includeQuote", "spellCheck", "unifiedViews", "undoSendSecs", "readReceipts",
    "threaded", "agendaPanel", "language", "textScale", "darkMessages", "style", "gravatar", "brandLogos",
    "splitInbox", "labels", "savedSearches", "spaces", "keepInTouch", "newMailSound", "swipeActions",
    "swipeLeft", "swipeRight", "vips", "vipNotifyOnly", "deliveryTimes", "quietHours", "quietFrom",
    "quietTo", "quietWeekends", "quietVips", "worldClocks", "videoServer", "briefing", "invoices",
    "notifyNewMail", "readingPane",
)

/** Look and layout: synced unless the device keeps its own ([Settings.ownLook]). */
val LOOK: List<String> = listOf(
    "theme", "accent", "density", "style", "textScale", "threaded", "previewLines", "readingPane", "agendaPanel",
)

/** Notifications: synced unless the device keeps its own ([Settings.ownNotifications]). */
val NOTIFY: List<String> = listOf(
    "notifyNewMail", "newMailSound", "vipNotifyOnly", "deliveryTimes", "quietHours", "quietFrom",
    "quietTo", "quietWeekends", "quietVips", "briefing",
)

/**
 * The part of synced preferences a device may keep for itself (both groups): what
 * it writes back unchanged while it keeps its own.
 */
fun lookPart(settings: JsonObject): JsonObject =
    JsonObject(settings.filterKeys { it in LOOK || it in NOTIFY })

/** This device keeps `key` for itself (not shared through settings sync). */
fun Settings.keepsOwn(key: String): Boolean =
    (ownLook && key in LOOK) || (ownNotifications && key in NOTIFY)

/** The whole preferences as JSON. */
fun Settings.toJson(): JsonObject = SettingsJson.encodeToJsonElement(Settings.serializer(), this).jsonObject

/** The synced preferences as JSON. */
fun Settings.syncedPart(): JsonObject =
    JsonObject(toJson().filterKeys { it in SYNCED && !keepsOwn(it) })

/**
 * These preferences with the synced ones taken from `remote`. Unknown keys are
 * ignored; a value this version can't read keeps ours.
 */
fun Settings.withSynced(remote: JsonObject): Settings {
    var current = this
    for (key in SYNCED) {
        if (keepsOwn(key)) continue
        val v = remote[key] ?: continue
        val all = current.toJson().toMutableMap()
        all[key] = v
        runCatching { SettingsJson.decodeFromJsonElement(Settings.serializer(), JsonObject(all)) }
            .onSuccess { current = it }
    }
    return current.normalized()
}

/** Do the synced preferences differ? */
fun Settings.syncedDiffers(other: Settings): Boolean = syncedPart() != other.syncedPart()

/** This device's side of the sync (stored next to the preferences). */
@Serializable
data class SyncMeta(
    val device: String = "",
    /** When the local synced preferences last changed or were taken from the server (ms; 0 = never). */
    val updated: Long = 0,
    /** Changed here and not uploaded yet. */
    val dirty: Boolean = false,
    /** The account the file was last read from / written to. */
    val account: String? = null,
    /** The server blob last looked at (unchanged: nothing to download). */
    val seenBlob: String? = null,
    /** The shared look as last seen on the server (written back while keeping our own). */
    val sharedLook: JsonObject = JsonObject(emptyMap()),
)

/** The file on the server. */
@Serializable
data class SettingsFile(
    val app: String,
    val format: Int,
    /** When the preferences were last changed (unix milliseconds). */
    val updated: Long,
    /** The device that changed them (random id per installation). */
    val device: String,
    val settings: JsonObject,
) {
    fun toBytes(): ByteArray = PrettyJson.encodeToString(serializer(), this).toByteArray(Charsets.UTF_8)

    companion object {
        private val PrettyJson = Json(SettingsJson) { prettyPrint = true }
        private val StrictJson = Json { ignoreUnknownKeys = true }

        fun of(settings: Settings, meta: SyncMeta): SettingsFile {
            // What this device keeps for itself goes back as last shared.
            val part = settings.syncedPart().toMutableMap()
            for ((k, v) in meta.sharedLook) if (settings.keepsOwn(k)) part[k] = v
            return SettingsFile("Tern", 1, meta.updated, meta.device, JsonObject(part))
        }

        /** Parse the server's file (null: not ours or not readable). */
        fun parse(bytes: ByteArray): SettingsFile? =
            runCatching { StrictJson.decodeFromString(serializer(), bytes.toString(Charsets.UTF_8)) }
                .getOrNull()?.takeIf { it.format == 1 }
    }
}

/** What to do after reading the server's file. */
sealed class SyncStep {
    /** Take these preferences (the server's file is newer). */
    data class Apply(val settings: Settings) : SyncStep()

    /** Upload ours (no file yet, or ours is newer and not uploaded). */
    data object Upload : SyncStep()

    /** In step already (or our own write coming back). */
    data object Nothing : SyncStep()
}

/** Decide what to do with the server's file (null: there is none). */
fun syncStep(local: Settings, meta: SyncMeta, remote: SettingsFile?): SyncStep {
    if (remote == null) return SyncStep.Upload
    if (remote.device == meta.device && remote.updated == meta.updated) return SyncStep.Nothing
    if (remote.updated > meta.updated) {
        val next = local.withSynced(remote.settings)
        return if (next == local) SyncStep.Nothing else SyncStep.Apply(next)
    }
    val theirs = JsonObject(remote.settings.filterKeys { !local.keepsOwn(it) })
    return if (meta.dirty || theirs != local.syncedPart()) SyncStep.Upload else SyncStep.Nothing
}
