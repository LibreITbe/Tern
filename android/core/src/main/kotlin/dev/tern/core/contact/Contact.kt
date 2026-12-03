package dev.tern.core.contact

import dev.tern.core.calendar.asBool
import dev.tern.core.calendar.asObj
import dev.tern.core.calendar.canonicalJson
import dev.tern.core.calendar.get
import dev.tern.core.calendar.isNull
import dev.tern.core.calendar.isStr
import dev.tern.core.calendar.isTrue
import dev.tern.core.calendar.sortedEntries
import dev.tern.core.calendar.u64
import dev.tern.core.jmap.str
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.SecureRandom

// Port of `tern_core::contact`: the part of a JSContact card (RFC 9553) that Tern
// shows and edits, and the conversions to and from the card JSON.
//
// Tern never rewrites a whole card: edits become a patch of the properties it
// understands, so anything else on the card (written by other apps) survives. Entries
// keep their map keys, and an edited entry keeps its other fields (e.g. `pref`).

@Serializable
data class AddressBook(
    val id: String,
    val name: String,
    val isDefault: Boolean,
    val sortOrder: Int,
    val mayWrite: Boolean,
)

/** Work / home / mobile / other, from JSContact `contexts` and `features`. */
@Serializable
enum class Label {
    @SerialName("work") WORK,
    @SerialName("home") HOME,
    @SerialName("mobile") MOBILE,
    @SerialName("other") OTHER,
}

@Serializable
data class ContactEntry(
    /** Key of the entry in the card's map (null for a new entry). */
    val key: String? = null,
    val value: String,
    val label: Label = Label.OTHER,
)

/** A photo stored on the server (`media` of kind photo). */
@Serializable
data class PhotoRef(
    val key: String,
    val blobId: String? = null,
    val uri: String? = null,
    val mediaType: String? = null,
)

@Serializable
data class Contact(
    /** Server id, or `local-…` until the server has created it. */
    val id: String = "",
    val addressBookIds: List<String> = emptyList(),
    /** The name as shown (`name.full`, else given + surname, else org/email). */
    val displayName: String = "",
    val given: String = "",
    val surname: String = "",
    val emails: List<ContactEntry> = emptyList(),
    val phones: List<ContactEntry> = emptyList(),
    val organization: String = "",
    /** Job title (JSContact `titles`, kind title). */
    val title: String = "",
    val note: String = "",
    val photo: PhotoRef? = null,
    /** New photo to set (`data:` URL from the editor); "" removes the photo. */
    val newPhoto: String? = null,
    /** The card's `uid` (what groups list as members). Tern gives new cards one itself,
     * so they can join a group before they're synced. */
    val uid: String = "",
    /** A group card (`kind: "group"`): `displayName` is its name. */
    val isGroup: Boolean = false,
    /** A group's members: card uids (`members` map). */
    val members: List<String> = emptyList(),
    /** Birthday (`anniversaries`, kind birth): `YYYY-MM-DD`, or `--MM-DD` without a year; "" for none. */
    val birthday: String = "",
) {
    /** What lists show and sort by. */
    fun sortName(): String {
        val name = if (displayName.trim().isNotEmpty()) displayName else computedName()
        return name.trim().lowercase()
    }

    internal fun computedName(): String {
        if (isGroup) return displayName.trim()
        val joined = listOf(given.trim(), surname.trim()).filter { it.isNotEmpty() }.joinToString(" ")
        return when {
            joined.isNotEmpty() -> joined
            organization.trim().isNotEmpty() -> organization.trim()
            else -> emails.firstOrNull()?.value ?: ""
        }
    }

    /** Lower-case email addresses (for lookups and suggestions). */
    fun addresses(): List<String> = emails.map { it.value.trim().lowercase() }

    /** Normalise user input: trim, drop empty entries, refresh the display name. */
    fun cleaned(): Contact {
        val c = copy(
            given = given.trim(),
            surname = surname.trim(),
            organization = organization.trim(),
            title = title.trim(),
            emails = emails.filter { it.value.trim().isNotEmpty() }.map { it.copy(value = it.value.trim()) },
            phones = phones.filter { it.value.trim().isNotEmpty() }.map { it.copy(value = it.value.trim()) },
            members = members.sorted().distinct(),
            birthday = birthday.trim().let { if (parseBirthday(it) == null) "" else it },
        )
        return c.copy(displayName = c.computedName())
    }
}

