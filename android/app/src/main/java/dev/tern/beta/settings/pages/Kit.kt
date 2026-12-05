package dev.tern.beta.settings.pages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.store.AccountRow
import dev.tern.beta.sync.SyncEngine
import dev.tern.beta.ui.*
import dev.tern.core.jmap.JmapException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/*
 * Small building blocks for the settings pages, drawn like the desktop's Settings
 * (app.css: bordered inputs with `--radius-sm`, primary / secondary / ghost buttons,
 * muted hints, h3 / h4 headings) rather than Material defaults.
 */

/**
 * Page padding. The settings screen's content column already has the desktop's
 * 1rem side padding (Settings.svelte `.content` on phones), so pages add none.
 */
internal val PagePad = 0.dp

/** `--radius-sm` (about 0.55 x `--radius`). */
@Composable
internal fun radiusSm() = LocalTokens.current.radius * 0.55f

@Composable
internal fun PageColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = PagePad, vertical = 4.dp), content = content)
}

/** A heading inside a page (rules, screener, masked addresses...): a component's `h3`. */
@Composable
internal fun H3(text: String, modifier: Modifier = Modifier) {
    Text(text, fontWeight = FontWeight(650), fontSize = 1.1.remSp, color = LocalTokens.current.fg,
        modifier = modifier.padding(top = 1.4.rem, bottom = 0.5.rem))
}

@Composable
internal fun H4(text: String, modifier: Modifier = Modifier) {
    Text(text, fontWeight = FontWeight(550), color = LocalTokens.current.fg,
        modifier = modifier.padding(top = 0.9.rem, bottom = 0.4.rem))
}

/** Settings.svelte's `.content h4`: 0.74rem, bold, muted capitals, 2rem above. */
@Composable
internal fun Label(text: String, modifier: Modifier = Modifier) {
    Text(text.uppercase(I18n.locale), fontWeight = FontWeight.Bold, fontSize = 0.74.remSp, letterSpacing = (0.74 * 14 * 0.07).sp,
        color = LocalTokens.current.muted, modifier = modifier.padding(top = 2.rem, bottom = 0.4.rem))
}

/** `.hint`: muted text, 0.6rem below. */
@Composable
internal fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(text, color = LocalTokens.current.muted, modifier = modifier.padding(bottom = 0.6.rem))
}

/** `.row + .hint`: the smaller explanation under a row's control. */
@Composable
internal fun RowHint(text: String, modifier: Modifier = Modifier) {
    Text(text, color = LocalTokens.current.muted, fontSize = 0.86.remSp, lineHeight = (0.86 * 14 * 1.45).sp,
        modifier = modifier.padding(top = 0.4.rem, bottom = 0.2.rem))
}

@Composable
internal fun Empty(text: String) {
    Text(text, color = LocalTokens.current.muted, fontStyle = FontStyle.Italic, style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(bottom = 10.dp))
}

@Composable
internal fun ErrorLine(text: String?) {
    if (text.isNullOrBlank()) return
    Text(text, color = LocalTokens.current.danger, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 6.dp))
}

@Composable
internal fun OkLine(text: String) {
    Text(text, color = LocalTokens.current.ok, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 6.dp))
}

/** The desktop's `.warning` box: tinted, rounded. */
@Composable
internal fun WarningBox(text: String) {
    val tk = LocalTokens.current
    val warn = Color(0xFFD97706)
    Text(text, color = tk.fg, style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(8.dp))
            .background(warn.copy(alpha = 0.13f)).border(1.dp, warn.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp))
}

/** A bordered block (the desktop's `section.rule`, cards). */
@Composable
internal fun Card(modifier: Modifier = Modifier, dim: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius * 0.75f)
    Column(
        modifier.fillMaxWidth().padding(bottom = 0.8.rem).clip(shape).background(tk.surface2)
            .border(1.dp, tk.border, shape).padding(0.85.rem).alpha(if (dim) 0.65f else 1f),
        content = content,
    )
}

