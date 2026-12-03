package dev.tern.core.calendar

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.OffsetDateTime

/** JSON text → element (the tests' `json!`). */
fun j(s: String): JsonElement = Json.parseToJsonElement(s)

fun jo(s: String): JsonObject = j(s) as JsonObject

/** RFC 3339 → unix seconds. */
fun ts(s: String): Long = OffsetDateTime.parse(s).toEpochSecond()

/** `v` with top-level `key` set. */
fun JsonElement.set(key: String, value: JsonElement): JsonObject = (this as JsonObject).with(key, value)

fun JsonElement.remove(key: String): JsonObject = (this as JsonObject).without(key)

val NULL: JsonElement = JsonNull

fun str(s: String): JsonElement = JsonPrimitive(s)
fun num(n: Long): JsonElement = JsonPrimitive(n)
val TRUE: JsonElement = JsonPrimitive(true)
