package dev.tern.core.misc

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.TreeMap

/**
 * Port of `tern_core::notes`. Private notes on conversations. Kept per account
 * in `.tern/notes.json` in that account's Files, so every device sees them;
 * merged per conversation, the newest edit wins. A deleted note stays as an
 * empty entry (a tombstone) for a while, so the deletion reaches other devices too.
 */

const val NOTES_FILE = "notes.json"
private const val NOTES_FORMAT = 1
const val MAX_NOTE = 4000
private const val MAX_NOTES = 5000

/** Tombstones are forgotten after this long (ms). */
internal const val TOMBSTONE_MS: Long = 60L * 86_400_000

@Serializable
data class Note(
    /** "" = deleted. */
    val text: String = "",
    /** When it was last edited (unix ms). */
    val updated: Long = 0,
    /** The conversation's subject and newest email, to list and open it. */
    val subject: String = "",
    val emailId: String = "",
)

/** The notes file; `notes` is by thread id, kept sorted (Rust's BTreeMap). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
class NotesFile(
    @Required val app: String = "Tern",
    @Required val format: Int = NOTES_FORMAT,
    @Required private var notes: Map<String, Note> = TreeMap(),
) {
    init {
        if (notes !is TreeMap) notes = TreeMap(notes)
    }

    /** By thread id (sorted). */
    val entries: Map<String, Note> get() = notes

    private val map: TreeMap<String, Note> get() = notes as TreeMap<String, Note>

    fun copy(): NotesFile = NotesFile(app, format, TreeMap(notes))

    override fun equals(other: Any?): Boolean =
        other is NotesFile && app == other.app && format == other.format && notes == other.notes

    override fun hashCode(): Int = (app.hashCode() * 31 + format) * 31 + notes.hashCode()

    override fun toString(): String = "NotesFile(app=$app, format=$format, notes=$notes)"

    fun toBytes(): ByteArray = pretty.encodeToString(serializer(), this).toByteArray(Charsets.UTF_8)

    /** Set (or with "" delete) a conversation's note. */
    fun set(thread: String, text: String, subject: String, emailId: String, now: Long) {
        val old = map[thread] ?: Note()
        map[thread] = old.copy(
            text = txTake(text.trim(), MAX_NOTE),
            updated = maxOf(now, old.updated + 1),
            subject = if (subject.isNotEmpty()) txTake(subject, 200) else old.subject,
            emailId = if (emailId.isNotEmpty()) emailId else old.emailId,
        )
    }

    /** Take the other side's newer notes. Returns whether anything changed. */
    fun merge(other: NotesFile): Boolean {
        var changed = false
        for ((k, theirs) in other.notes) {
            val mine = map[k]
            if (mine != null && mine.updated >= theirs.updated) continue
            map[k] = theirs
            changed = true
        }
        return changed
    }

    /** Forget old tombstones; keep at most the newest notes. */
    fun prune(now: Long) {
        map.entries.removeIf { (_, n) -> !(n.text.isNotEmpty() || now - n.updated < TOMBSTONE_MS) }
        if (map.size > MAX_NOTES) {
            val byAge = map.map { (k, n) -> n.updated to k }
                .sortedWith(compareBy<Pair<Long, String>> { it.first }.thenBy { it.second })
            for ((_, k) in byAge.take(map.size - MAX_NOTES)) map.remove(k)
        }
    }

    companion object {
        @OptIn(ExperimentalSerializationApi::class)
        private val pretty = Json {
            prettyPrint = true
            prettyPrintIndent = "  "
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

        /** A file Tern wrote (another format or app: null, left alone). */
        fun parse(bytes: ByteArray): NotesFile? {
            val f = runCatching { pretty.decodeFromString(serializer(), bytes.toString(Charsets.UTF_8)) }
                .getOrNull() ?: return null
            return if (f.format == NOTES_FORMAT) f else null
        }
    }
}

/** This device's copy of an account's notes and where its sync stands. */
@Serializable
data class NotesLocal(
    val file: NotesFile = NotesFile(),
    /** Changed here since the last upload. */
    val dirty: Boolean = false,
    /** The server file's blob last read or written (unchanged = nothing new). */
    val seenBlob: String? = null,
)
