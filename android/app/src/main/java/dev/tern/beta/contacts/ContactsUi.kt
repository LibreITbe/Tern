package dev.tern.beta.contacts

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.ui.Avatar
import dev.tern.beta.ui.LocalTokens
import dev.tern.beta.ui.TernIcon
import dev.tern.beta.ui.primaryBrush
import dev.tern.beta.ui.tr
import dev.tern.core.contact.Contact
import dev.tern.core.contact.Label

// Small pieces shared by the Contacts screens, after ContactsView.svelte's phone layout.

internal val EMAIL_LABELS = listOf(Label.WORK to "Work", Label.HOME to "Home", Label.OTHER to "Other")
internal val PHONE_LABELS = listOf(Label.MOBILE to "Mobile", Label.WORK to "Work", Label.HOME to "Home", Label.OTHER to "Other")
internal fun labelText(labels: List<Pair<Label, String>>, l: Label) = tr(labels.firstOrNull { it.first == l }?.second ?: "Other")

/** The phone header (ContactsView `.phone-head`): a button, then the title. */
@Composable
internal fun PhoneHead(title: String, icon: String, iconLabel: String, onIcon: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    val tk = LocalTokens.current
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().height(56.dp).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onIcon) { TernIcon(icon, iconLabel, size = 20.dp) }
        Text(
            title, fontSize = tk.titleSize, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 4.dp),
        )
        actions()
    }
}

/** "Back to the list" (ContactsView `.phone-back`). */
@Composable
internal fun BackToList(onBack: () -> Unit, text: String = tr("Back to the list")) {
    val tk = LocalTokens.current
    Row(
        Modifier.statusBarsPadding().padding(start = 8.dp, top = 8.dp).clip(RoundedCornerShape(8.dp)).clickable(onClick = onBack)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TernIcon("left", null, size = 16.dp, tint = tk.muted)
        Spacer(Modifier.width(6.dp))
        Text(text, color = tk.muted, fontWeight = FontWeight.Medium)
    }
}

enum class Btn { PRIMARY, SECONDARY, GHOST, DANGER }

/** The desktop's buttons: primary (the look's gradient), secondary, ghost, danger. */
@Composable
internal fun TButton(text: String, onClick: () -> Unit, kind: Btn = Btn.PRIMARY, icon: String? = null, enabled: Boolean = true, small: Boolean = false, modifier: Modifier = Modifier) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius)
    var m = modifier.clip(shape)
    m = when (kind) {
        Btn.PRIMARY -> m.background(primaryBrush())
        Btn.SECONDARY -> m.background(tk.surface2).border(1.dp, tk.border, shape)
        Btn.GHOST -> m
        Btn.DANGER -> m.background(tk.danger)
    }
    val fg = when (kind) {
        Btn.PRIMARY, Btn.DANGER -> Color.White
        Btn.SECONDARY -> tk.fg
        Btn.GHOST -> tk.muted
    }
    Row(
        m.clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = if (small) 10.dp else 14.dp, vertical = if (small) 6.dp else 10.dp)
            .let { if (enabled) it else it.background(Color.Transparent) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            TernIcon(icon, null, size = if (small) 15.dp else 16.dp, tint = fg.copy(alpha = if (enabled) 1f else 0.5f))
            if (text.isNotEmpty()) Spacer(Modifier.width(6.dp))
        }
        if (text.isNotEmpty()) {
            Text(text, color = fg.copy(alpha = if (enabled) 1f else 0.5f), fontWeight = if (kind == Btn.GHOST) FontWeight.Medium else FontWeight.SemiBold,
                fontSize = if (small) 13.sp else 15.sp)
        }
    }
}

/** A section title (`.facts h3`, `.section-head`). */
@Composable
internal fun FactsHead(text: String, modifier: Modifier = Modifier) {
    val tk = LocalTokens.current
    Text(text.uppercase(I18nLocale.current()), color = tk.faint, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp, modifier = modifier)
}

internal object I18nLocale {
    fun current(): java.util.Locale = dev.tern.beta.ui.I18n.locale
}