/** A text input like the desktop's (surface, 1px border, accent border when focused). */
@Composable
internal fun Field(
    value: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    label: String? = null,
    singleLine: Boolean = true,
    minLines: Int = 1,
    enabled: Boolean = true,
    password: Boolean = false,
    mono: Boolean = false,
    keyboard: KeyboardType = KeyboardType.Text,
) {
    val tk = LocalTokens.current
    var focused by remember { mutableStateOf(false) }
    val rs = radiusSm()
    Column(modifier) {
        label?.let { Text(it, color = tk.fg, fontWeight = FontWeight(550), modifier = Modifier.padding(bottom = 0.3.rem)) }
        BasicTextField(
            value, onChange,
            enabled = enabled,
            singleLine = singleLine,
            minLines = minLines,
            textStyle = TextStyle(color = tk.fg, fontSize = 1.remSp, fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default),
            cursorBrush = SolidColor(tk.accent),
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = if (password) KeyboardType.Password else keyboard),
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }.alpha(if (enabled) 1f else 0.55f),
            decorationBox = { inner ->
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(rs)).background(tk.surface)
                        .border(1.dp, if (focused) tk.accent else tk.border, RoundedCornerShape(rs))
                        .padding(horizontal = 0.7.rem, vertical = 0.5.rem),
                ) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, color = tk.faint, fontSize = 1.remSp)
                    inner()
                }
            },
        )
    }
}

/** Buttons: primary (accent gradient), secondary (bordered surface), ghost (text only), danger. */
internal enum class Kind { PRIMARY, SECONDARY, GHOST, DANGER }

@Composable
internal fun Btn(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: Kind = Kind.PRIMARY,
    enabled: Boolean = true,
    icon: String? = null,
    small: Boolean = false,
) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(radiusSm())
    val bg: Modifier = when (kind) {
        Kind.PRIMARY -> Modifier.background(primaryBrush(), shape)
        Kind.SECONDARY -> Modifier.background(tk.surface, shape).border(1.dp, tk.border, shape)
        Kind.GHOST -> Modifier
        Kind.DANGER -> Modifier.background(tk.danger, shape)
    }
    val fg = when (kind) {
        Kind.PRIMARY, Kind.DANGER -> Color.White
        Kind.SECONDARY -> tk.fg
        Kind.GHOST -> tk.muted
    }
    Row(
        // Dimmed only while disabled: a layer that changes from 0.55 to 1 lost the gradient
        // background on some devices (seen on the emulator in a bottom sheet).
        modifier.then(if (enabled) Modifier else Modifier.alpha(0.55f)).clip(shape).then(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = if (small) 0.6.rem else if (kind == Kind.GHOST) 0.7.rem else 1.rem, vertical = if (small) 0.25.rem else 0.5.rem),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(0.4.rem),
    ) {
        icon?.let { TernIcon(it, null, size = if (small) 14.dp else 16.dp, tint = fg) }
        Text(text, color = fg, fontWeight = if (kind == Kind.PRIMARY || kind == Kind.DANGER) FontWeight.SemiBold else FontWeight.Medium,
            fontSize = if (small) 0.88.remSp else 1.remSp)
    }
}

/** An icon-only ghost button (remove ×, trash, arrows). */
@Composable
internal fun IconBtn(icon: String, description: String, onClick: () -> Unit, enabled: Boolean = true, size: Int = 16, rotate: Float = 0f) {
    val tk = LocalTokens.current
    Box(
        Modifier.size(36.dp).clip(RoundedCornerShape(radiusSm())).alpha(if (enabled) 1f else 0.35f).clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { TernIcon(icon, description, size = size.dp, tint = tk.muted, modifier = Modifier.rotate(rotate)) }
}

/**
 * Settings' checkbox-as-switch (Settings.svelte `input[type=checkbox]`): 2.6 x 1.5rem,
 * a white 1.2rem knob, grey (fg 20 %) when off, the accent when on.
 */
@Composable
internal fun TernSwitch(value: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val tk = LocalTokens.current
    val x by androidx.compose.animation.core.animateDpAsState(if (value) (2.6 - 1.2 - 0.15).rem else 0.15.rem, label = "knob")
    Box(
        modifier.size(2.6.rem, 1.5.rem).alpha(if (enabled) 1f else 0.45f).clip(RoundedCornerShape(50))
            .background(if (value) tk.accent else tk.fg.copy(alpha = 0.2f))
            .border(1.dp, tk.fg.copy(alpha = 0.08f), RoundedCornerShape(50))
            .toggleable(value, enabled = enabled, role = androidx.compose.ui.semantics.Role.Switch, onValueChange = onChange),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(Modifier.offset(x = x).size(1.2.rem).clip(RoundedCornerShape(50)).background(Color.White))
    }
}

/**
 * The desktop's `label.check` in Settings: text on the left (weight 550), the switch on
 * the right, and an explanation below it (`label.check + p.hint`: 0.88em, clear of the switch).
 */
@Composable
internal fun SwitchLine(text: String, value: Boolean, hint: String? = null, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val tk = LocalTokens.current
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clickable(enabled = enabled) { onChange(!value) }.padding(top = 0.7.rem, bottom = 0.25.rem),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(1.2.rem),
        ) {
            Text(text, color = tk.fg, fontWeight = FontWeight(550), modifier = Modifier.weight(1f))
            TernSwitch(value, onChange, enabled = enabled)
        }
        hint?.let {
            Text(it, color = tk.muted, fontSize = 0.88.remSp, lineHeight = (0.88 * 14 * 1.45).sp,
                modifier = Modifier.padding(end = 3.8.rem, bottom = 0.6.rem))
        }
    }
}