private val RANDOM = SecureRandom()

/** A fresh `urn:uuid:` (version 4 layout) for a new card. */
fun newUid(): String {
    val bits = ByteArray(16)
    RANDOM.nextBytes(bits)
    bits[6] = ((bits[6].toInt() and 0x0f) or 0x40).toByte()
    bits[8] = ((bits[8].toInt() and 0x3f) or 0x80).toByte()
    val hex = bits.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    return "urn:uuid:${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
        "${hex.substring(16, 20)}-${hex.substring(20, 32)}"
}

// --- card → contact ------------------------------------------------------------------

private fun labelOf(entry: JsonElement?): Label {
    fun has(field: String, key: String) = entry[field][key].asBool() ?: false
    return when {
        has("features", "mobile") -> Label.MOBILE
        has("contexts", "work") -> Label.WORK
        has("contexts", "private") -> Label.HOME
        else -> Label.OTHER
    }
}

private fun entries(card: JsonElement?, prop: String, field: String): List<ContactEntry> {
    val out = card[prop].asObj()?.sortedEntries()?.mapNotNull { (k, v) ->
        ContactEntry(key = k, value = v[field].str() ?: return@mapNotNull null, label = labelOf(v))
    } ?: emptyList()
    // Preferred first (`pref`: 1 is most preferred), then a stable order.
    fun pref(e: ContactEntry) = card[prop][e.key ?: ""]["pref"].u64() ?: 101L
    return out.sortedWith(compareBy<ContactEntry>({ pref(it) }, { it.key }))
}

private fun component(card: JsonElement?, kind: String): String =
    (card["name"]["components"] as? JsonArray)
        ?.filter { it["kind"].isStr(kind) }
        ?.mapNotNull { it["value"].str() }
        ?.joinToString(" ") ?: ""

private fun firstText(card: JsonElement?, prop: String, field: String): String =
    card[prop].asObj()?.sortedEntries()?.firstNotNullOfOrNull { it.second[field].str() } ?: ""

/** The contact view of a server card. */
fun contactFromCard(card: JsonElement?): Contact {
    val photo = card["media"].asObj()?.sortedEntries()?.firstOrNull { it.second["kind"].isStr("photo") }?.let { (k, v) ->
        PhotoRef(key = k, blobId = v["blobId"].str(), uri = v["uri"].str(), mediaType = v["mediaType"].str())
    }
    val contact = Contact(
        id = card["id"].str() ?: "",
        addressBookIds = card["addressBookIds"].asObj()?.sortedEntries()?.filter { it.second.isTrue() }?.map { it.first }
            ?: emptyList(),
        displayName = "",
        given = component(card, "given"),
        surname = component(card, "surname"),
        emails = entries(card, "emails", "address"),
        phones = entries(card, "phones", "number"),
        organization = firstText(card, "organizations", "name"),
        title = titleOf(card)?.second ?: "",
        note = firstText(card, "notes", "note"),
        photo = photo,
        newPhoto = null,
        uid = card["uid"].str() ?: "",
        isGroup = card["kind"].isStr("group"),
        members = membersOf(card),
        birthday = birthdayOf(card)?.second ?: "",
    )
    val full = card["name"]["full"].str()?.trim()
    return contact.copy(displayName = if (!full.isNullOrEmpty()) full else contact.computedName())
}

