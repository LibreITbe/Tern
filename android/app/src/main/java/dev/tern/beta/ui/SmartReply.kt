package dev.tern.beta.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.settings.pages.Btn
import dev.tern.core.model.FullEmail
import dev.tern.core.render.toChunk
import dev.tern.core.text.AnswerKind
import dev.tern.core.text.Ask
import dev.tern.core.text.answerChoices
import dev.tern.core.text.replyDraft

/**
 * A reply worded from answers the reader picked ([SmartReplyLine]), waiting for the composer:
 * the email it answers and the HTML that goes above the quote. Taken once by ComposeScreen.
 */
object ReplyIntro {
    @Volatile var pending: Pair<String, String>? = null

    fun take(emailId: String?): String? = pending?.takeIf { it.first == emailId }?.second?.also { pending = null }
}

/**
 * The subject's question is dropped when the message asks it again in its own words
 * ("Sunday dinner?" + "Are you coming on Sunday?"): one answer, not two.
 */
private fun withoutSubjectEcho(asks: List<Ask>, subject: String): List<Ask> {
    val first = asks.firstOrNull() ?: return asks
    if (asks.size < 2 || !subject.contains(first.text.trimEnd('?', '.', '!'), ignoreCase = true)) return asks
    val k = first.keywords.toSet()
    return if (asks.drop(1).any { a -> a.keywords.any { it in k } }) asks.drop(1) else asks
}

private fun esc(s: String) = org.jsoup.nodes.Entities.escape(s)

private fun answerLabel(a: AnswerKind) = when (a) {
    AnswerKind.YES -> tr("Yes")
    AnswerKind.NO -> tr("No")
    AnswerKind.CHECK -> tr("I'll check")
    AnswerKind.WILL_DO -> tr("Will do")
    AnswerKind.DONE -> tr("Done")
    AnswerKind.CANT -> tr("Can't")
}

/**
 * Smart reply drafts (reader): when the message asks things (the reply coach's questions and
 * requests), a quiet line offers "Draft a reply"; a sheet lists them with answers to tap, and
 * "Write reply" opens the composer with the reply worded ([replyDraft]) above the quote, in the
 * message's language. Not for own mail or automated senders.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartReplyLine(target: FullEmail, own: Set<String>, onWrite: (String) -> Unit) {
    val tk = LocalTokens.current
    val sender = target.from.firstOrNull()
    val mine = sender == null || sender.email.lowercase() in own || dev.tern.core.mail.isAutomatedSender(sender.email)
    // Quick (the reply coach's text scan): worked out with the message, so the line is there
    // from the first frame.
    val found = remember(target.id, mine) {
        if (mine) null else runCatching {
            val quoted = dev.tern.core.render.quoteBody(target.body.map { it.toChunk() })
            if (quoted.length > 512 * 1024) null else {
                val text = dev.tern.core.render.htmlToText(quoted)
                withoutSubjectEcho(dev.tern.core.text.findAsksIn(target.subject, text, 6), target.subject) to
                    dev.tern.core.mail.looksDutch(target.subject + "\n" + text, I18n.locale.language == "nl")
            }
        }.getOrNull()
    }
    val (asks, dutch) = found ?: return
    if (asks.isEmpty()) return
    Row(
        Modifier.padding(start = 1.rem, end = 1.rem, top = 0.45.rem).clip(RoundedCornerShape(50))
            .background(tk.accent.copy(alpha = 0.1f))
            .clickable { SmartReplySheetState.request = SmartReplySheetState.Request(target, asks, dutch, onWrite) }
            .padding(horizontal = 0.7.rem, vertical = 0.3.rem),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.4.rem),
    ) {
        TernIcon("sparkle", null, size = 14.dp, tint = tk.accent)
        Text(tr("Draft a reply") + " · " + tn("{n} thing to answer", "{n} things to answer", asks.size),
            color = tk.accent, fontSize = 0.85.remSp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** The open "Draft a reply" sheet (drawn at the reader's top level, outside its scrolling column). */
object SmartReplySheetState {
    class Request(val target: FullEmail, val asks: List<Ask>, val dutch: Boolean, val onWrite: (String) -> Unit)
    var request by mutableStateOf<Request?>(null)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartReplySheet() {
    val tk = LocalTokens.current
    val r = SmartReplySheetState.request ?: return
    val target = r.target; val asks = r.asks; val dutch = r.dutch
    val sender = target.from.firstOrNull()
    val answers = remember(target.id) { mutableStateMapOf<Int, AnswerKind>() }
    ModalBottomSheet(onDismissRequest = { SmartReplySheetState.request = null }, containerColor = tk.surface, contentColor = tk.fg) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                .heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(tr("Draft a reply"), fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Text(tr("Pick an answer for each; Tern writes the reply for you to check."), color = tk.muted, fontSize = 13.sp)
            asks.forEachIndexed { i, ask ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        Box(Modifier.width(3.dp).fillMaxHeight().background(tk.border))
                        Spacer(Modifier.width(8.dp))
                        Text(ask.text, color = tk.fg, fontStyle = FontStyle.Italic, fontSize = 14.sp)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        answerChoices(ask.kind).forEach { a ->
                            val on = answers[i] == a
                            Text(
                                answerLabel(a), fontSize = 14.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (on) androidx.compose.ui.graphics.Color.White else tk.fg,
                                modifier = Modifier.clip(RoundedCornerShape(50))
                                    .then(if (on) Modifier.background(tk.accent) else Modifier.border(1.dp, tk.border, RoundedCornerShape(50)))
                                    .clickable { if (on) answers.remove(i) else answers[i] = a }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }
            Btn(tr("Write reply"), {
                val picked = asks.indices.mapNotNull { i -> answers[i]?.let { asks[i] to it } }
                val d = replyDraft(picked, sender?.name, dutch)
                val html = "<p>${esc(d.greeting)}</p>" +
                    d.items.joinToString("") { (q, a) -> "<blockquote>${esc(q)}</blockquote><p>${esc(a)}</p>" } +
                    "<p>${esc(d.signOff)}</p>"
                SmartReplySheetState.request = null
                r.onWrite(html)
            }, Modifier.fillMaxWidth(), enabled = answers.isNotEmpty(), icon = "reply")
        }
    }
}
