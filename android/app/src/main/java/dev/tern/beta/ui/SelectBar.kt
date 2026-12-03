package dev.tern.beta.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.tern.beta.settings.Prefs
import dev.tern.beta.store.AccountRow
import dev.tern.beta.store.MailboxRow
import kotlinx.coroutines.launch

/**
 * The phone's selection bar (MailView `.select-bar`): clear, "{n} selected", archive, delete,
 * read / unread, and a "more" menu (flag, label, move, spam, select all). Every action goes
 * through [MailData.bulk]: grouped per account + folder, one toast with one Undo.
 */
@Composable
fun SelectBar(
    selected: List<Row>, all: List<Row>, accounts: List<AccountRow>, boxes: List<MailboxRow>,
    mailboxOf: (Row) -> String?, onClear: () -> Unit, onSelectAll: () -> Unit,
) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var more by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<String?>(null) }
    val shared = selected.any { r -> accounts.firstOrNull { it.key == r.account }?.sharedFrom != null }
    val unread = selected.any { !it.summary.seen }
    val flagged = selected.all { it.summary.flagged }
    val oneAccount = selected.map { it.account }.distinct().size == 1
    // Deleting from Trash or from someone else's folder is for good: asked first.
    val forever = selected.any { r ->
        val box = mailboxOf(r)
        boxes.firstOrNull { it.account == r.account && it.id == box }?.role == "trash" ||
            accounts.firstOrNull { it.key == r.account }?.sharedFrom != null
    }

    fun run(action: String, target: String? = null, leaves: Boolean = action in setOf("archive", "trash", "move", "spam")) {
        val rows = selected
        dev.tern.beta.TernApp.instance.scope.launch { MailData.bulk(rows, action, mailboxOf, target) }
        if (leaves) onClear()
    }

    Row(Modifier.fillMaxWidth().padding(start = 0.5.rem, end = 0.5.rem, top = 0.6.rem, bottom = 0.5.rem), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(0.1.rem)) {
        BarButton("close", tr("Clear selection"), size = 20, onClick = onClear)
        Text(tr("{n} selected", "n" to selected.size), fontSize = 1.1.remSp, fontWeight = FontWeight(650), maxLines = 1,
            modifier = Modifier.weight(1f).padding(start = 0.3.rem))
        if (!shared) BarButton("archive", tr("Archive")) { run("archive") }
        BarButton("trash", tr("Delete")) { if (forever) dialog = "destroy" else run("trash") }
        if (unread) BarButton("check", tr("Mark read")) { run("read") } else BarButton("mail", tr("Mark unread")) { run("unread") }
        Box {
            BarButton("more", tr("More actions")) { more = true }
            DropdownMenu(more, { more = false }, containerColor = tk.surface) {
                @Composable
                fun Item(label: String, icon: String, onClick: () -> Unit) = DropdownMenuItem(
                    text = { Text(label) }, leadingIcon = { TernIcon(icon, null, size = 17.dp, tint = tk.muted) },
                    onClick = { more = false; onClick() },
                )
                Item(if (flagged) tr("Unflag") else tr("Flag"), "star") { run(if (flagged) "unflag" else "flag") }
                if (Prefs.current.labels.isNotEmpty()) Item(tr("Label…"), "tag") { dialog = "label" }
                if (oneAccount) Item(tr("Move to…"), "move") { dialog = "move" }
                if (!shared) Item(tr("Report spam"), "spam") { run("spam") }
                if (selected.size < all.size) Item(tr("Select all"), "check") { onSelectAll() }
            }
        }
    }

    when (dialog) {
        "destroy" -> AlertDialog(
            onDismissRequest = { dialog = null },
            containerColor = tk.surface,
            title = { Text(tr("Delete forever?")) },
            text = {
                Text(tn("{n} conversation will be deleted for good. This can't be undone.",
                    "{n} conversations will be deleted for good. This can't be undone.", selected.size))
            },
            confirmButton = { TextButton({ dialog = null; run("trash") }) { Text(tr("Delete forever"), color = tk.danger) } },
            dismissButton = { TextButton({ dialog = null }) { Text(tr("Cancel")) } },
        )
        "move" -> FolderDialog(selected.first().account, exclude = null, onPick = { id -> dialog = null; run("move", id) }, onDismiss = { dialog = null })
        "label" -> BulkLabelDialog(selected, mailboxOf) { dialog = null }
    }
}

@Composable
private fun BarButton(icon: String, label: String, size: Int = 19, onClick: () -> Unit) {
    val tk = LocalTokens.current
    Box(Modifier.size(40.dp).clip(RoundedCornerShape(tk.radius * 0.55f)).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        TernIcon(icon, label, size = size.dp, tint = tk.fg)
    }
}

/** Labels on every selected conversation: ticked when all have it; a tap adds or removes it for all. */
@Composable
private fun BulkLabelDialog(rows: List<Row>, mailboxOf: (Row) -> String?, onDismiss: () -> Unit) {
    val prefs by Prefs.value.collectAsState()
    val scope = rememberCoroutineScope()
    var on by remember { mutableStateOf(prefs.labels.map { it.keyword.lowercase() }.filter { k -> rows.all { k in it.summary.labels } }.toSet()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = LocalTokens.current.surface,
        title = { Text(tr("Labels")) },
        text = {
            Column {
                prefs.labels.forEach { l ->
                    val k = l.keyword.lowercase()
                    Row(Modifier.fillMaxWidth().clickable {
                        val now = k !in on
                        on = if (now) on + k else on - k
                        dev.tern.beta.TernApp.instance.scope.launch { MailData.bulk(rows, if (now) "label" else "unlabel", mailboxOf, target = l.keyword) }
                    }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(k in on, null)
                        Spacer(Modifier.width(8.dp))
                        Box(Modifier.size(12.dp).clip(RoundedCornerShape(50)).background(parseColor(l.color)))
                        Spacer(Modifier.width(10.dp))
                        Text(l.name)
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(tr("Done")) } },
    )
}

/** Batched delivery (MailView `.held`): "{n} new messages arrive at {time}." + Show now. */
@Composable
fun HeldBanner(count: Int, at: Long, onShow: () -> Unit) {
    val tk = LocalTokens.current
    val time = java.time.Instant.ofEpochSecond(at).atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(I18n.locale, "jmm"), I18n.locale))
    Row(
        Modifier.padding(start = 0.75.rem, end = 0.75.rem, bottom = 0.4.rem).fillMaxWidth().clip(RoundedCornerShape(tk.radius * 0.55f))
            .background(tk.accent.copy(alpha = 0.10f)).padding(horizontal = 0.7.rem, vertical = 0.45.rem),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem),
    ) {
        TernIcon("clock", null, size = 15.dp, tint = tk.fg)
        Text(tn("{n} new message arrives at {time}.", "{n} new messages arrive at {time}.", count, "time" to time),
            fontSize = 0.88.remSp, modifier = Modifier.weight(1f))
        dev.tern.beta.settings.pages.Btn(tr("Show now"), onShow, kind = dev.tern.beta.settings.pages.Kind.SECONDARY, small = true)
    }
}
