@file:OptIn(ExperimentalSerializationApi::class)

package dev.tern.core.misc

import dev.tern.core.model.EmailSummary
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

/* Port of `tern_core::ops`: user actions on emails, as stored in the offline operation queue. */

/** Where a move goes. A role target (e.g. archive) is resolved to a mailbox when the
 *  operation is replayed, creating the mailbox if the server has none. */
@Serializable
@JsonClassDiscriminator("kind")
sealed class MailboxTarget {
    @Serializable @SerialName("id")
    data class Id(val id: String) : MailboxTarget()

    @Serializable @SerialName("role")
    data class Role(val role: String, val name: String) : MailboxTarget()
}

/** One queued change, replayed with `Email/set`. */
@Serializable
@JsonClassDiscriminator("type")
sealed class EmailOp {
    abstract val emailIds: List<String>

    /** Set or clear a keyword (`$seen`, `$flagged`, ...). */
    @Serializable @SerialName("setKeyword")
    data class SetKeyword(override val emailIds: List<String>, val keyword: String, val value: Boolean) : EmailOp()

    /** Remove from `from` and add to `to`. */
    @Serializable @SerialName("move")
    data class Move(override val emailIds: List<String>, val from: String, val to: MailboxTarget) : EmailOp()

    /** Delete permanently. */
    @Serializable @SerialName("destroy")
    data class Destroy(override val emailIds: List<String>) : EmailOp()

    /** Short human description for error messages. */
    fun describe(): String {
        val n = emailIds.size
        val what = if (n == 1) "message" else "$n messages"
        return when (this) {
            is SetKeyword -> when {
                keyword == "\$seen" && value -> "mark $what as read"
                keyword == "\$seen" -> "mark $what as unread"
                keyword == "\$flagged" && value -> "flag $what"
                keyword == "\$flagged" -> "unflag $what"
                value && keyword.startsWith(SNOOZE_PREFIX_STANDIN) -> "snooze $what"
                value -> "set $keyword on $what"
                else -> "clear $keyword on $what"
            }
            is Move -> when (to) {
                is MailboxTarget.Role -> "move $what to ${to.name}"
                is MailboxTarget.Id -> "move $what"
            }
            is Destroy -> "delete $what permanently"
        }
    }

    /**
     * The operations that undo this one, given its emails as they were before it (`before`,
     * the queue snapshot) and the mailbox id a move's target resolved to. `null` when it
     * can't be undone: a permanent delete, or a move whose target mailbox isn't known yet.
     *
     * A move is undone per email: it leaves the target only if it wasn't there before, and
     * goes back to `from` if it was there (labels the email has elsewhere are untouched). A
     * keyword goes back to each email's previous value (keywords the cache doesn't keep,
     * such as the snooze time, are assumed to have been absent).
     */
    fun inverse(before: List<EmailSummary>, target: String?): List<EmailOp>? {
        fun find(id: String) = before.firstOrNull { it.id == id }
        return when (this) {
            is Destroy -> null
            is SetKeyword -> {
                fun had(e: EmailSummary): Boolean? = when {
                    keyword == "\$seen" -> e.seen
                    keyword == "\$flagged" -> e.flagged
                    keyword == "\$answered" -> e.answered
                    keyword == FOLLOW_UP_STANDIN -> e.followUp
                    isCachedKeywordStandIn(keyword) -> e.labels.any { it.equals(keyword, ignoreCase = true) }
                    else -> null
                }
                val changed = emailIds.filter { id -> find(id)?.let { had(it) } != value }
                if (changed.isEmpty()) emptyList() else listOf(SetKeyword(changed, keyword, !value))
            }
            is Move -> {
                val to = target ?: return null
                // Back out of the target and into `from` / only back into `from`.
                val back = ArrayList<String>()
                val reAdd = ArrayList<String>()
                for (id in emailIds) {
                    val e = find(id)
                    val wasInFrom = e?.mailboxIds?.contains(from) ?: true
                    val wasInTo = e?.mailboxIds?.any { it == to } ?: false
                    when {
                        from == to -> {}
                        wasInFrom && !wasInTo -> back.add(id)
                        wasInFrom && wasInTo -> reAdd.add(id)
                        // Not in `from` before: the move only added it to the target.
                        // There is no "remove only" operation; leaving it is harmless.
                        else -> {}
                    }
                }
                val ops = ArrayList<EmailOp>()
                if (back.isNotEmpty()) ops.add(Move(back, to, MailboxTarget.Id(from)))
                // from == to: only adds (see `apply_op` and `apply_locally`).
                if (reAdd.isNotEmpty()) ops.add(Move(reAdd, from, MailboxTarget.Id(from)))
                ops
            }
        }
    }
}

/** An operation waiting in the queue, with the state of its emails before it was applied
 *  locally (restored if the server rejects it). */
data class QueuedOp(
    val id: Long,
    val op: EmailOp,
    val snapshot: List<EmailSummary>,
    val attempts: Int,
)

// Stand-ins for `tern_core::later` / `tern_core::labels` (ported in dev.tern.core.mail).

private const val SNOOZE_PREFIX_STANDIN = "\$snoozed-"
private const val FOLLOW_UP_STANDIN = "\$followup"

private fun isCachedKeywordStandIn(keyword: String): Boolean {
    val k = keyword.lowercase()
    val isLabel = if (k.startsWith('$')) {
        k.substring(1) in setOf("label1", "label2", "label3", "label4", "label5")
    } else {
        k.isNotEmpty() && k.length <= 255 && k.all { it.code in 0x21..0x7e && it !in "(){]%*\"\\" }
    }
    return isLabel ||
        k == "\$replylater" ||
        k == "\$muted" ||
        k == "\$tern-note" ||
        k.startsWith("\$assigned:") ||
        k == "\$tern-paid" ||
        k.startsWith("\$tern-replying:")
}
