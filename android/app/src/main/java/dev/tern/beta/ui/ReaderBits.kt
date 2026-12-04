package dev.tern.beta.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.tern.beta.settings.Prefs
import dev.tern.core.calendar.MeetingLink
import dev.tern.core.mail.isLabelKeyword
import dev.tern.core.model.Address
import dev.tern.core.model.FullEmail

/*
 * Small pieces of the reader (Reader.svelte): label chips, the muted line, the recipients
 * line and the "Join {service}" button (JoinButton.svelte).
 */

/** meeting.ts `serviceName`: the service's name for "Join …" (brand names stay as they are). */
fun serviceName(m: MeetingLink): String = when (m.provider) {
    "jitsi" -> "Jitsi"
    "zoom" -> "Zoom"
    "teams" -> "Teams"
    "meet" -> "Google Meet"
    "webex" -> "Webex"
    "whereby" -> "Whereby"
    else -> tr("video call")
}

/** JoinButton.svelte: "Join {service}", opened in the system browser (https only). */
@Composable
fun JoinButton(meeting: MeetingLink, small: Boolean = false) {
    val ctx = LocalContext.current
    val label = tr("Join {service}", "service" to serviceName(meeting))
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(primaryBrush()).clickable {
            if (meeting.url.startsWith("https://", ignoreCase = true)) runCatching {
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(meeting.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }.padding(horizontal = (if (small) 0.55 else 0.7).rem, vertical = (if (small) 0.15 else 0.3).rem),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.35.rem),
    ) {
        TernIcon("video", null, size = if (small) 14.dp else 16.dp, tint = Color.White)
        Text(label, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = (if (small) 0.78 else 0.85).remSp, maxLines = 1)
    }
}

/** format.ts `addressList`: "Name <address>, …". */
fun addressList(list: List<Address>): String =
    list.joinToString(", ") { a -> if (!a.name.isNullOrBlank() && a.name != a.email) "${a.name} <${a.email}>" else a.email }

/** Reader.svelte `recipientsLine`: "to …, cc …". */
fun recipientsLine(e: FullEmail): String {
    val to = addressList(e.to)
    val cc = addressList(e.cc)
    return when {
        e.to.isNotEmpty() && e.cc.isNotEmpty() -> tr("to {to}, cc {cc}", "to" to to, "cc" to cc)
        e.to.isNotEmpty() -> tr("to {to}", "to" to to)
        e.cc.isNotEmpty() -> tr("cc {cc}", "cc" to cc)
        else -> ""
    }
}

/** labels.svelte.ts `shownLabels`: the keywords that show as label chips. */
fun shownLabels(keywords: Collection<String>): List<String> =
    keywords.map { it.lowercase() }.filter(::isLabelKeyword).distinct().sorted()

private val DEFAULT_LABEL_NAMES = mapOf("\$label1" to "Important", "\$label2" to "Work", "\$label3" to "Personal", "\$label4" to "To Do", "\$label5" to "Later")

/** labels.svelte.ts `labelDef` + `labelName`: name and colour (grey for unknown keywords). */
fun labelLook(keyword: String): Pair<String, Color> {
    val k = keyword.lowercase()
    val def = Prefs.current.labels.firstOrNull { it.keyword.lowercase() == k }
        ?: return k to parseColor("#8b93a3")
    val name = if (DEFAULT_LABEL_NAMES[def.keyword.lowercase()] == def.name) tr(def.name) else def.name
    return name to parseColor(def.color)
}

/** The labels of a conversation: every email's label keywords. */
fun conversationLabels(emails: List<FullEmail>): Set<String> =
    emails.flatMap { it.keywords }.map { it.lowercase() }.filter(::isLabelKeyword).toSet()

/** `.label-chip`: a filled chip in the label's colour. */
@Composable
fun LabelChip(keyword: String) {
    val tk = LocalTokens.current
    val (name, c) = labelLook(keyword)
    Text(
        name, fontSize = 0.75.remSp, fontWeight = FontWeight.SemiBold, color = lerp(tk.fg, c, 0.75f), maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.widthIn(max = 10.rem).clip(RoundedCornerShape(50)).background(c.copy(alpha = 0.18f)).padding(horizontal = 0.55.rem, vertical = 0.12.rem),
    )
}

/** `.muted-line`: "Muted: new replies skip your inbox." with Unmute. */
@Composable
fun MutedLine(onUnmute: () -> Unit) {
    val tk = LocalTokens.current
    Row(Modifier.padding(start = 1.rem, end = 1.rem, top = 0.5.rem), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.4.rem)) {
        TernIcon("bell", null, size = 14.dp, tint = tk.muted)
        Text(tr("Muted: new replies skip your inbox."), color = tk.muted, fontSize = 0.85.remSp, modifier = Modifier.weight(1f, fill = false))
        Text(tr("Unmute"), color = tk.accent, fontSize = 0.85.remSp, fontWeight = FontWeight.Medium,
            modifier = Modifier.clip(RoundedCornerShape(tk.radius * 0.55f)).clickable(onClick = onUnmute).padding(horizontal = 0.3.rem, vertical = 0.15.rem))
    }
}