/** The job title entry of a card (kind `title`, or no kind): key and name. */
private fun titleOf(card: JsonElement?): Pair<String, String>? =
    card["titles"].asObj()?.sortedEntries()?.firstNotNullOfOrNull { (k, v) ->
        val kind = v["kind"].str() ?: "title"
        if (kind == "title") v["name"].str()?.let { k to it } else null
    }

/** The birthday entry of a card: its key and `YYYY-MM-DD` / `--MM-DD`. JSContact dates
 * are a PartialDate (`year` optional) or a Timestamp. */
private fun birthdayOf(card: JsonElement?): Pair<String, String>? {
    val (key, entry) = card["anniversaries"].asObj()?.sortedEntries()?.firstOrNull { it.second["kind"].isStr("birth") }
        ?: return null
    val date = entry["date"]
    val utc = date["utc"].str() ?: date.str()
    val text = if (utc != null) {
        if (utc.length < 10) return null
        utc.substring(0, 10)
    } else {
        val m = date["month"].u64() ?: return null
        val d = date["day"].u64() ?: return null
        when (val y = date["year"].u64()) {
            null -> "--${pad(m, 2)}-${pad(d, 2)}"
            else -> "${pad(y, 4)}-${pad(m, 2)}-${pad(d, 2)}"
        }
    }
    return if (parseBirthday(text) != null) key to text else null
}

/** Rust's `{n:0w}`: at least `w` digits. */
internal fun pad(n: Long, w: Int): String = n.toString().padStart(w, '0')

/** A parsed birthday: year (if known), month, day. */
data class Birthday(val year: Int?, val month: Int, val day: Int)

private fun rustU32(s: String): Long? =
    if (s.isNotEmpty() && s.removePrefix("+").let { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }) {
        s.removePrefix("+").toBigInteger().takeIf { it <= 0xFFFF_FFFFL.toBigInteger() }?.toLong()
    } else {
        null
    }

/** `YYYY-MM-DD` or `--MM-DD` → (year, month, day), checked. */
fun parseBirthday(s: String): Birthday? {
    val year: Long?
    val rest: String
    if (s.startsWith("--")) {
        year = null
        rest = s.substring(2)
    } else {
        val i = s.indexOf('-')
        if (i < 0) return null
        year = rustU32(s.substring(0, i))?.takeIf { it in 1000..9999 } ?: return null
        rest = s.substring(i + 1)
    }
    val j = rest.indexOf('-')
    if (j < 0) return null
    val m = rustU32(rest.substring(0, j)) ?: return null
    val d = rustU32(rest.substring(j + 1)) ?: return null
    val max = when (m) {
        2L -> 29
        4L, 6L, 9L, 11L -> 30
        in 1L..12L -> 31
        else -> return null
    }
    fun leap(y: Long) = y % 4 == 0L && (y % 100 != 0L || y % 400 == 0L)
    val ok = if (m == 2L && d == 29L) year == null || leap(year) else d in 1..max
    return if (ok) Birthday(year?.toInt(), m.toInt(), d.toInt()) else null
}

private fun birthdayValue(birthday: String): JsonElement {
    val b = parseBirthday(birthday) ?: return JsonNull
    val date = LinkedHashMap<String, JsonElement>()
    date["@type"] = JsonPrimitive("PartialDate")
    date["month"] = JsonPrimitive(b.month)
    date["day"] = JsonPrimitive(b.day)
    b.year?.let { date["year"] = JsonPrimitive(it) }
    return JsonObject(
        mapOf("@type" to JsonPrimitive("Anniversary"), "kind" to JsonPrimitive("birth"), "date" to JsonObject(date)),
    )
}

/** A group card's member uids (entries set to true), sorted. */
private fun membersOf(card: JsonElement?): List<String> =
    card["members"].asObj()?.entries?.filter { it.value.isTrue() }?.map { it.key }?.sorted() ?: emptyList()

