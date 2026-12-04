package dev.tern.beta.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.store.AttachmentHit

/**
 * "Found inside {name}" under a search result (MessageList `.found`): a paperclip, the
 * attachment's name and the snippet with the matched words (between \u0002 and \u0003) marked.
 */
@Composable
fun FoundInside(hit: AttachmentHit) {
    val tk = LocalTokens.current
    val amber = Color(0xFFF59E0B)
    // One line: line breaks (CSV, lists) become spaces, and the text starts shortly before the
    // first match so it isn't cut off before it.
    val flat = hit.snippet.replace(Regex("\\s+"), " ").trim()
    val first = flat.indexOf('\u0002')
    val shown = if (first > 24) "…" + flat.substring(first - 20).trimStart() else flat
    val snippet = buildAnnotatedString {
        for (part in shown.split('\u0002', '\u0003').withIndex()) {
            // Parts alternate: text, hit, text… (split on both markers).
            if (part.index % 2 == 1) withStyle(SpanStyle(background = amber.copy(alpha = 0.35f), color = tk.fg)) { append(part.value) }
            else append(part.value)
        }
    }
    val label = tr("Found inside {name}", "name" to (hit.name ?: tr("an attachment")))
    Row(Modifier.padding(top = 2.dp).semantics { contentDescription = label }, verticalAlignment = Alignment.CenterVertically) {
        TernIcon("paperclip", null, size = 12.dp, tint = tk.muted)
        Spacer(Modifier.width(0.3.rem))
        Text(hit.name ?: tr("Attachment"), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = tk.fg, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = (LocalConfiguration.current.screenWidthDp * 0.3f).dp))
        Spacer(Modifier.width(0.3.rem))
        Text(snippet, fontSize = 11.sp, color = tk.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
    }
}
