package dev.tern.beta.files

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.tern.beta.contacts.Btn
import dev.tern.beta.contacts.radiusSm
import dev.tern.beta.ui.LocalTokens
import dev.tern.beta.ui.TernIcon
import dev.tern.beta.ui.rem
import dev.tern.beta.ui.remSp
import dev.tern.beta.ui.tr

/** Button kinds of the desktop (`button`, `.secondary`, `.ghost`, `.danger`). */
internal enum class Kind(val btn: Btn) { PRIMARY(Btn.PRIMARY), SECONDARY(Btn.SECONDARY), GHOST(Btn.GHOST), DANGER(Btn.DANGER) }

/** A desktop-style button (app.css): the shared Contacts/Files button; [label] null = icon only (18). */
@Composable
internal fun TButton(
    label: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: Kind = Kind.PRIMARY,
    icon: String? = null,
    enabled: Boolean = true,
    contentDescription: String? = null,
) = dev.tern.beta.contacts.TButton(
    label ?: "", onClick, kind.btn, icon, enabled, modifier = modifier,
    iconSize = if (label == null) 18.dp else null, contentDescription = contentDescription ?: label,
)

/**
 * Pick a folder in an account's Files (for "Move to" and "Save to Files"). [onPick] gets
 * the folder id, or null for the top level. [exclude]: folders that can't be chosen (the
 * ones being moved), with everything inside them. Looks like FolderPicker.svelte.
 */
@Composable
fun FolderPicker(
    account: String,
    onPick: (String?) -> Unit,
    onDismiss: () -> Unit,
    title: String = tr("Save to Files"),
    action: String = tr("Save here"),
    exclude: Set<String> = emptySet(),
) {
    val t = LocalTokens.current
    val nodes by remember(account) { Files.watch(account) }.collectAsState(emptyList())
    val folders = remember(nodes) { Files.folders(nodes) }
    val blocked = remember(folders, exclude) {
        val paths = folders.filter { it.id in exclude }.map { it.path }
        folders.filter { f -> f.id in exclude || paths.any { f.path.startsWith("$it / ") } }.map { it.id }.toSet()
    }
    var chosen by remember { mutableStateOf<String?>(null) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // `.picker`: min(26rem, 92vw), at most min(32rem, 85vh), 1.3rem × 1.4rem, 16px corners.
        val shape = RoundedCornerShape(16.dp)
        Column(
            Modifier.fillMaxWidth(0.92f).widthIn(max = 26.rem).heightIn(max = 32.rem)
                .clip(shape).background(t.surface).border(1.dp, t.border, shape)
                .padding(horizontal = 1.4.rem, vertical = 1.3.rem),
        ) {
            Text(title, color = t.fg, fontWeight = FontWeight.Bold, fontSize = 1.1.remSp, lineHeight = 1.45.remSp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(0.8.rem))
            // The list: a bordered well, 0.3rem inside.
            val listShape = RoundedCornerShape(t.radiusSm)
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().border(1.dp, t.border, listShape).padding(0.3.rem)) {
                item { PickRow(tr("Files (top level)"), "cloud", 0, chosen == null, true) { chosen = null } }
                items(folders, key = { it.id }) { f ->
                    PickRow(f.name, "folder", f.depth + 1, chosen == f.id, f.id !in blocked) { chosen = f.id }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 1.rem), horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                TButton(action, { onPick(chosen) })
                TButton(tr("Cancel"), onDismiss, kind = Kind.SECONDARY)
            }
        }
    }
}

@Composable
private fun PickRow(label: String, icon: String, depth: Int, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val t = LocalTokens.current
    Row(
        Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.55f).clip(RoundedCornerShape(t.radiusSm))
            .background(if (selected) t.accentSoft else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(start = if (depth == 0) 0.7.rem + 1.dp else (0.7 + depth * 1.1).rem + 1.dp, end = 0.7.rem + 1.dp, top = 0.4.rem + 1.dp, bottom = 0.4.rem + 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TernIcon(icon, null, size = 17.dp, tint = t.fg)
        Spacer(Modifier.width(0.55.rem))
        Text(label, color = t.fg, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
    }
}
