package dev.tern.core.jmap

import dev.tern.core.mail.SearchQuery
import kotlinx.serialization.json.JsonObject

/** Port of `tern_jmap::search_filter`: the JMAP Email filter for a search (every part must match). */
fun searchFilter(q: SearchQuery, mailbox: String?): JsonObject {
    val all = mutableListOf<JsonObject>()
    q.text.forEach { all += jsonOf("text" to it) }
    q.from.forEach { all += jsonOf("from" to it) }
    q.to.forEach { all += jsonOf("to" to it) }
    q.subject.forEach { all += jsonOf("subject" to it) }
    if (q.hasAttachment) all += jsonOf("hasAttachment" to true)
    when (q.seen) {
        true -> all += jsonOf("hasKeyword" to "\$seen")
        false -> all += jsonOf("notKeyword" to "\$seen")
        null -> Unit
    }
    if (q.flagged) all += jsonOf("hasKeyword" to "\$flagged")
    q.labels.forEach { all += jsonOf("hasKeyword" to it) }
    q.before?.let { all += jsonOf("before" to utcDate(it)) }
    q.after?.let { all += jsonOf("after" to utcDate(it)) }
    mailbox?.let { all += jsonOf("inMailbox" to it) }
    if (q.anyFrom.isNotEmpty()) all += jsonOf("operator" to "OR", "conditions" to q.anyFrom.map { jsonOf("from" to it) })
    if (q.anyParty.isNotEmpty()) all += jsonOf("operator" to "OR", "conditions" to q.anyParty.flatMap {
        listOf(jsonOf("from" to it), jsonOf("to" to it), jsonOf("cc" to it))
    })
    return jsonOf("operator" to "AND", "conditions" to all)
}