fun addressBookFromJson(v: JsonElement?): AddressBook = AddressBook(
    id = v["id"].str() ?: "",
    name = v["name"].str() ?: "Contacts",
    isDefault = v["isDefault"].asBool() ?: false,
    sortOrder = (v["sortOrder"].u64() ?: 0).toInt(),
    mayWrite = v["myRights"]["mayWrite"].asBool() ?: true,
)

// --- contact → card / patch ------------------------------------------------------

private fun applyLabel(entry: LinkedHashMap<String, JsonElement>, label: Label, isPhone: Boolean) {
    val contexts = LinkedHashMap<String, JsonElement>((entry.remove("contexts") as? JsonObject) ?: emptyMap())
    contexts.remove("work")
    contexts.remove("private")
    when (label) {
        Label.WORK -> contexts["work"] = JsonPrimitive(true)
        Label.HOME -> contexts["private"] = JsonPrimitive(true)
        Label.MOBILE, Label.OTHER -> {}
    }
    if (contexts.isNotEmpty()) entry["contexts"] = JsonObject(contexts)
    if (isPhone) {
        val features = LinkedHashMap<String, JsonElement>((entry.remove("features") as? JsonObject) ?: emptyMap())
        if (label == Label.MOBILE) features["mobile"] = JsonPrimitive(true) else features.remove("mobile")
        if (features.isNotEmpty()) entry["features"] = JsonObject(features)
    }
}

/** Build a property map (`emails` / `phones`), reusing the original entries' keys and extra fields. */
private fun entryMap(original: JsonElement?, list: List<ContactEntry>, field: String, prefix: String, isPhone: Boolean): JsonObject {
    val out = LinkedHashMap<String, JsonElement>()
    var next = 1
    list.forEachIndexed { i, e ->
        val base = e.key?.let { original[it].asObj() }
        val key = if (e.key != null && base != null) {
            e.key
        } else {
            var candidate: String
            while (true) {
                candidate = "$prefix$next"
                next += 1
                if ((original == null || original[candidate].isNull()) && list.none { it.key == candidate }) break
            }
            candidate
        }
        val entry = LinkedHashMap<String, JsonElement>(base ?: emptyMap())
        entry[field] = JsonPrimitive(e.value)
        applyLabel(entry, e.label, isPhone)
        // The first entry is the preferred one.
        if (i == 0 && list.size > 1) entry["pref"] = JsonPrimitive(1) else entry.remove("pref")
        out[key] = JsonObject(entry)
    }
    return JsonObject(out)
}

private fun nameValue(c: Contact): JsonObject {
    if (c.isGroup) return JsonObject(mapOf("full" to JsonPrimitive(c.displayName)))
    val components = mutableListOf<JsonElement>()
    if (c.given.isNotEmpty()) components += JsonObject(mapOf("kind" to JsonPrimitive("given"), "value" to JsonPrimitive(c.given)))
    if (c.surname.isNotEmpty()) components += JsonObject(mapOf("kind" to JsonPrimitive("surname"), "value" to JsonPrimitive(c.surname)))
    return JsonObject(
        mapOf(
            "components" to JsonArray(components),
            "isOrdered" to JsonPrimitive(true),
            "full" to JsonPrimitive(c.computedName()),
        ),
    )
}

private fun single(propKey: String, field: String, text: String, original: JsonElement?): JsonElement {
    if (text.trim().isEmpty()) return JsonNull
    // Keep the first original entry (and its key and other fields).
    val first = original.asObj()?.sortedEntries()?.firstOrNull()
    val (key, entry) = if (first != null && first.second is JsonObject) {
        first.first to LinkedHashMap<String, JsonElement>(first.second as JsonObject)
    } else {
        propKey to LinkedHashMap()
    }
    entry[field] = JsonPrimitive(text.trim())
    return JsonObject(mapOf(key to JsonObject(entry)))
}

