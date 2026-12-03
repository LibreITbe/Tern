package dev.tern.core.filters

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Port of `tern_core::filters`: mail filters and the out-of-office reply, as
 * edited in Tern, and the Sieve script (RFC 5228) generated from them.
 *
 * Tern owns one script ("tern"). It starts with a comment line holding the rules
 * as JSON, so Tern reads back exactly what it wrote (it never parses Sieve).
 * Actions run in a fixed order per rule: flags first (they apply to the following
 * fileinto/keep), then forwarding, then moving, then stop.
 *
 * The JSON is the same as the desktop app's (serde): every field written, `null`
 * for absent dates, actions tagged by `type`.
 */

/** Name of the script Tern manages on the server. */
const val SCRIPT_NAME = "tern"
internal const val MARKER = "# tern-filters: "

/** The JSON of the script's first line (and of the settings screen). */
val FiltersJson: Json = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
    classDiscriminator = "type"
}

@Serializable
data class Vacation(
    val enabled: Boolean = false,
    /** First and last day (YYYY-MM-DD, UTC), both optional. */
    val fromDate: String? = null,
    val toDate: String? = null,
    val subject: String = "",
    val text: String = "",
)

@Serializable
enum class Field {
    @SerialName("from") FROM,
    /** To or Cc. */
    @SerialName("to") TO,
    @SerialName("subject") SUBJECT,
    /** The message text (Sieve `body`). */
    @SerialName("body") BODY,
}

@Serializable
enum class Op {
    @SerialName("contains") CONTAINS,
    @SerialName("notContains") NOT_CONTAINS,
    @SerialName("is") IS,
    @SerialName("isNot") IS_NOT,
}

@Serializable
data class Condition(val field: Field, val op: Op, val value: String)

@Serializable
sealed class Action {
    /** Move to a folder (by id, so renames don't break it; the name is a fallback). */
    @Serializable @SerialName("move")
    data class Move(val mailboxId: String, val mailboxName: String) : Action()

    @Serializable @SerialName("markRead")
    data object MarkRead : Action()

    @Serializable @SerialName("flag")
    data object Flag : Action()

    /** Forward a copy (`keep`) or forward only. */
    @Serializable @SerialName("forward")
    data class Forward(val address: String, val keep: Boolean) : Action()

    /** Move to Trash. */
    @Serializable @SerialName("delete")
    data object Delete : Action()

    /** Don't apply later rules. */
    @Serializable @SerialName("stop")
    data object Stop : Action()
}

@Serializable
data class Rule(
    val name: String = "",
    val enabled: Boolean = true,
    /** Any condition matches (instead of all). */
    val any: Boolean = false,
    val conditions: List<Condition> = emptyList(),
    val actions: List<Action> = emptyList(),
) {
    /** A rule does something only with a condition and an action. */
    fun isComplete(): Boolean = conditions.any { it.value.isNotBlank() } && actions.isNotEmpty()
}

@Serializable
data class Filters(
    val rules: List<Rule> = emptyList(),
    val vacation: Vacation = Vacation(),
    /** Hand-written Sieve appended after the rules (advanced). */
    val extra: String = "",
    /** First-time senders wait in a Screener folder; blocked senders go to Trash. */
    val screener: Screener = Screener(),
    /** Masked addresses (`you+tag@…`); switched-off ones go to Trash. */
    val masked: List<MaskedAddress> = emptyList(),
) {
    /**
     * Whether a script is needed at all (otherwise the server's standard
     * out-of-office setting is enough).
     */
    fun needsScript(): Boolean =
        rules.any { it.enabled && it.isComplete() } ||
            extra.isNotBlank() ||
            screener.needsScript() ||
            masked.any { it.blocked }

    /**
     * `rule` added at the end unless an enabled rule with the same conditions and
     * actions is already there (then null).
     */
    fun addRuleOnce(rule: Rule): Filters? {
        val same = rules.any { r ->
            r.enabled && r.any == rule.any && r.conditions == rule.conditions && r.actions == rule.actions
        }
        return if (same) null else copy(rules = rules + rule)
    }
}

/**
 * "Always … mail from `address`" (from the reader or the message list): one rule
 * matching the sender's address exactly (not the display name). Null unless
 * `address` is one address and `action` is a move, mark read or delete.
 */
fun senderRule(name: String, address: String, action: Action): Rule? {
    val a = address.trim().lowercase()
    val one = parseAddressList(a) ?: return null
    if (one.size != 1 || !a.contains('@')) return null
    if (action !is Action.Move && action != Action.MarkRead && action != Action.Delete) return null
    return Rule(
        name = name.trim(),
        enabled = true,
        any = false,
        conditions = listOf(Condition(Field.FROM, Op.IS, a)),
        actions = listOf(action),
    )
}

