package dev.tern.core.jmap

import kotlinx.serialization.json.*

/** Lenient JSON: servers add properties we don't model. */
val TernJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
    isLenient = true
}

fun JsonElement?.obj(): JsonObject? = this as? JsonObject
fun JsonElement?.arr(): JsonArray? = this as? JsonArray
fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
fun JsonElement?.long(): Long? = (this as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
fun JsonElement?.bool(): Boolean? = (this as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
fun JsonObject.s(key: String): String? = this[key].str()
fun JsonObject.l(key: String): Long? = this[key].long()
fun JsonObject.b(key: String): Boolean? = this[key].bool()
fun JsonObject.o(key: String): JsonObject? = this[key].obj()
fun JsonObject.a(key: String): JsonArray? = this[key].arr()

fun jsonOf(vararg pairs: Pair<String, Any?>): JsonObject = buildJsonObject {
    for ((k, v) in pairs) put(k, toJson(v))
}

fun toJson(v: Any?): JsonElement = when (v) {
    null -> JsonNull
    is JsonElement -> v
    is String -> JsonPrimitive(v)
    is Number -> JsonPrimitive(v)
    is Boolean -> JsonPrimitive(v)
    is Map<*, *> -> buildJsonObject { v.forEach { (k, x) -> put(k.toString(), toJson(x)) } }
    is Iterable<*> -> buildJsonArray { v.forEach { add(toJson(it)) } }
    is Array<*> -> buildJsonArray { v.forEach { add(toJson(it)) } }
    else -> error("can't turn ${v::class} into JSON")
}

/** A JMAP result reference (`#ids` back-reference). */
fun resultOf(callId: String, name: String, path: String): JsonObject =
    jsonOf("resultOf" to callId, "name" to name, "path" to path)

/** RFC 3339 UTC date for JMAP (`2026-12-03T10:00:00Z`). */
fun utcDate(unixSeconds: Long): String =
    java.time.Instant.ofEpochSecond(unixSeconds).toString()

fun parseUtc(s: String?): Long? = s?.let {
    runCatching { java.time.OffsetDateTime.parse(it).toEpochSecond() }.getOrNull()
}
