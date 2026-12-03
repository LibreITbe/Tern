package dev.tern.beta.sync

import dev.tern.beta.TernApp

/** A queued op with the cached state of its emails before it. */
data class QueuedStep(val queueId: Long, val op: EmailOp, val before: Snapshot)

/**
 * Undo for actions (port of `actions::perform` tokens + `undo`): the queued ops of an action
 * are remembered (in memory, the last 20); undoing queues their inverses, last op first, even
 * while the original is still queued (the server then sees "do, undo" in order). Only a move
 * whose role target isn't cached yet (the first Archive / Snoozed) is cancelled instead.
 */
object UndoActions {
    private class Entry(val token: Long, val account: String, val steps: List<QueuedStep>)

    private const val KEEP = 20
    private val list = ArrayDeque<Entry>()
    private var next = 1L

    fun remember(account: String, steps: List<QueuedStep>): Long = synchronized(list) {
        val token = next++
        list.addLast(Entry(token, account, steps))
        while (list.size > KEEP) list.removeFirst()
        token
    }

    private sealed class Step {
        class Enqueue(val op: EmailOp) : Step()
        class Cancel(val id: Long) : Step()
    }

    /** Undoes an action; false when it's too late (forgotten, or an op that can't be reversed). */
    suspend fun undo(token: Long): Boolean {
        val entry = synchronized(list) { list.firstOrNull { it.token == token }?.also { list.remove(it) } } ?: return false
        val app = TernApp.instance
        val mail = app.db.mail()
        val queue = app.accounts.engine(entry.account)?.queue ?: return false
        val plan = mutableListOf<Step>()
        for (s in entry.steps.asReversed()) {
            val target = (s.op as? EmailOp.Move)?.to?.let { t -> t.id ?: t.role?.let { mail.mailboxByRole(entry.account, it)?.id } }
            val inverse = s.op.inverse(s.before, target)
            when {
                inverse != null -> inverse.forEach { plan += Step.Enqueue(it) }
                s.op is EmailOp.Move && mail.op(s.queueId) != null -> plan += Step.Cancel(s.queueId)
                else -> return false
            }
        }
        for (p in plan) when (p) {
            is Step.Enqueue -> if (p.op.ids.isNotEmpty()) queue.enqueue(entry.account, p.op)
            is Step.Cancel -> queue.cancel(entry.account, p.id)
        }
        app.accounts.wake(entry.account)
        return true
    }
}
