package dev.tern.core.mail

import kotlinx.serialization.Serializable

/*
 * Port of `tern_core::spam`. Stalwart's spam verdict, as it records it in headers it
 * prepends (verified, v1.2): `X-Spam-Status: Yes|No`, `X-Spam-Score: spam, score=11.00`
 * and `X-Spam-Result: RULE (points), …`. Only the topmost of each is trusted: copies
 * further down came with the message and may be forged.
 */

/** A rule that added points, e.g. `BAYES_SPAM` `5.10`. (A `(name, points)` tuple in Rust.) */
@Serializable
data class SpamRule(val name: String, val points: String)

@Serializable
data class SpamInfo(
    /** The server's verdict. */
    val spam: Boolean,
    /** Its score as written (e.g. "11.00"). */
    val score: String? = null,
    /** The rules that added points, highest first (at most 8). */
    val rules: List<SpamRule> = emptyList(),
)

/** What Rust's `f64::from_str` accepts. */
private val FLOAT = Regex("^[+-]?(?:(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?|inf|infinity|nan)$", RegexOption.IGNORE_CASE)

private fun parseFloat(s: String): Double? = if (FLOAT.matches(s)) {
    when (s.trimStart('+', '-').lowercase()) {
        "inf", "infinity" -> if (s.startsWith('-')) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
        "nan" -> Double.NaN
        else -> s.toDouble()
    }
} else {
    null
}

/** From the topmost `X-Spam-Status`, `X-Spam-Score`, `X-Spam-Result` (any may be absent). */
fun spamInfo(status: String?, score: String?, result: String?): SpamInfo? {
    if (status == null && score == null) return null
    val scoreText = score?.trim() ?: ""
    val spam = status?.trim()?.eqIgnoreAsciiCase("yes") == true || scoreText.asciiLower().startsWith("spam")
    val at = scoreText.indexOf("score=")
    val parsedScore = if (at >= 0) {
        scoreText.substring(at + "score=".length).split(',', ' ', ';').first()
    } else {
        null
    }?.takeIf { parseFloat(it) != null }
    val rules = (result ?: "").split(',').mapNotNull { r ->
        val t = r.trim()
        val open = t.indexOf('(')
        if (open < 0) return@mapNotNull null
        val name = t.substring(0, open)
        val points = t.substring(open + 1).trimEnd(')').trim()
        val value = parseFloat(points) ?: return@mapNotNull null
        if (value != 0.0) Triple(name.trim(), points, value) else null
    }
        .sortedWith { a, b -> Math.abs(b.third).compareTo(Math.abs(a.third)) }
        .take(8)
        .map { SpamRule(it.first, it.second) }
    return SpamInfo(spam = spam, score = parsedScore, rules = rules)
}
