package dev.tern.core.calendar

import dev.tern.core.jmap.str
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Port of `tern_calendar::task`: tasks (JSCalendar `@type: "Task"`, RFC 8984 §5.2).
// Stalwart keeps them in the calendars, next to events (and serves them to CalDAV as
// VTODO).

/** The part of a task Tern shows and edits. */
@Serializable
data class Task(
    /** Server id (empty for a new task). */
    val id: String = "",
    val calendarId: String = "",
    val title: String = "",
    /** Local date-time "YYYY-MM-DDTHH:MM:SS" (in `timeZone`, or floating). */
    val due: String? = null,
    val timeZone: String? = null,
    val done: Boolean = false,
    val description: String = "",
)

fun isTask(v: JsonElement?): Boolean = v["@type"].isStr("Task")

fun taskFromJson(v: JsonElement?): Task = Task(
    id = v["id"].str() ?: "",
    calendarId = v["calendarIds"].asObj()?.firstKey() ?: "",
    title = v["title"].str() ?: "",
    due = v["due"].str(),
    timeZone = v["timeZone"].str(),
    done = v["progress"].isStr("completed"),
    description = v["description"].str() ?: "",
)

/** `Task/set`-style create object for a new task. */
fun cardForNewTask(t: Task, calendarId: String): JsonObject {
    val v = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
    v["@type"] = JsonPrimitive("Task")
    v["calendarIds"] = JsonObject(mapOf(calendarId to JsonPrimitive(true)))
    v["title"] = JsonPrimitive(t.title.trim())
    if (t.due != null) {
        v["due"] = JsonPrimitive(t.due)
        if (t.timeZone != null) v["timeZone"] = JsonPrimitive(t.timeZone)
    }
    if (t.description.trim().isNotEmpty()) v["description"] = JsonPrimitive(t.description)
    if (t.done) v["progress"] = JsonPrimitive("completed")
    return JsonObject(v)
}

/** Patch of what changed between the server's task and the edited one. */
fun taskPatch(server: JsonElement?, t: Task): JsonObject {
    val old = taskFromJson(server)
    val p = LinkedHashMap<String, JsonElement>()
    if (old.title != t.title.trim()) p["title"] = JsonPrimitive(t.title.trim())
    if (old.due != t.due) p["due"] = t.due?.let { JsonPrimitive(it) } ?: JsonNull
    if (old.due != t.due || old.timeZone != t.timeZone) {
        p["timeZone"] = (if (t.due != null) t.timeZone else null)?.let { JsonPrimitive(it) } ?: JsonNull
    }
    if (old.description != t.description) {
        p["description"] = if (t.description.trim().isEmpty()) JsonNull else JsonPrimitive(t.description)
    }
    if (old.done != t.done) p["progress"] = JsonPrimitive(if (t.done) "completed" else "needs-action")
    return JsonObject(p)
}