/** A switch inside a block (`.row label.check`): muted text, switch on the right. */
@Composable
internal fun CheckLine(text: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!value) }.padding(vertical = 0.4.rem),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(1.2.rem),
    ) {
        Text(text, color = LocalTokens.current.muted, modifier = Modifier.weight(1f))
        TernSwitch(value, onChange)
    }
}

/** A `<select>`: bordered box with a chevron, opening a menu. */
@Composable
internal fun <T> Select(
    options: List<Pair<T, String>>,
    selected: T,
    onPick: (T) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    description: String? = null,
) {
    val tk = LocalTokens.current
    var open by remember { mutableStateOf(false) }
    val rs = radiusSm()
    Box(modifier) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(rs)).background(tk.surface)
                .border(1.dp, tk.border, RoundedCornerShape(rs)).clickable { open = true }
                .padding(start = 0.7.rem, end = 0.6.rem, top = 0.5.rem, bottom = 0.5.rem),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val label = options.firstOrNull { it.first == selected }?.second ?: placeholder
            Text(label, color = if (options.any { it.first == selected }) tk.fg else tk.faint, fontSize = 1.remSp,
                maxLines = 1, modifier = Modifier.weight(1f))
            TernIcon("chevron", description, size = 14.dp, tint = tk.faint)
        }
        DropdownMenu(open, { open = false }, containerColor = tk.surface) {
            options.forEach { (v, l) ->
                DropdownMenuItem(
                    text = { Text(l, color = tk.fg, fontWeight = if (v == selected) FontWeight.SemiBold else FontWeight.Normal) },
                    onClick = { open = false; onPick(v) },
                )
            }
        }
    }
}

/**
 * app.css `.segmented` as Settings draws it: a sunken rounded group (surface-2, 1px border,
 * 10px radius, 0.2rem inset) of equal-width choices (0.35rem 0.8rem); the chosen one is a
 * raised surface with `--shadow`. Starts at the left and scrolls sideways when too wide.
 */
