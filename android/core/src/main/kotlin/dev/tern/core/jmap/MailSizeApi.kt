package dev.tern.core.jmap

/**
 * Port of `JmapClient::mail_size` (raw.rs): the size of all mail in the account, for the
 * storage line when the server sets no limit. Paged `Email/query` + `Email/get` (size)
 * by back-reference, several pages per request.
 */
private const val SIZE_PAGE = 1000L
private const val SIZE_PAGES_PER_REQUEST = 4L
private const val SIZE_MAX_EMAILS = 2_000_000L

/** Progress of [mailSize]: emails counted so far, their bytes (`SizeWalk`). */
internal class SizeWalk(var page: Long) {
    var covered = 0L
    var bytes = 0L
    var done = false

    /**
     * One request's (query, get) pairs, pages starting at `covered`, `covered + page`, …
     * A short page ends the walk unless the query's `total` says there's more (the server
     * capped the page size): then continue from there with that smaller page and drop the
     * request's later pages (they started at the wrong positions).
     */
    fun add(pairs: List<Pair<kotlinx.serialization.json.JsonObject, kotlinx.serialization.json.JsonObject>>) {
        for ((query, get) in pairs) {
            val n = query.a("ids")?.size?.toLong() ?: 0L
            bytes += get.a("list").orEmpty().sumOf { it.obj()?.l("size") ?: 0L }
            covered += n
            if (n < page) {
                val more = (query.l("total") ?: 0L) > covered
                if (n == 0L || !more) done = true else page = n
                return
            }
        }
    }
}

/** Bytes of all mail (null for shared accounts). */
suspend fun JmapClient.mailSize(): Long? {
    if (isShared) return null
    val session = session ?: connect()
    val account = JRaw.account(this)
    val maxCalls = (session.capabilities[Cap.CORE]?.l("maxCallsInRequest") ?: 2L)
    val walk = SizeWalk(minOf(SIZE_PAGE, session.maxObjectsInGet.toLong()).coerceAtLeast(1))
    val perRequest = minOf(SIZE_PAGES_PER_REQUEST, maxCalls / 2).coerceAtLeast(1)
    while (!walk.done && walk.covered < SIZE_MAX_EMAILS) {
        val pairs = ArrayList<Pair<Call, Call>>()
        val r = request(listOf(Cap.CORE, Cap.MAIL)) {
            for (k in 0 until perRequest) {
                val q = call("Email/query", jsonOf(
                    "accountId" to account, "position" to walk.covered + k * walk.page, "limit" to walk.page, "calculateTotal" to true,
                ))
                val g = call("Email/get", jsonOf("accountId" to account, "#ids" to q.ref("/ids"), "properties" to listOf("size")))
                pairs += q to g
            }
        }
        walk.add(pairs.map { (q, g) -> r[q] to r[g] })
    }
    return walk.bytes
}
