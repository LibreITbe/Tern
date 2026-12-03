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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.tern.beta.ui.LocalTokens
import dev.tern.beta.ui.TernIcon
import dev.tern.beta.ui.primaryBrush
import dev.tern.beta.ui.tr

/** Button kinds of the desktop (`button`, `.secondary`, `.ghost`, `.danger`). */
internal enum class Kind { PRIMARY, SECONDARY, GHOST, DANGER }

/** A desktop-style button: primary gradient, secondary surface, ghost, danger. */
@Composable
internal fun TButton(
    label: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: Kind = Kind.PRIMARY,
    icon: String? = null,
    enabled: Boolean = true,
    contentDescription: String? = null,
) {
    val t = LocalTokens.current
    val shape = RoundedCornerShape(t.radius * 0.7f)
    val (bg, fg) = when (kind) {
        Kind.PRIMARY -> primaryBrush() to Color.White
        Kind.SECONDARY -> Brush.linearGradient(listOf(t.surface2, t.surface2)) to t.fg
        Kind.GHOST -> Brush.linearGradient(listOf(Color.Transparent, Color.Transparent)) to t.muted
        Kind.DANGER -> Brush.linearGradient(listOf(t.danger, t.danger)) to Color.White
    }
    Row(
        modifier.alpha(if (enabled) 1f else 0.5f).clip(shape).background(bg)
            .let { if (kind == Kind.SECONDARY) it.border(1.dp, t.border, shape) else it }
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = if (label == null) 8.dp else 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) TernIcon(icon, contentDescription ?: label, size = if (label == null) 20.dp else 16.dp, tint = fg)
        if (label != null) Text(label, color = fg, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1)
    }
}

/**
 * Pick a folder in an account's Files (for "Move to" and "Save to Files"). [onPick] gets
 * the folder id, or null for the top level. [exclude]: folders that can't be chosen (the
 * ones being moved), with everything inside them.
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
        Column(
            Modifier.padding(16.dp).widthIn(max = 480.dp).fillMaxWidth().heightIn(max = 560.dp)
                .clip(RoundedCornerShape(t.radius)).background(t.surface).border(1.dp, t.border, RoundedCornerShape(t.radius))
                .padding(16.dp),
        ) {
            Text(title, color = t.fg, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(10.dp))
            LazyColumn(Modifier.weight(1f, fill = false)) {
                item { PickRow(tr("Files (top level)"), "cloud", 0, chosen == null, true) { chosen = null } }
                items(folders, key = { it.id }) { f ->
                    PickRow(f.name, "folder", f.depth + 1, chosen == f.id, f.id !in blocked) { chosen = f.id }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                TButton(tr("Cancel"), onDismiss, kind = Kind.SECONDARY)
                TButton(action, { onPick(chosen) })
            }
        }
    }
}

@Composable
private fun PickRow(label: String, icon: String, depth: Int, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val t = LocalTokens.current
    Row(
        Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.45f).clip(RoundedCornerShape(t.radius * 0.6f))
            .background(if (selected) t.rowSelected else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(start = (10 + depth * 16).dp, end = 10.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TernIcon(icon, null, size = 17.dp, tint = if (icon == "folder") t.accent else t.muted)
        Spacer(Modifier.width(10.dp))
        Text(label, color = t.fg, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
    }
}
