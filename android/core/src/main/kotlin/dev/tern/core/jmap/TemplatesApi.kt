package dev.tern.core.jmap

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Port of `tern_jmap::templates`: templates ("quick replies") live on the server
 * so every device has them: emails in a top-level folder named "Templates" (no
 * standard role), created on demand. Subject = template name, body = one
 * text/html part.
 */

/** The folder's name (there is no JMAP role for templates). */
const val TEMPLATES_FOLDER = "Templates"

/** Most templates listed (they are few; this only bounds the request). */
private const val MAX_TEMPLATES = 200

/** A reusable piece of text (`tern_core::Template`). */
@Serializable
data class Template(val id: String, val name: String, val html: String)

private fun templateError(r: JsonObject, list: String, what: String): JmapException.Rejected? {
    val e = r.o(list)?.values?.firstOrNull()?.obj() ?: return null
    return JRaw.refused(e.s("type"), "$what: ${e.s("description") ?: e.s("type") ?: "refused"}")
}

/** `(type, value)` of an `Email/get` result's `htmlBody` / `textBody` parts. */
private fun bodyParts(email: JsonObject, key: String): List<Pair<String, String>> =
    email.a(key).orEmpty().mapNotNull { it.obj() }.mapNotNull { p ->
        val part = p.s("partId") ?: return@mapNotNull null
        val value = email.o("bodyValues")?.o(part)?.s("value") ?: return@mapNotNull null
        (p.s("type") ?: "text/plain").lowercase() to value
    }

/** The HTML of an `Email/get` result's body (text parts become paragraphs). */
internal fun templateBodyHtml(email: JsonObject): String {
    val list = bodyParts(email, "htmlBody").ifEmpty { bodyParts(email, "textBody") }
    return list.joinToString("") { (type, v) -> if (type == "text/html") v else textHtml(v) }
}

/** Plain text as escaped paragraphs (a template written as text elsewhere). */
private fun textHtml(text: String): String = text.split("\n\n").joinToString("") { p ->
    "<p>" + p.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>") + "</p>"
}

/** The templates folder's id, creating it when `create` is set. */
suspend fun JmapClient.templatesMailbox(create: Boolean): String? {
    JRaw.mailboxes(this).firstOrNull {
        it.parentId == null && it.role == null && it.name.equals(TEMPLATES_FOLDER, ignoreCase = true)
    }?.let { return it.id }
    if (!create) return null
    val r = JRaw.call(
        this, listOf(Cap.MAIL), "Mailbox/set",
        jsonOf("accountId" to JRaw.account(this), "create" to mapOf("tpl" to mapOf("name" to TEMPLATES_FOLDER, "parentId" to null))),
    )
    r.o("created")?.o("tpl")?.s("id")?.let { return it }
    // Created meanwhile by another device?
    r.o("notCreated")?.o("tpl")?.s("existingId")?.let { return it }
    throw templateError(r, "notCreated", "the Templates folder couldn't be created")
        ?: JmapException.Protocol("Mailbox/set created nothing")
}

/** Every template, by name. */
suspend fun JmapClient.templates(): List<Template> {
    val folder = templatesMailbox(false) ?: return emptyList()
    val account = JRaw.account(this)
    val r = JRaw.calls(
        this, listOf(Cap.MAIL),
        "Email/query" to jsonOf("accountId" to account, "filter" to mapOf("inMailbox" to folder), "limit" to MAX_TEMPLATES),
        "Email/get" to jsonOf(
            "accountId" to account,
            "properties" to listOf("id", "subject", "htmlBody", "textBody", "bodyValues"),
            "fetchHTMLBodyValues" to true, "fetchTextBodyValues" to true,
            "#ids" to resultOf("c0", "Email/query", "/ids"),
        ),
    )
    return r[1].a("list").orEmpty().mapNotNull { it.obj() }.mapNotNull { e ->
        Template(id = e.s("id") ?: return@mapNotNull null, name = (e.s("subject") ?: "").trim(), html = templateBodyHtml(e))
    }.sortedBy { it.name.lowercase() }
}

/**
 * Save `html` (already sanitized) as template `name`, replacing the templates in
 * `replace` (e.g. an older one of the same name).
 */
suspend fun JmapClient.saveTemplate(name: String, html: String, replace: List<String>): Template {
    val folder = templatesMailbox(true) ?: throw JmapException.Protocol("no Templates folder")
    val args = linkedMapOf<String, Any?>(
        "accountId" to JRaw.account(this),
        "create" to mapOf(
            "t" to mapOf(
                "mailboxIds" to mapOf(folder to true),
                "keywords" to mapOf("\$seen" to true),
                "subject" to name,
                "htmlBody" to listOf(mapOf("partId" to "html", "type" to "text/html")),
                "bodyValues" to mapOf("html" to mapOf("value" to html)),
            ),
        ),
    )
    if (replace.isNotEmpty()) args["destroy"] = replace
    val r = JRaw.call(this, listOf(Cap.MAIL), "Email/set", toJson(args) as JsonObject)
    templateError(r, "notCreated", "the template couldn't be saved")?.let { throw it }
    val id = r.o("created")?.o("t")?.s("id") ?: throw JmapException.Protocol("Email/set created nothing")
    return Template(id, name, html)
}

suspend fun JmapClient.deleteTemplate(id: String) {
    val r = JRaw.call(this, listOf(Cap.MAIL), "Email/set", jsonOf("accountId" to JRaw.account(this), "destroy" to listOf(id)))
    when (r.o("notDestroyed")?.o(id)?.s("type")) {
        null, "notFound" -> Unit
        else -> throw templateError(r, "notDestroyed", "the template couldn't be deleted") ?: JmapException.Protocol("Email/set")
    }
}
