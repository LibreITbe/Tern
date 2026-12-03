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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.ui.Avatar
import dev.tern.beta.ui.LocalTokens
import dev.tern.beta.ui.Looks
import dev.tern.beta.ui.Style
import dev.tern.beta.ui.TernIcon
import dev.tern.beta.ui.Tokens
import dev.tern.beta.ui.hex
import dev.tern.beta.ui.primaryBrush
import dev.tern.beta.ui.rem
import dev.tern.beta.ui.remSp
import dev.tern.beta.ui.tr
import dev.tern.core.contact.Contact
import dev.tern.core.contact.Label

// Small pieces shared by the Contacts (and Files) screens, after ContactsView.svelte's phone
// layout and app.css's controls (`button`, `.secondary`, `.ghost`, `input`, `select`).

internal val EMAIL_LABELS = listOf(Label.WORK to "Work", Label.HOME to "Home", Label.OTHER to "Other")
internal val PHONE_LABELS = listOf(Label.MOBILE to "Mobile", Label.WORK to "Work", Label.HOME to "Home", Label.OTHER to "Other")
internal fun labelText(labels: List<Pair<Label, String>>, l: Label) = tr(labels.firstOrNull { it.first == l }?.second ?: "Other")

/** `--radius-sm` of the look (app.css: Glass 10, Aurora 12, the others 8). */
internal val Tokens.radiusSm: Dp get() = when {
    radius >= 22.dp -> 12.dp
    radius >= 18.dp -> 10.dp
    else -> 8.dp
}

/** `--well` (the detail pane behind cards): Glass/Aurora the pane, Business/Minimal the surface, Classic surface-2 (dark: the canvas). */
internal fun Tokens.well(): Color = when (Looks.style.value) {
    Style.GLASS, Style.AURORA -> paneBg
    Style.BUSINESS, Style.MINIMAL -> surface
    Style.CLASSIC -> if (dark) canvasTop else surface2
}

/**
 * The side column's tokens (a phone drawer): Business redefines the plain tokens light on
 * ink there (app.css `:root[data-style="business"] … aside.books`); other looks keep theirs.
 */
internal fun Tokens.sideTokens(): Tokens = if (ink == null) this else copy(
    fg = hex("#e8ebf0"), muted = hex("#a3abb9"), faint = hex("#8e97a6"), border = Color.White.copy(alpha = 0.08f),
    surface = hex("#1a2131"), surface2 = hex("#151b29"), countBg = accent, countFg = Color.White,
    navSelectedBg = Color.White.copy(alpha = 0.09f), navSelectedFg = Color.White,
)

/** Provides the side column's tokens and text colour to [content]. */
@Composable
internal fun SideColumn(content: @Composable () -> Unit) {
    val side = LocalTokens.current.sideTokens()
    CompositionLocalProvider(LocalTokens provides side, LocalContentColor provides side.fg, content = content)
}

/** The phone header (`.phone-head`): the drawer button (ghost), then the h1 (1.35rem). */
@Composable
internal fun PhoneHead(title: String, icon: String, iconLabel: String, onIcon: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(start = 0.9.rem, end = 0.9.rem, top = 0.6.rem, bottom = 0.2.rem),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // `.drawer-button { margin-left: -0.4rem }`, then the 0.5rem gap.
        TButton("", onIcon, Btn.GHOST, icon = icon, iconSize = 20.dp, contentDescription = iconLabel, modifier = Modifier.offset(x = (-0.4).rem))
        Spacer(Modifier.width(0.1.rem))
        Text(
            title, fontSize = 1.35.remSp, lineHeight = 1.7.remSp, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        actions()
    }
}

/** "Back to the list" (`.phone-back`: a ghost button with a left arrow). */
@Composable
internal fun BackToList(onBack: () -> Unit, text: String = tr("Back to the list")) {
    Row(Modifier.padding(start = 0.6.rem, end = 0.6.rem, top = 0.4.rem)) {
        TButton(text, onBack, Btn.GHOST, icon = "left")
    }
}

enum class Btn { PRIMARY, SECONDARY, GHOST, DANGER }