private fun photoValue(dataUrl: String): JsonObject {
    val mediaType = dataUrl.takeIf { it.startsWith("data:") }?.removePrefix("data:")?.split(';')?.first() ?: "image/png"
    return JsonObject(
        mapOf(
            "p1" to JsonObject(
                mapOf("kind" to JsonPrimitive("photo"), "uri" to JsonPrimitive(dataUrl), "mediaType" to JsonPrimitive(mediaType)),
            ),
        ),
    )
}

/** A new card for `contact` in `addressBook`. */
fun cardForNew(contact: Contact, addressBook: String): JsonObject {
    val c = contact.cleaned()
    val o = LinkedHashMap<String, JsonElement>()
    o["@type"] = JsonPrimitive("Card")
    o["version"] = JsonPrimitive("1.0")
    o["kind"] = JsonPrimitive(if (c.isGroup) "group" else "individual")
    o["addressBookIds"] = JsonObject(mapOf(addressBook to JsonPrimitive(true)))
    o["name"] = nameValue(c)
    if (c.uid.isNotEmpty()) o["uid"] = JsonPrimitive(c.uid)
    if (c.isGroup) o["members"] = membersValue(c.members)
    if (c.emails.isNotEmpty()) o["emails"] = entryMap(null, c.emails, "address", "e", false)
    if (c.phones.isNotEmpty()) o["phones"] = entryMap(null, c.phones, "number", "p", true)
    if (c.organization.isNotEmpty()) o["organizations"] = single("o1", "name", c.organization, null)
    if (c.title.trim().isNotEmpty()) {
        o["titles"] = JsonObject(
            mapOf("t1" to JsonObject(mapOf("@type" to JsonPrimitive("Title"), "kind" to JsonPrimitive("title"), "name" to JsonPrimitive(c.title.trim())))),
        )
    }
    if (c.note.trim().isNotEmpty()) o["notes"] = single("n1", "note", c.note, null)
    c.newPhoto?.takeIf { it.isNotEmpty() }?.let { o["media"] = photoValue(it) }
    if (parseBirthday(c.birthday) != null) o["anniversaries"] = JsonObject(mapOf("b1" to birthdayValue(c.birthday)))
    return JsonObject(o)
}

private fun membersValue(members: List<String>): JsonObject = JsonObject(members.associateWith { JsonPrimitive(true) })

/** Member uids usable as a patch path segment (`members/<uid>`). JSON pointer escapes
 * are avoided: such uids get the whole map instead. */
internal fun pointerSafe(uid: String): Boolean = uid.isNotEmpty() && '/' !in uid && '~' !in uid

private fun freeNumberedKey(map: JsonElement?, prefix: String): String {
    var n = 1
    while (true) {
        val k = "$prefix$n"
        if (map[k].isNull()) return k
        n += 1
    }
}