@Composable
internal fun <T> Segmented(options: List<Pair<T, String>>, selected: T, onPick: (T) -> Unit, modifier: Modifier = Modifier, fill: Boolean = false) {
    val tk = LocalTokens.current
    val outer = RoundedCornerShape(10.dp)
    val inner = RoundedCornerShape(radiusSm())
    Box(modifier.fillMaxWidth().then(if (fill) Modifier else Modifier.horizontalScroll(rememberScrollState()))) {
        Row(
            (if (fill) Modifier.fillMaxWidth() else Modifier.width(IntrinsicSize.Max)).clip(outer).background(tk.surface2)
                .border(1.dp, tk.border, outer).padding(0.2.rem),
            horizontalArrangement = Arrangement.spacedBy(0.2.rem),
        ) {
            options.forEach { (v, l) ->
                val on = v == selected
                Box(
                    Modifier.weight(1f)
                        .then(if (on) Modifier.shadow(if (tk.dark) 1.dp else 2.dp, inner, clip = false,
                            ambientColor = Color(0x18101828), spotColor = Color(0x18101828)) else Modifier)
                        .clip(inner).background(if (on) tk.surface else Color.Transparent)
                        .selectable(on, role = androidx.compose.ui.semantics.Role.RadioButton) { onPick(v) }
                        .padding(horizontal = 0.8.rem, vertical = 0.35.rem),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(l, color = if (on) tk.fg else tk.muted, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

/**
 * Settings' `.row` on a phone: the label above its control (gap 0.45rem), 0.75rem above
 * and below, a faint line under it; an optional hint below the control.
 */
@Composable
internal fun SettingRow(label: String, hint: String? = null, divider: Boolean = true, content: @Composable () -> Unit) {
    val tk = LocalTokens.current
    Column(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(vertical = 0.75.rem), verticalArrangement = Arrangement.spacedBy(0.45.rem)) {
            Text(label, color = tk.fg, fontWeight = FontWeight(550))
            content()
        }
        if (divider) HorizontalDivider(color = tk.border.copy(alpha = tk.border.alpha * 0.7f))
        hint?.let { RowHint(it) }
    }
}

/** A label on the left, a control on the right (Settings' `.row`), stacked on narrow screens. */
@Composable
internal fun LabeledRow(label: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 0.4.rem), verticalArrangement = Arrangement.spacedBy(0.35.rem)) {
        Text(label, color = LocalTokens.current.fg, fontWeight = FontWeight(550))
        content()
    }
}

/** A removable entry line (sender lists, allowed / blocked). */
@Composable
internal fun EntryLine(text: String, removeLabel: String, enabled: Boolean = true, onRemove: () -> Unit) {
    val tk = LocalTokens.current
    Row(
        Modifier.fillMaxWidth().padding(vertical = 1.dp).clip(RoundedCornerShape(radiusSm())).background(tk.surface2).padding(start = 0.8.rem),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = tk.fg, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        IconBtn("close", removeLabel, onRemove, enabled = enabled, size = 14)
    }
}

/** Own accounts (not shared ones). */
@Composable
internal fun ownAccounts(): List<AccountRow> {
    val all by TernApp.instance.db.accounts().all().collectAsState(emptyList())
    return all.filter { it.sharedFrom == null }
}

internal fun accountLabel(a: AccountRow): String = a.displayName.ifBlank { a.username }

/**
 * The account a page works on: an "Account" select when there are several own
 * accounts (like the desktop's `.row` with a select). Returns the chosen key.
 */
@Composable
internal fun AccountPicker(accounts: List<AccountRow>, key: String?, onPick: (String) -> Unit) {
    if (accounts.size < 2) return
    Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(tr("Account"), color = LocalTokens.current.fg, fontWeight = FontWeight(550), modifier = Modifier.width(96.dp))
        Select(accounts.map { it.key to accountLabel(it) }, key ?: "", onPick, Modifier.weight(1f))
    }
}

/** Remembers the chosen own account (the first by default). */
@Composable
internal fun rememberAccount(accounts: List<AccountRow>): MutableState<String?> {
    val state = remember { mutableStateOf<String?>(null) }
    LaunchedEffect(accounts.map { it.key }) {
        if (state.value == null || accounts.none { it.key == state.value }) state.value = accounts.firstOrNull()?.key
    }
    return state
}

/** Runs a network call with the account's client (online only). */
internal suspend fun <T> online(key: String, block: suspend (SyncEngine) -> T): T =
    TernApp.instance.accounts.withEngine(key, block)

/** An error as the user reads it (offline → "You're offline"). */
internal fun errorText(e: Throwable): String {
    val msg = when (e) {
        is JmapException.Network -> "you're offline"
        else -> e.message ?: "something went wrong"
    }
    return translateMessage(msg).replaceFirstChar { it.uppercase() }
}

/** A JMAP UTCDate (or any ISO instant) as a local date. */
internal fun fmtDate(iso: String?): String {
    if (iso.isNullOrBlank()) return ""
    return runCatching {
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(I18n.locale)
            .format(Instant.parse(iso).atZone(ZoneId.systemDefault()))
    }.getOrDefault(iso.take(10))
}

/** Unix seconds as a local date and time. */
internal fun fmtDateTime(unix: Long): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(I18n.locale)
        .format(Instant.ofEpochSecond(unix).atZone(ZoneId.systemDefault()))

/** Copies text; `sensitive` keeps it out of the clipboard preview (Android 13+). */
internal fun copyText(context: Context, text: String, sensitive: Boolean = false) {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText("Tern", text)
    if (sensitive && Build.VERSION.SDK_INT >= 33) {
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    }
    cm.setPrimaryClip(clip)
}

/** A thin rule between blocks. */
@Composable
internal fun Separator() {
    HorizontalDivider(color = LocalTokens.current.border.copy(alpha = LocalTokens.current.border.alpha * 0.7f), modifier = Modifier.padding(vertical = 0.75.rem))
}