/**
 * app.css buttons: primary (the look's gradient, white, 600), `.secondary` (surface + border,
 * 500), `.ghost` (transparent, muted, 500, tighter), `.danger`; `.small` = 0.3rem 0.7rem, 0.88em.
 */
@Composable
internal fun TButton(
    text: String, onClick: () -> Unit, kind: Btn = Btn.PRIMARY, icon: String? = null, enabled: Boolean = true, small: Boolean = false,
    modifier: Modifier = Modifier, iconSize: Dp? = null, contentDescription: String? = null,
) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radiusSm)
    var m = modifier.alpha(if (enabled) 1f else 0.55f).clip(shape)
    m = when (kind) {
        Btn.PRIMARY -> m.background(primaryBrush())
        Btn.SECONDARY -> m.background(tk.surface).border(1.dp, tk.border, shape)
        Btn.GHOST -> m
        Btn.DANGER -> m.background(tk.danger)
    }
    val fg = when (kind) {
        Btn.PRIMARY, Btn.DANGER -> Color.White
        Btn.SECONDARY -> tk.fg
        Btn.GHOST -> tk.muted
    }
    // Padding includes the 1px (transparent) border every button has.
    val (h, v) = when {
        small -> 0.7.rem to 0.3.rem
        kind == Btn.GHOST -> 0.55.rem to 0.4.rem
        else -> 1.rem to 0.5.rem
    }
    Row(
        m.clickable(enabled = enabled, onClick = onClick).padding(horizontal = h + 1.dp, vertical = v + 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            TernIcon(icon, contentDescription ?: text.ifEmpty { null }, size = iconSize ?: if (small) 14.dp else 16.dp, tint = fg)
            if (text.isNotEmpty()) Spacer(Modifier.width(0.4.rem))
        }
        if (text.isNotEmpty()) {
            Text(
                text, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontWeight = if (kind == Btn.PRIMARY || kind == Btn.DANGER) FontWeight.SemiBold else FontWeight.Medium,
                fontSize = if (small) 0.88.remSp else 1.remSp, lineHeight = if (small) 1.25.remSp else 1.45.remSp,
            )
        }
    }
}

/** A section title (`.facts h3`: 0.78em, uppercase, faint, bold); [color]/[size] for the side column's `.section-head`. */
@Composable
internal fun FactsHead(text: String, modifier: Modifier = Modifier, color: Color? = null, size: Double = 0.78, spacing: Double = 0.04) {
    val tk = LocalTokens.current
    Text(
        text.uppercase(I18nLocale.current()), color = color ?: tk.faint, fontSize = size.remSp, lineHeight = (size * 1.4).remSp,
        fontWeight = FontWeight.Bold, letterSpacing = (size * 14 * spacing).sp, modifier = modifier,
    )
}

internal object I18nLocale {
    fun current(): java.util.Locale = dev.tern.beta.ui.I18n.locale
}

/**
 * The desktop's `.card` / `.editor` in the phone's detail pane: 1.5rem above and below, full
 * width (its `margin: auto` leaves no side margin on a phone), 1.6rem × 1.8rem inside.
 */
@Composable
internal fun CardBox(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius)
    Column(
        modifier.padding(vertical = 1.5.rem).fillMaxWidth().clip(shape).background(tk.surface).border(1.dp, tk.border, shape)
            .padding(horizontal = 1.8.rem, vertical = 1.6.rem),
        content = content,
    )
}

/** The phone's detail pane (`.detail`): `--well`, below the status bar. */
@Composable
internal fun DetailPane(content: @Composable ColumnScope.() -> Unit) {
    val tk = LocalTokens.current
    Column(Modifier.fillMaxSize().statusBarsPadding().background(tk.well()), content = content)
}

/** A field label (`.stack span`, `legend`: muted, 0.88em, 500). */
@Composable
internal fun FieldLabel(text: String, modifier: Modifier = Modifier) {
    Text(text, color = LocalTokens.current.muted, fontSize = 0.88.remSp, lineHeight = 1.25.remSp, fontWeight = FontWeight.Medium, modifier = modifier)
}