/** The patch turning `card` into `edited` (only what Tern edits, and only what changed). */
fun patchFor(card: JsonElement?, edited: Contact): JsonObject {
    val before = contactFromCard(card)
    val c = edited.cleaned()
    val patch = LinkedHashMap<String, JsonElement>()
    if (c.isGroup) {
        if (c.displayName != before.displayName) {
            if (card["name"] is JsonObject) {
                // Keep the rest of the name object (other apps' fields).
                patch["name/full"] = JsonPrimitive(c.displayName)
            } else {
                patch["name"] = nameValue(c)
            }
        }
        if (c.members != before.members) {
            val added = c.members.filter { it !in before.members }
            val removed = before.members.filter { it !in c.members }
            val perKey = card["members"] is JsonObject && (added + removed).all(::pointerSafe)
            if (perKey) {
                // Only the changed members: concurrent edits elsewhere survive.
                for (m in added) patch["members/$m"] = JsonPrimitive(true)
                for (m in removed) patch["members/$m"] = JsonNull
            } else {
                // Stalwart refuses `members/<uid>` when there's no map yet.
                patch["members"] = membersValue(c.members)
            }
        }
    } else if (c.given != before.given || c.surname != before.surname) {
        patch["name"] = nameValue(c)
    }
    if (c.emails != before.emails) {
        patch["emails"] = if (c.emails.isEmpty()) JsonNull else entryMap(card["emails"], c.emails, "address", "e", false)
    }
    if (c.phones != before.phones) {
        patch["phones"] = if (c.phones.isEmpty()) JsonNull else entryMap(card["phones"], c.phones, "number", "p", true)
    }
    if (c.organization != before.organization) {
        patch["organizations"] = single("o1", "name", c.organization, card["organizations"])
    }
    if (c.title.trim() != before.title.trim() && !c.isGroup) {
        val title = c.title.trim()
        val existing = titleOf(card)
        when {
            // Only that entry's name: roles and other apps' titles stay.
            existing != null && title.isNotEmpty() -> patch["titles/${existing.first}/name"] = JsonPrimitive(title)
            existing != null -> patch["titles/${existing.first}"] = JsonNull
            title.isEmpty() -> {}
            else -> {
                val entry = JsonObject(mapOf("@type" to JsonPrimitive("Title"), "kind" to JsonPrimitive("title"), "name" to JsonPrimitive(title)))
                if (card["titles"] is JsonObject) {
                    patch["titles/${freeNumberedKey(card["titles"], "t")}"] = entry
                } else {
                    patch["titles"] = JsonObject(mapOf("t1" to entry))
                }
            }
        }
    }
    if (c.note.trim() != before.note.trim()) patch["notes"] = single("n1", "note", c.note, card["notes"])
    if (c.birthday != before.birthday && !c.isGroup) {
        val value = if (parseBirthday(c.birthday) != null) birthdayValue(c.birthday) else JsonNull
        val existing = birthdayOf(card)
        when {
            // Only that entry: other anniversaries (weddings, other apps' data) stay.
            existing != null -> patch["anniversaries/${existing.first}"] = value
            value is JsonNull -> {}
            card["anniversaries"] is JsonObject -> patch["anniversaries/${freeNumberedKey(card["anniversaries"], "b")}"] = value
            else -> patch["anniversaries"] = JsonObject(mapOf("b1" to value))
        }
    }
    if (c.addressBookIds != before.addressBookIds && c.addressBookIds.isNotEmpty()) {
        patch["addressBookIds"] = JsonObject(c.addressBookIds.associateWith { JsonPrimitive(true) })
    }
    when (val url = c.newPhoto) {
        null -> {}
        "" -> before.photo?.let { patch["media/${it.key}"] = JsonNull }
        else -> if (card["media"] is JsonObject) {
            // Patch inside the media map: other media (logos, sounds) stay.
            before.photo?.let { patch["media/${it.key}"] = JsonNull }
            patch["media/${freeNumberedKey(card["media"], "p")}"] = photoValue(url)["p1"]!!
        } else {
            patch["media"] = photoValue(url)
        }
    }
    return JsonObject(patch)
}

// --- import ---------------------------------------------------------------------

/**
 * Tidy a card from `ContactCard/parse` before creating it. Stalwart (v1.2) turns vCard
 * 3.0 `TYPE=pref` / `TYPE=internet` into contexts; they become `pref: 1` / nothing.
 */
fun normalizeImported(card: JsonElement): JsonElement {
    val obj = card as? JsonObject ?: return card
    val out = LinkedHashMap<String, JsonElement>(obj)
    for (prop in listOf("emails", "phones", "addresses", "onlineServices", "links")) {
        val map = out[prop] as? JsonObject ?: continue
        val newMap = LinkedHashMap<String, JsonElement>()
        for ((k, entry) in map) {
            val e = entry as? JsonObject
            if (e == null) {
                newMap[k] = entry
                continue
            }
            val ne = LinkedHashMap<String, JsonElement>(e)
            var preferred = false
            val ctx = ne["contexts"] as? JsonObject
            if (ctx != null) {
                val nc = LinkedHashMap<String, JsonElement>(ctx)
                preferred = nc.remove("pref") != null
                nc.remove("internet")
                if (nc.isEmpty()) ne.remove("contexts") else ne["contexts"] = JsonObject(nc)
            }
            if (preferred && "pref" !in ne) ne["pref"] = JsonPrimitive(1)
            newMap[k] = JsonObject(ne)
        }
        out[prop] = JsonObject(newMap)
    }
    for (key in listOf("id", "addressBookIds", "blobId")) out.remove(key)
    return JsonObject(out)
}