/** The desktop's `.card`: a surface with a border, rounded like the look. */
@Composable
internal fun CardBox(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius)
    Column(modifier.fillMaxWidth().clip(shape).background(tk.surface).border(1.dp, tk.border, shape).padding(18.dp), content = content)
}

/** A text input as the desktop draws it: label above, bordered field. */
@Composable
internal fun Field(
    label: String?, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier,
    placeholder: String = "", keyboard: KeyboardType = KeyboardType.Text, singleLine: Boolean = true, minLines: Int = 1,
    trailing: (@Composable () -> Unit)? = null,
) {
    val tk = LocalTokens.current
    Column(modifier) {
        if (label != null) {
            Text(label, color = tk.muted, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
        }
        Input(value, onChange, placeholder = placeholder, keyboard = keyboard, singleLine = singleLine, minLines = minLines, trailing = trailing)
    }
}

@Composable
internal fun Input(
    value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier, placeholder: String = "",
    keyboard: KeyboardType = KeyboardType.Text, singleLine: Boolean = true, minLines: Int = 1, pill: Boolean = false,
    leading: (@Composable () -> Unit)? = null, trailing: (@Composable () -> Unit)? = null,
) {
    val tk = LocalTokens.current
    val shape = if (pill) RoundedCornerShape(50) else RoundedCornerShape(10.dp)
    BasicTextField(
        value, onChange, singleLine = singleLine, minLines = minLines,
        textStyle = TextStyle(color = tk.fg, fontSize = 15.sp),
        cursorBrush = SolidColor(tk.accent),
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        modifier = modifier.fillMaxWidth(),
        decorationBox = { inner ->
            Row(
                Modifier.clip(shape).background(if (pill) tk.surface2 else tk.surface).border(1.dp, tk.border, shape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (leading != null) { leading(); Spacer(Modifier.width(8.dp)) }
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, color = tk.faint, fontSize = 15.sp)
                    inner()
                }
                if (trailing != null) trailing()
            }
        },
    )
}

/** A small choice (the desktop's `<select>`): current text + chevron, a menu on tap. */
@Composable
internal fun <T> Select(current: T, options: List<Pair<T, String>>, onPick: (T) -> Unit, modifier: Modifier = Modifier) {
    val tk = LocalTokens.current
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Row(
            Modifier.clip(RoundedCornerShape(10.dp)).background(tk.surface2).border(1.dp, tk.border, RoundedCornerShape(10.dp))
                .clickable { open = true }.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(options.firstOrNull { it.first == current }?.second ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(4.dp))
            TernIcon("chevron", null, size = 14.dp, tint = tk.muted)
        }
        DropdownMenu(open, { open = false }) {
            for ((v, l) in options) DropdownMenuItem(text = { Text(l) }, onClick = { open = false; onPick(v) })
        }
    }
}

/** The contact's photo, or the initials avatar. */
@Composable
internal fun ContactAvatar(account: String, c: Contact, size: Int) {
    var bmp by remember(account, c.id, c.photo, c.newPhoto) { mutableStateOf<ImageBitmap?>(ContactsData.cachedPhoto(account, c)) }
    LaunchedEffect(account, c.id, c.photo, c.newPhoto) {
        if (bmp == null && (c.photo != null || !c.newPhoto.isNullOrEmpty())) bmp = ContactsData.photo(account, c)
    }
    val shown = bmp.takeIf { c.newPhoto != "" }
    if (shown != null) {
        Image(shown, null, contentScale = ContentScale.Crop, modifier = Modifier.size(size.dp).clip(CircleShape))
    } else if (c.isGroup) {
        val tk = LocalTokens.current
        Box(Modifier.size(size.dp).clip(CircleShape).background(tk.accentSoft), contentAlignment = Alignment.Center) {
            TernIcon("contacts", null, size = (size * 0.45).dp, tint = tk.accent)
        }
    } else {
        Avatar(c.displayName.ifBlank { null }, c.emails.firstOrNull()?.value ?: c.displayName, size)
    }
}

/** A coloured account dot (`.dot`). */
@Composable
internal fun Dot(color: Color, size: Int = 9) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(color))
}
