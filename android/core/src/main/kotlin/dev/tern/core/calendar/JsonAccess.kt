package dev.tern.core.calendar

import dev.tern.core.jmap.long
import dev.tern.core.jmap.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// serde_json-like access for the ports: `v["a"]["b"]` is null when anything on
// the way is missing, and map iteration is by sorted key (serde_json's default
// BTreeMap order, which the Rust code relies on).

/** `v[key]` for any element: null unless `this` is an object with that key. */
internal operator fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.get(key)

/** JSON null or missing. */
internal fun JsonElement?.isNull(): Boolean = this == null || this is JsonNull

/** `== true` in serde_json: the boolean true. */
internal fun JsonElement?.isTrue(): Boolean =
    this is JsonPrimitive && !isString && content == "true"

/** `== "s"` in serde_json: a string equal to `s`. */
internal fun JsonElement?.isStr(s: String): Boolean = str() == s

/** `as_u64`: a non-negative integer. */
internal fun JsonElement?.u64(): Long? = long()?.takeIf { it >= 0 }

/** `as_bool`. */
internal fun JsonElement?.asBool(): Boolean? =
    (this as? JsonPrimitive)?.takeIf { !it.isString && (it.content == "true" || it.content == "false") }
        ?.let { it.content == "true" }

/** Map entries by key (serde_json's BTreeMap order). */
internal fun JsonObject.sortedEntries(): List<Pair<String, JsonElement>> =
    entries.map { it.key to it.value }.sortedBy { it.first }

internal fun JsonObject.sortedValues(): List<JsonElement> = sortedEntries().map { it.second }

internal fun JsonObject.firstKey(): String? = keys.minOrNull()

/** `self` with `key` set (or added). */
internal fun JsonObject.with(key: String, value: JsonElement): JsonObject =
    JsonObject(LinkedHashMap(this).apply { put(key, value) })

internal fun JsonObject.without(key: String): JsonObject =
    JsonObject(LinkedHashMap(this).apply { remove(key) })

internal fun jsonObj(map: Map<String, JsonElement>): JsonObject = JsonObject(LinkedHashMap(map))

internal fun JsonElement?.asObj(): JsonObject? = this as? JsonObject
internal fun JsonElement?.asArr(): JsonArray? = this as? JsonArray

/** serde_json's compact text with keys sorted (stable identity of a value). */
internal fun canonicalJson(v: JsonElement?): String = when (v) {
    null, JsonNull -> "null"
    is JsonObject -> v.sortedEntries().joinToString(",", "{", "}") { (k, x) ->
        JsonPrimitive(k).toString() + ":" + canonicalJson(x)
    }
    is JsonArray -> v.joinToString(",", "[", "]") { canonicalJson(it) }
    is JsonPrimitive -> v.toString()
}

/** UTF-8 octets of a code point. */
internal fun utf8Len(cp: Int): Int = when {
    cp < 0x80 -> 1
    cp < 0x800 -> 2
    cp < 0x10000 -> 3
    else -> 4
}

/** Rust's `char::is_control` (Unicode Cc). */
internal fun isControl(cp: Int): Boolean = cp < 0x20 || cp in 0x7F..0x9F

/** Rust's `to_ascii_lowercase` (indexes stay the same). */
internal fun String.asciiLower(): String =
    buildString(length) { for (c in this@asciiLower) append(if (c in 'A'..'Z') c + 32 else c) }

internal fun String.asciiUpper(): String =
    buildString(length) { for (c in this@asciiUpper) append(if (c in 'a'..'z') c - 32 else c) }
