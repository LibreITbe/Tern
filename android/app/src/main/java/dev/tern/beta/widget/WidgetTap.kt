package dev.tern.beta.widget

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.tern.beta.MainActivity
import dev.tern.beta.TernApp
import dev.tern.beta.push.Notifier
import dev.tern.beta.ui.MailData
import dev.tern.beta.ui.Row
import dev.tern.core.model.EmailSummary
import kotlinx.coroutines.launch

/**
 * Taps on the widget's rows (one fill-in template for the whole list). An invisible activity of
 * its own task, finished at once: "open" hands the message to MainActivity (as a notification
 * tap does); "read" marks the row's conversations read without showing Tern. A broadcast
 * receiver can't be used: Android no longer lets it start MainActivity from the background.
 */
class WidgetTap : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val i = intent
        when (i.getStringExtra(EXTRA_WHAT)) {
            OPEN -> {
                val account = i.getStringExtra(Notifier.EXTRA_ACCOUNT)
                val email = i.getStringExtra(Notifier.EXTRA_EMAIL)
                val thread = i.getStringExtra(Notifier.EXTRA_THREAD)
                val open = Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (account != null && email != null && thread != null) {
                    open.setData(android.net.Uri.parse("tern-widget://open/$account/$email"))
                        .putExtra(Notifier.EXTRA_ACCOUNT, account)
                        .putExtra(Notifier.EXTRA_EMAIL, email)
                        .putExtra(Notifier.EXTRA_THREAD, thread)
                }
                startActivity(open)
            }
            READ -> markRead(i.getStringArrayExtra(EXTRA_MEMBERS).orEmpty().toList(), i.getStringExtra(EXTRA_ACTION) ?: "read")
        }
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    /** [action]: "read" (in the inbox), "unflag" or "notlater" (wherever the mail is). */
    private fun markRead(members: List<String>, action: String) {
        if (action !in setOf("read", "unflag", "notlater")) return
        if (members.isEmpty()) return
        val app = TernApp.instance
        app.scope.launch {
            for (m in members) runCatching {
                val (account, emailId, threadId) = m.split("|", limit = 3)
                val summary = app.db.mail().email(account, emailId)?.let { app.accounts.store.summaryOf(it) } ?: EmailSummary(emailId, threadId)
                val inbox = if (action == "read") app.db.mail().mailboxByRole(account, "inbox")?.id else null
                MailData.act(Row(account, summary), action, inbox, quiet = true)
            }
            TernWidget.refresh(app)
        }
    }

    companion object {
        const val EXTRA_WHAT = "tern.widget.what"
        const val EXTRA_MEMBERS = "tern.widget.members"
        const val EXTRA_ACTION = "tern.widget.action"
        const val OPEN = "open"
        const val READ = "read"
    }
}
