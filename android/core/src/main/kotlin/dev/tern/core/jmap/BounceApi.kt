package dev.tern.core.jmap

/**
 * Port of `tern_jmap::bounce`: finding the message a bounce returned. Stalwart
 * v1.2 (verified) answers a `header: ["Message-ID", …]` filter with nothing, so
 * the subject is searched and the exact Message-ID compared.
 */

/** (email id, thread id) of the message with this Message-ID (without <>). */
suspend fun JmapClient.findByMessageId(subject: String, messageId: String): Pair<String, String>? {
    val account = JRaw.account(this)
    val r = JRaw.calls(
        this, listOf(Cap.MAIL),
        "Email/query" to jsonOf(
            "accountId" to account, "filter" to mapOf("subject" to subject),
            "sort" to listOf(mapOf("property" to "receivedAt", "isAscending" to false)), "limit" to 50,
        ),
        "Email/get" to jsonOf(
            "accountId" to account, "#ids" to resultOf("c0", "Email/query", "/ids"),
            "properties" to listOf("messageId", "threadId"),
        ),
    )
    return r[1].a("list").orEmpty().mapNotNull { it.obj() }.firstNotNullOfOrNull { e ->
        val same = JRaw.strings(e["messageId"]).any { it.equals(messageId, ignoreCase = true) }
        if (!same) null else {
            val id = e.s("id")
            val thread = e.s("threadId")
            if (id != null && thread != null) id to thread else null
        }
    }
}
