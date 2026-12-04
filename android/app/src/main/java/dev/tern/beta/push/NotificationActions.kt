package dev.tern.beta.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import dev.tern.beta.TernApp
import dev.tern.beta.compose.Drafts
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.MailData
import dev.tern.beta.ui.Row
import dev.tern.core.model.EmailSummary
import kotlinx.coroutines.launch

/** Archive / Mark as read / inline Reply from a new-mail notification. */
class NotificationActions : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val account = intent.getStringExtra(Notifier.EXTRA_ACCOUNT) ?: return
        val emailId = intent.getStringExtra(Notifier.EXTRA_EMAIL) ?: return
        val threadId = intent.getStringExtra(Notifier.EXTRA_THREAD) ?: return
        val id = intent.getIntExtra("id", 0)
        val pending = goAsync()
        val app = TernApp.instance
        app.scope.launch {
            try {
                val summary = app.db.mail().email(account, emailId)?.let { app.accounts.store.summaryOf(it) } ?: EmailSummary(emailId, threadId)
                val row = Row(account, summary)
                val inbox = app.db.mail().mailboxByRole(account, "inbox")?.id
                val nm = NotificationManagerCompat.from(context)
                // The notification goes as soon as its job is done (Android may freeze Tern in the
                // background before the slower bookkeeping after it finishes).
                fun done() { nm.cancel(id); Notifier.resummarize(context) }
                when (intent.action) {
                    "archive" -> { done(); MailData.act(row, "archive", inbox) }
                    "read" -> { done(); MailData.act(row, "read", inbox) }
                    "reply" -> {
                        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(REPLY_TEXT)?.toString()?.trim()
                        if (!text.isNullOrEmpty()) {
                            // Quick reply: a reply draft with the text above the quote, sent with the undo hold.
                            val original = app.accounts.engine(account)?.loadThread(threadId)?.firstOrNull { it.id == emailId }
                            if (original != null) {
                                val e = Drafts.create(account, original, "reply")
                                val html = "<p>" + org.jsoup.nodes.Entities.escape(text).replace("\n", "<br>") + "</p>" + e.draft.html.removePrefix("<p><br></p>")
                                Drafts.send(e.copy(draft = e.draft.copy(html = html)), Prefs.current.undoSendSecs.toLong())
                                Notifier.replied(context, account, id)
                                done()
                                MailData.act(row, "read", inbox)
                            }
                        }
                    }
                }
                done()
            } catch (e: Exception) {
                dev.tern.beta.sync.SyncEngine.log("notification action: ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }

    companion object { const val REPLY_TEXT = "reply_text" }
}