/** Problems the user has to fix before saving (null: fine). */
fun validate(filters: Filters): String? {
    for ((i, r) in filters.rules.withIndex()) {
        val name = r.name.trim().ifEmpty { "Rule ${i + 1}" }
        if (r.conditions.all { it.value.isBlank() }) return "$name: add a condition"
        if (r.actions.isEmpty()) return "$name: choose what to do"
        for (a in r.actions) {
            if (a is Action.Move && a.mailboxId.isEmpty()) return "$name: choose a folder"
            if (a is Action.Forward && parseAddressList(a.address)?.size != 1) {
                return "$name: not a valid email address: ${a.address}"
            }
        }
    }
    val v = filters.vacation
    if (v.enabled && v.text.isBlank()) return "Out of office: write the reply text"
    for (d in listOfNotNull(v.fromDate, v.toDate)) {
        // Compared as text (here and in Sieve): exactly YYYY-MM-DD.
        if (d.length != 10 || parseDay(d) == null) return "Out of office: not a date (YYYY-MM-DD): $d"
    }
    if (v.fromDate != null && v.toDate != null && v.fromDate > v.toDate) {
        return "Out of office: the last day is before the first"
    }
    val s = filters.screener
    for (e in s.allowed + s.blocked) {
        if (senderEntry(e) == null) return "Screener: not an address or domain: $e"
    }
    val seen = HashSet<String>()
    for (m in filters.masked) {
        val tag = maskedTag(m.tag) ?: return "Masked address: not a valid tag: ${m.tag}"
        if (!seen.add(tag)) return "Masked address: used twice: ${m.tag}"
    }
    return null
}

/** A Sieve quoted string. */
internal fun quote(s: String): String {
    val out = StringBuilder(s.length + 2)
    out.append('"')
    for (ch in s) {
        when (ch) {
            '"', '\\' -> out.append('\\').append(ch)
            '\r' -> {}
            else -> out.append(ch)
        }
    }
    out.append('"')
    return out.toString()
}

internal fun stringList(items: List<String>): String = items.joinToString(", ", "[", "]") { quote(it) }

internal class Requires {
    var envelope = false
    var subaddress = false
    var fileinto = false
    var mailboxid = false
    var specialUse = false
    var flags = false
    var copy = false
    var body = false
    var vacation = false
    var date = false
    var variables = false

    fun line(): String? {
        val list = listOf(
            body to "body",
            copy to "copy",
            date to "date",
            envelope to "envelope",
            fileinto to "fileinto",
            flags to "imap4flags",
            mailboxid to "mailboxid",
            date to "relational",
            specialUse to "special-use",
            subaddress to "subaddress",
            vacation to "vacation",
            variables to "variables",
        ).filter { it.first }.map { it.second }
        return if (list.isEmpty()) null else "require ${stringList(list)};"
    }
}

private fun test(c: Condition, req: Requires): String? {
    val value = c.value.trim()
    if (value.isEmpty()) return null
    val (negate, matcher) = when (c.op) {
        Op.CONTAINS -> false to ":contains"
        Op.NOT_CONTAINS -> true to ":contains"
        Op.IS -> false to ":is"
        Op.IS_NOT -> true to ":is"
    }
    val t = when (c.field) {
        // "is" compares the address only; "contains" also sees the display name.
        Field.FROM -> if (matcher == ":is") "address :all :is \"from\" ${quote(value)}"
        else "header :contains \"from\" ${quote(value)}"
        Field.TO -> if (matcher == ":is") "address :all :is [\"to\", \"cc\"] ${quote(value)}"
        else "header :contains [\"to\", \"cc\"] ${quote(value)}"
        Field.SUBJECT -> "header $matcher \"subject\" ${quote(value)}"
        Field.BODY -> {
            req.body = true
            "body :text $matcher ${quote(value)}"
        }
    }
    return if (negate) "not $t" else t
}

private fun rank(a: Action): Int = when (a) {
    Action.MarkRead, Action.Flag -> 0
    is Action.Forward -> 1
    is Action.Move, Action.Delete -> 2
    Action.Stop -> 3
}

/**
 * `markFiled`: rules that file the mail (or forward it away) set a variable, so
 * the screener leaves it alone.
 */
private fun ruleBlock(rule: Rule, req: Requires, markFiled: Boolean): String? {
    if (!rule.enabled || !rule.isComplete()) return null
    val tests = rule.conditions.mapNotNull { test(it, req) }
    val cond = if (tests.size == 1) tests[0]
    else "${if (rule.any) "anyof" else "allof"}(${tests.joinToString(", ")})"
    // Flags, then forwarding, then filing, then stop (a stable sort, like Rust's).
    val actions = rule.actions.sortedBy(::rank)
    val body = actions.map { a ->
        when (a) {
            Action.MarkRead -> { req.flags = true; "addflag \"\\\\Seen\";" }
            Action.Flag -> { req.flags = true; "addflag \"\\\\Flagged\";" }
            is Action.Forward -> if (a.keep) {
                req.copy = true
                "redirect :copy ${quote(a.address.trim())};"
            } else {
                "redirect ${quote(a.address.trim())};"
            }
            is Action.Move -> {
                req.fileinto = true
                req.mailboxid = true
                "fileinto :mailboxid ${quote(a.mailboxId)} ${quote(a.mailboxName)};"
            }
            Action.Delete -> {
                req.fileinto = true
                req.specialUse = true
                "fileinto :specialuse \"\\\\Trash\" \"Trash\";"
            }
            Action.Stop -> "stop;"
        }
    }.toMutableList()
    val files = actions.any { it is Action.Move || it == Action.Delete || (it is Action.Forward && !it.keep) }
    if (markFiled && files) {
        req.variables = true
        val at = body.indexOf("stop;").let { if (it < 0) body.size else it }
        body.add(at, "set \"$FILED_VAR\" \"1\";")
    }
    val label = rule.name.replace('\n', ' ').replace('\r', ' ').trim().ifEmpty { "Rule" }
    return "# $label\nif $cond {\n${body.joinToString("\n") { "    $it" }}\n}"
}