/** A labelled input (`label.stack`: label above, 0.3rem apart). */
@Composable
internal fun Field(
    label: String?, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier,
    placeholder: String = "", keyboard: KeyboardType = KeyboardType.Text, singleLine: Boolean = true, minLines: Int = 1,
    trailing: (@Composable () -> Unit)? = null,
) {
    Column(modifier) {
        if (label != null) {
            FieldLabel(label)
            Spacer(Modifier.height(0.3.rem))
        }
        Input(value, onChange, placeholder = placeholder, keyboard = keyboard, singleLine = singleLine, minLines = minLines, trailing = trailing)
    }
}

/** app.css `input`: surface, 1px border, radius-sm, 0.5rem 0.7rem; [pill] = the search pill (`.search`). */
@Composable
internal fun Input(
    value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier, placeholder: String = "",
    keyboard: KeyboardType = KeyboardType.Text, singleLine: Boolean = true, minLines: Int = 1, pill: Boolean = false,
    leading: (@Composable () -> Unit)? = null, trailing: (@Composable () -> Unit)? = null,
) {
    val tk = LocalTokens.current
    val shape = if (pill) RoundedCornerShape(50) else RoundedCornerShape(tk.radiusSm)
    BasicTextField(
        value, onChange, singleLine = singleLine, minLines = minLines,
        textStyle = TextStyle(color = tk.fg, fontSize = 1.remSp, lineHeight = 1.45.remSp),
        cursorBrush = SolidColor(tk.accent),
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        modifier = modifier.fillMaxWidth(),
        decorationBox = { inner ->
            Row(
                Modifier.clip(shape).background(if (pill) tk.surface2 else tk.surface).border(1.dp, tk.border, shape)
                    .padding(horizontal = if (pill) 0.75.rem else 0.7.rem, vertical = 0.5.rem),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The search pill: icon, 0.4rem gap, then the input's own 0.2rem padding.
                if (leading != null) { leading(); Spacer(Modifier.width(0.6.rem)) }
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, color = tk.faint, fontSize = 1.remSp, lineHeight = 1.45.remSp, maxLines = 1)
                    inner()
                }
                if (trailing != null) trailing()
            }
        },
    )
}

/** Something that opens a picker but looks like an input (the date field). */
@Composable
internal fun InputBox(text: String, placeholder: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, icon: String? = null) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radiusSm)
    Row(
        modifier.clip(shape).background(tk.surface).border(1.dp, tk.border, shape).clickable(onClick = onClick)
            .padding(horizontal = 0.7.rem, vertical = 0.5.rem),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = if (placeholder) tk.faint else tk.fg, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        if (icon != null) { Spacer(Modifier.width(0.6.rem)); TernIcon(icon, null, size = 16.dp, tint = tk.muted) }
    }
}

/** app.css `select`: an input with a chevron on the right; a menu on tap. */
@Composable
internal fun <T> Select(current: T, options: List<Pair<T, String>>, onPick: (T) -> Unit, modifier: Modifier = Modifier) {
    val tk = LocalTokens.current
    var open by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(tk.radiusSm)
    Box(modifier) {
        Row(
            Modifier.clip(shape).background(tk.surface).border(1.dp, tk.border, shape)
                .clickable { open = true }.padding(start = 0.7.rem, end = 0.6.rem, top = 0.5.rem, bottom = 0.5.rem),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(options.firstOrNull { it.first == current }?.second ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(0.5.rem))
            TernIcon("chevron", null, size = 12.dp, tint = hex("#9ca3af"))
        }
        DropdownMenu(open, { open = false }, containerColor = tk.surface) {
            for ((v, l) in options) DropdownMenuItem(text = { Text(l, color = tk.fg) }, onClick = { open = false; onPick(v) })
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
        // `.group-avatar`: the contacts icon on accent-soft.
        val tk = LocalTokens.current
        Box(Modifier.size(size.dp).clip(CircleShape).background(tk.accentSoft), contentAlignment = Alignment.Center) {
            TernIcon("contacts", null, size = (size * 0.45).dp, tint = tk.accent)
        }
    } else {
        Avatar(c.displayName.ifBlank { null }, c.emails.firstOrNull()?.value ?: c.displayName, size)
    }
}

/** A coloured account dot (`.dot`, 0.55rem). */
@Composable
internal fun Dot(color: Color, size: Dp = 0.55.rem) {
    Box(Modifier.size(size).clip(CircleShape).background(color))
}
