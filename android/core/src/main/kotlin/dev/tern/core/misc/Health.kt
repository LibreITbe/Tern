package dev.tern.core.misc

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Port of `tern_core::health`: "My server" health checks, the pure parts (no network).
 * The app gathers the inputs (session, TLS handshake, DNS-over-HTTPS answers, Stalwart's
 * management API) and these functions judge them.
 *
 * Findings carry a `code` that the UI words (and translates) plus raw details (records,
 * host names), never sentences built here.
 */

/** How a check came out (the UI's status dots). Ordered: ok < info < warning < problem. */
@Serializable
enum class Level {
    @SerialName("ok") OK,

    /** Neutral information (nothing to fix). */
    @SerialName("info") INFO,
    @SerialName("warning") WARNING,
    @SerialName("problem") PROBLEM,
}

/** One result: a code the UI words, plus raw details (records, names). */
@Serializable
data class Finding(
    val level: Level,
    val code: String,
    val detail: String? = null,
) {
    fun with(detail: String): Finding = copy(detail = detail)
}

/** Days from 1970-01-01 to a civil date (Howard Hinnant's algorithm). */
internal fun daysFromCivil(y0: Long, m: Long, d: Long): Long {
    val y = if (m <= 2) y0 - 1 else y0
    val era = Math.floorDiv(y, 400L)
    val yoe = y - era * 400
    val mp = (m + 9) % 12
    val doy = (153 * mp + 2) / 5 + d - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return era * 146_097 + doe - 719_468
}