private fun vacationBlock(v: Vacation, ownAddresses: List<String>, req: Requires): String? {
    if (!v.enabled || v.text.isBlank()) return null
    req.vacation = true
    val tests = mutableListOf(
        // Never answer mailing lists, bulk mail or other robots.
        "not exists [\"list-id\", \"list-unsubscribe\", \"auto-submitted\"]",
        "not header :contains \"precedence\" [\"list\", \"bulk\", \"junk\"]",
    )
    v.fromDate?.let {
        req.date = true
        tests += "currentdate :value \"ge\" \"date\" ${quote(it)}"
    }
    v.toDate?.let {
        req.date = true
        tests += "currentdate :value \"le\" \"date\" ${quote(it)}"
    }
    var args = ":days 3"
    if (v.subject.isNotBlank()) args += " :subject ${quote(v.subject.trim())}"
    if (ownAddresses.isNotEmpty()) args += " :addresses ${stringList(ownAddresses)}"
    return "# Out of office\nif allof(${tests.joinToString(", ")}) {\n    vacation $args ${quote(v.text.trim())};\n}"
}

/** The complete script without known people (see [sieveScriptWith]). */
fun sieveScript(filters: Filters, ownAddresses: List<String>): String =
    sieveScriptWith(filters, ownAddresses, emptyList())

/**
 * The complete script. `ownAddresses` are the account's sending addresses (the
 * out-of-office reply only answers mail sent to them; the screener lets them
 * in). `known`: people the screener lets in besides the allow-list (contacts,
 * people written to), not stored in the JSON.
 *
 * Order: blocked senders and switched-off masked addresses (Trash, nothing else
 * runs, no out-of-office reply), out of office, the rules (a rule that files or
 * stops wins over the screener), the screener, then the hand-written part.
 */
fun sieveScriptWith(filters: Filters, ownAddresses: List<String>, known: List<String>): String {
    val req = Requires()
    val blocked = blockBlock(filters.screener, req)
    val masked = maskedBlock(filters.masked, req)
    val vacation = vacationBlock(filters.vacation, ownAddresses, req)
    val screen = screenBlock(filters.screener, known, ownAddresses, req)
    val rules = filters.rules.mapNotNull { ruleBlock(it, req, screen != null) }
    // The extra part declares its own `require`s; Sieve allows several.
    val json = FiltersJson.encodeToString(Filters.serializer(), filters)
    val out = StringBuilder(
        "$MARKER$json\n# Generated by Tern. Edit the filters in Tern: changes made here are replaced.\n"
    )
    req.line()?.let { out.append(it).append('\n') }
    val extra = filters.extra.trim()
    // `require` must come first, so hoist the extra part's require lines.
    val (extraRequires, extraBody) = extra.rustLines().partition { it.trimStart().startsWith("require ") }
    for (l in extraRequires) out.append(l.trim()).append('\n')
    for (block in listOfNotNull(blocked, masked, vacation) + rules + listOfNotNull(screen)) {
        out.append('\n').append(block).append('\n')
    }
    val body = extraBody.joinToString("\n")
    if (body.isNotBlank()) {
        out.append("\n# Extra (written by hand)\n").append(body.trim()).append('\n')
    }
    return out.toString()
}

/**
 * [sieveScriptWith] within `maxSize` bytes (the server's limit): known people are
 * dropped from the end of the list (callers put the most relevant first) until it
 * fits. Returns the script and how many known people it holds.
 */
fun sieveScriptFitting(
    filters: Filters,
    ownAddresses: List<String>,
    known: List<String>,
    maxSize: Int,
): Pair<String, Int> {
    var n = known.size
    while (true) {
        val script = sieveScriptWith(filters, ownAddresses, known.subList(0, n))
        val size = script.utf8Size
        if (size <= maxSize || n == 0) return script to n
        // Each entry costs its length plus quotes and ", ".
        val over = size - maxSize
        var freed = 0
        while (n > 0 && freed < over) {
            n -= 1
            freed += known[n].utf8Size + 4
        }
    }
}

/** The filters stored in a script Tern wrote (null for other scripts). */
fun filtersFromScript(script: String): Filters? {
    val first = script.rustLines().firstOrNull() ?: return null
    if (!first.startsWith(MARKER)) return null
    return runCatching { FiltersJson.decodeFromString(Filters.serializer(), first.removePrefix(MARKER)) }.getOrNull()
}