/** What makes two entries of a map property "the same" for merging. */
private fun entryIdentity(prop: String, v: JsonElement?): String {
    fun text(field: String) = (v[field].str() ?: "").trim().lowercase()
    return when (prop) {
        "emails" -> text("address")
        "phones" -> (v["number"].str() ?: "").filter { it in '0'..'9' || it == '+' }
        "notes" -> text("note")
        "organizations", "titles", "nicknames" -> text("name")
        "links", "media", "onlineServices" -> text("uri")
        else -> canonicalJson(v)
    }
}

private val MERGE_SKIP = setOf("@type", "version", "id", "uid", "addressBookIds", "vCard", "created", "updated")

/**
 * The patch that merges an imported card into an existing one: new entries (addresses,
 * numbers, notes, …) are added under fresh keys, the name is taken from the import,
 * missing properties are set; nothing is removed.
 */
fun mergePatch(existing: JsonElement?, imported: JsonElement?): JsonObject {
    val patch = LinkedHashMap<String, JsonElement>()
    val new = imported.asObj() ?: return JsonObject(patch)
    for ((prop, value) in new.sortedEntries()) {
        if (prop in MERGE_SKIP || value is JsonNull) continue
        val old = existing[prop]
        if (old.isNull()) {
            patch[prop] = value
            continue
        }
        val oldMap = old as? JsonObject
        val newMap = value as? JsonObject
        when {
            prop == "name" -> if (old != value) patch[prop] = value
            prop == "media" && oldMap != null && newMap != null -> {
                // A photo only when there's none yet.
                val hasPhoto = oldMap.values.any { it["kind"].isStr("photo") }
                for ((k, v) in newMap.sortedEntries()) {
                    if (v["kind"].isStr("photo") && hasPhoto) continue
                    val id = entryIdentity(prop, v)
                    if (oldMap.values.none { entryIdentity(prop, it) == id }) patch["$prop/${freeKey(oldMap, k)}"] = v
                }
            }
            (prop == "keywords" || prop == "members") && oldMap != null && newMap != null -> {
                for ((k, v) in newMap.sortedEntries()) {
                    if (k !in oldMap && pointerSafe(k)) patch["$prop/$k"] = v
                }
            }
            oldMap != null && newMap != null && newMap.values.all { it is JsonObject } && oldMap.values.all { it is JsonObject } -> {
                val taken = mutableListOf<String>()
                for ((k, v) in newMap.sortedEntries()) {
                    val id = entryIdentity(prop, v)
                    if (oldMap.values.any { entryIdentity(prop, it) == id }) continue
                    var key = freeKey(oldMap, k)
                    while (key in taken || key in oldMap) key += "x"
                    taken += key
                    // The existing preferred entry stays preferred.
                    val entry = (v as? JsonObject)?.let { JsonObject(LinkedHashMap(it).apply { remove("pref") }) } ?: v
                    patch["$prop/$key"] = entry
                }
            }
            // Anything else (kind, language, …): the existing value stays.
            else -> {}
        }
    }
    return JsonObject(patch)
}

/** `wanted` if it's not taken in `map`, else `wanted` with a number. */
private fun freeKey(map: JsonObject, wanted: String): String {
    val base = if (pointerSafe(wanted)) wanted else "k"
    if (base !in map) return base
    var n = 2
    while (true) {
        val k = "$base-$n"
        if (k !in map) return k
        n += 1
    }
}
