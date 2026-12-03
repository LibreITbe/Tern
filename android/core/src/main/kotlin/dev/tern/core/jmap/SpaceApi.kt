package dev.tern.core.jmap

/**
 * Attachments from one sender term (an address, or a domain: Stalwart matches the
 * `from` filter as text) outside `exclude` (Trash, Junk), newest first: the desktop's
 * `listAttachments(null, "from:<term>")` for a space's documents and a meeting's
 * attachments. `Email/query` + `Email/get` (back-reference) in one request.
 */
suspend fun JmapClient.attachmentsFrom(term: String, exclude: List<String>, limit: Int): List<AttachmentItem> {
    val account = JRaw.account(this)
    val filter = linkedMapOf<String, Any?>("hasAttachment" to true, "from" to term)
    if (exclude.isNotEmpty()) filter["inMailboxOtherThan"] = exclude
    val r = JRaw.calls(
        this, listOf(Cap.MAIL),
        "Email/query" to jsonOf(
            "accountId" to account, "filter" to filter,
            "sort" to listOf(mapOf("property" to "receivedAt", "isAscending" to false)),
            "position" to 0, "limit" to limit,
        ),
        "Email/get" to jsonOf(
            "accountId" to account, "#ids" to resultOf("c0", "Email/query", "/ids"),
            "properties" to listOf("id", "threadId", "mailboxIds", "from", "subject", "receivedAt", "attachments"),
            "bodyProperties" to listOf("partId", "blobId", "size", "name", "type", "disposition", "cid"),
        ),
    )
    return pageFromEmails(JRaw.strings(r[0]["ids"]), r[1].a("list").orEmpty().mapNotNull { it.obj() }).second
}
