package dev.tern.beta.today

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.sqlite.db.SimpleSQLiteQuery
import dev.tern.beta.TernApp
import dev.tern.beta.store.SettingRow
import dev.tern.beta.ui.*
import dev.tern.core.jmap.TernJson
import dev.tern.core.model.BodyPart
import dev.tern.core.model.FullEmail
import dev.tern.core.model.Identity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

// Shared look and data helpers of the Today module and the smart views (the desktop's
// TodayView card style: uppercase muted headings with an icon, rows with a 30px avatar).

internal fun nowSecs(): Long = System.currentTimeMillis() / 1000

internal fun startOfToday(): Long = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toEpochSecond()

/** "Wednesday 3 December" in the chosen language. */
internal fun longDay(unix: Long): String =
    Instant.ofEpochSecond(unix).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("EEEE d MMMM", I18n.locale))

internal fun dayLabel(unix: Long): String =
    Instant.ofEpochSecond(unix).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(I18n.locale))

internal fun timeLabel(unix: Long): String =
    Instant.ofEpochSecond(unix).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(I18n.locale))

/** "2026-12-24" → a medium date. */
internal fun ymdLabel(ymd: String): String = runCatching {
    LocalDate.parse(ymd).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(I18n.locale))
}.getOrDefault(ymd)

/** Cache access by plain SQL (the module adds no DAO to the database). */
internal object Db {
    private val app get() = TernApp.instance

    suspend fun <T> query(sql: String, vararg args: Any?, map: (android.database.Cursor) -> T): List<T> = withContext(Dispatchers.IO) {
        app.db.query(SimpleSQLiteQuery(sql, args)).use { c ->
            val out = ArrayList<T>()
            while (c.moveToNext()) out += map(c)
            out
        }
    }

    /** List rows (columns account, id, threadId, summary, category, receivedAt). */
    suspend fun rows(sql: String, vararg args: Any?): List<Row> = withContext(Dispatchers.IO) {
        app.db.mail().rawList(SimpleSQLiteQuery(sql, args)).map { Row(it.account, TernJson.decodeFromString(it.summary)) }
    }

    /** Newest email per conversation in own accounts' inboxes, with an extra condition on `e`. */
    suspend fun inboxRows(where: String = "1", limit: Int = 200, vararg args: Any?): List<Row> = rows(
        """SELECT e.account, e.id, e.threadId, e.summary, e.category, MAX(e.receivedAt) AS receivedAt
           FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
           JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND b.role = 'inbox'
           JOIN account a ON a.key = e.account AND a.sharedFrom IS NULL
           WHERE $where GROUP BY e.account, e.threadId ORDER BY receivedAt DESC LIMIT $limit""",
        *args,
    )

    suspend fun ownAccounts(): List<String> = app.db.accounts().list().filter { it.sharedFrom == null }.map { it.key }

    /** Every own address: identities and sign-in names, lower case. */
    suspend fun ownAddresses(): Set<String> {
        val ids = query("SELECT data FROM identity") { it.getString(0) }
            .mapNotNull { runCatching { TernJson.decodeFromString<Identity>(it).email.lowercase() }.getOrNull() }
        return (ids + app.db.accounts().list().map { it.username.lowercase() }).filter { it.contains('@') }.toSet()
    }

    /** Folder ids by role, per account. */
    suspend fun roles(): Map<String, Map<String, String>> =
        query("SELECT account, role, id FROM mailbox WHERE role IS NOT NULL") { Triple(it.getString(0), it.getString(1), it.getString(2)) }
            .groupBy { it.first }.mapValues { (_, l) -> l.associate { it.second to it.third } }

    /** Cached bodies of these emails. */
    suspend fun bodies(account: String, ids: List<String>): Map<String, FullEmail> = app.accounts.store.bodies(account, ids)

    // Small per-device lists kept in the `setting` table (the desktop keeps them in localStorage).
    suspend fun strings(key: String): List<String> = app.db.settings().get(key)
        ?.let { runCatching { TernJson.decodeFromString(ListSerializer(String.serializer()), it) }.getOrNull() } ?: emptyList()

    suspend fun putStrings(key: String, list: List<String>) =
        app.db.settings().put(SettingRow(key, TernJson.encodeToString(ListSerializer(String.serializer()), list)))
}

/** Plain text of a message (for the text readers: promises, bills, digests). */
internal fun textOf(e: FullEmail): String = e.body.joinToString("\n") { p ->
    when (p) {
        is BodyPart.Text -> p.text
        is BodyPart.Html -> runCatching { dev.tern.core.render.htmlToText(p.html) }.getOrDefault("")
        is BodyPart.Image -> ""
    }
}

/** `--radius-sm` of the current look (app.css). */
internal val Tokens.radiusSm: Dp
    get() = when (Looks.style.value) { Style.GLASS -> 10.dp; Style.AURORA -> 12.dp; else -> 8.dp }

/** The amber of Promises / Keep in touch (`#d97706` mixed toward the text colour). */
internal val Tokens.amber: Color get() = androidx.compose.ui.graphics.lerp(fg, Color(0xFFD97706), 0.82f)

/**
 * A full-height view with a back arrow (the desktop's wide views on a phone): MailView's
 * phone title row over the pane, the view's hint under it.
 */
@Composable
internal fun ViewScaffold(
    title: String,
    nav: Nav,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: LazyListScope.() -> Unit,
) {
    val tk = LocalTokens.current
    Canvas(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().background(tk.paneBg).statusBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 0.7.rem, end = 0.5.rem, top = 0.55.rem, bottom = 0.4.rem).heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(32.dp).clip(RoundedCornerShape(tk.radiusSm)).clickable { nav.back() }, contentAlignment = Alignment.Center) {
                    TernIcon("left", tr("Back"), size = 20.dp, tint = tk.fg)
                }
                Spacer(Modifier.width(0.5.rem))
                Text(
                    title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    fontSize = tk.titleSize, fontWeight = FontWeight(750), letterSpacing = (tk.titleSize.value * -0.02f).sp,
                    style = TextStyle(brush = if (Looks.style.value == Style.AURORA) auroraTitleBrush() else null),
                )
                actions()
            }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 0.9.rem, end = 0.9.rem, top = 0.2.rem, bottom = 1.6.rem)) {
                if (subtitle != null) item { Text(subtitle, color = tk.muted, modifier = Modifier.padding(start = 0.2.rem, end = 0.2.rem, bottom = 0.8.rem)) }
                content()
            }
        }
    }
}

/** `.muted` text: 0.88em of the body. */
@Composable
internal fun Muted(text: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) {
    Text(text, modifier, color = LocalTokens.current.muted, fontSize = 12.3.sp, lineHeight = 17.sp, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

/** The desktop's Today `.card`: a bordered, 70 % surface block with an uppercase heading. */
@Composable
internal fun TodayCard(
    title: String,
    icon: String,
    modifier: Modifier = Modifier,
    link: String? = null,
    onLink: (() -> Unit)? = null,
    /** The link as a quiet ghost button (MoneyCard's "All") instead of an accent link. */
    quietLink: Boolean = false,
    border: Color? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius)
    Column(
        modifier.fillMaxWidth().padding(bottom = 1.rem)
            .clip(shape)
            .background(tk.surface.copy(alpha = tk.surface.alpha * 0.7f))
            .border(BorderStroke(1.dp, border ?: tk.border), shape)
            .padding(start = 1.rem, end = 1.rem, top = 0.9.rem, bottom = 0.7.rem),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 0.6.rem).heightIn(min = 18.dp)) {
            TernIcon(icon, null, size = 16.dp, tint = tk.muted)
            Spacer(Modifier.width(0.45.rem))
            Text(title.uppercase(I18n.locale), color = tk.muted, fontSize = 0.82.remSp, fontWeight = FontWeight.Bold, letterSpacing = 0.46.sp, modifier = Modifier.weight(1f))
            if (link != null && onLink != null) {
                Text(
                    link, color = if (quietLink) tk.muted else tk.accent, fontSize = 0.82.remSp * 0.95f,
                    fontWeight = if (quietLink) FontWeight.Medium else FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(tk.radiusSm)).clickable(onClick = onLink).padding(horizontal = 0.55.rem, vertical = 0.3.rem),
                )
            }
        }
        content()
    }
}

/** The desktop's `mail` snippet: avatar, sender + time, subject. */
@Composable
internal fun MailLine(r: Row, trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    val tk = LocalTokens.current
    val s = r.summary
    val who = s.from.firstOrNull()
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable(onClick = onClick).padding(horizontal = 0.5.rem, vertical = 0.45.rem),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(who?.name, who?.email ?: "", 30)
        Spacer(Modifier.width(0.65.rem))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    s.from.joinToString(", ") { it.display }.ifBlank { tr("(no sender)") },
                    fontWeight = if (!s.seen) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(0.5.rem))
                Text(shortDate(s.receivedAt), color = tk.muted, fontSize = 11.5.sp)
            }
            Text(s.subject.ifBlank { tr("(no subject)") }, color = tk.muted, fontSize = 12.9.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (trailing != null) trailing()
    }
}

/** app.css `button.ghost`: transparent, muted, weight 500 (an icon optional). */
@Composable
internal fun Ghost(label: String, icon: String? = null, color: Color = LocalTokens.current.muted, onClick: () -> Unit) {
    val tk = LocalTokens.current
    Row(
        Modifier.clip(RoundedCornerShape(tk.radiusSm)).clickable(onClick = onClick).padding(horizontal = 0.55.rem, vertical = 0.4.rem),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { TernIcon(icon, null, size = 15.dp, tint = color); Spacer(Modifier.width(0.4.rem)) }
        Text(label, color = color, fontWeight = FontWeight.Medium)
    }
}

/** app.css `button.secondary`: surface, 1px border, weight 500. */
@Composable
internal fun SecondaryButton(label: String, icon: String? = null, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radiusSm)
    Row(
        modifier.clip(shape).background(tk.surface).border(1.dp, tk.border, shape).clickable(onClick = onClick)
            .padding(horizontal = 0.8.rem, vertical = 0.4.rem),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { TernIcon(icon, null, size = 14.dp, tint = tk.fg); Spacer(Modifier.width(0.4.rem)) }
        Text(label, color = tk.fg, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

/** An icon-only dismiss / action button (`button.ghost` with an icon). */
@Composable
internal fun IconAction(icon: String, label: String, tint: Color = LocalTokens.current.muted, onClick: () -> Unit) {
    Box(Modifier.size(36.dp).clip(RoundedCornerShape(LocalTokens.current.radiusSm)).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        TernIcon(icon, label, size = 14.dp, tint = tint)
    }
}

/** app.css `button`: the primary gradient, white, weight 600. */
@Composable
internal fun PrimaryButton(label: String, icon: String? = null, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val tk = LocalTokens.current
    Row(
        modifier.clip(RoundedCornerShape(tk.radiusSm)).background(primaryBrush()).clickable(onClick = onClick)
            .padding(horizontal = 1.rem, vertical = 0.5.rem),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) { TernIcon(icon, null, size = 16.dp, tint = Color.White); Spacer(Modifier.width(0.4.rem)) }
        Text(label, color = Color.White, fontWeight = FontWeight.SemiBold)
    }
}

/** A selectable filter pill. */
@Composable
internal fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    val tk = LocalTokens.current
    Text(
        label,
        Modifier.padding(end = 0.4.rem, bottom = 0.4.rem).clip(RoundedCornerShape(999.dp))
            .background(if (selected) tk.accentSoft else tk.surface2)
            .border(1.dp, if (selected) tk.accent.copy(alpha = 0.45f) else tk.border, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick).padding(horizontal = 0.8.rem, vertical = 0.3.rem),
        color = if (selected) tk.navSelectedFg else tk.muted, fontSize = 0.88.remSp,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
    )
}

/** A small square checkbox (the desktop's native one). */
@Composable
internal fun TickBox(checked: Boolean, label: String, onChange: (Boolean) -> Unit) {
    val tk = LocalTokens.current
    Box(
        Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).clickable { onChange(!checked) }
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(16.dp).clip(RoundedCornerShape(3.dp))
                .background(if (checked) tk.accent else tk.surface)
                .border(1.5.dp, if (checked) tk.accent else tk.muted.copy(alpha = 0.7f), RoundedCornerShape(3.dp)),
            contentAlignment = Alignment.Center,
        ) { if (checked) TernIcon("check", null, size = 12.dp, tint = Color.White) }
    }
}

/** The quiet empty state (`.calm`: big icon, one line). */
@Composable
internal fun Calm(icon: String, text: String) {
    val tk = LocalTokens.current
    Column(Modifier.fillMaxWidth().padding(vertical = 3.rem, horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        TernIcon(icon, null, size = 44.dp, tint = tk.muted)
        Spacer(Modifier.height(0.6.rem))
        Text(text, color = tk.muted, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

@Composable
internal fun Loading(text: String? = null) {
    Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp, color = LocalTokens.current.accent)
        if (text != null) { Spacer(Modifier.height(10.dp)); Muted(text) }
    }
}

/** Section heading inside a view (the wide views' `h2`). */
@Composable
internal fun SectionTitle(text: String) {
    Text(text.uppercase(I18n.locale), color = LocalTokens.current.muted, fontSize = 0.74.remSp, fontWeight = FontWeight.Bold, letterSpacing = 0.73.sp,
        modifier = Modifier.padding(start = 0.2.rem, top = 1.rem, bottom = 0.4.rem))
}

/** A card-like block for list content (Today's `.card` without a heading). */
@Composable
internal fun Pane(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius)
    Column(
        modifier.fillMaxWidth().padding(bottom = 0.7.rem).clip(shape).background(tk.surface.copy(alpha = tk.surface.alpha * 0.7f))
            .border(1.dp, tk.border, shape).padding(vertical = 0.3.rem),
        content = content,
    )
}

/** Refreshes when a sync of any account brings something new. */
@Composable
internal fun OnSynced(block: suspend () -> Unit) {
    LaunchedEffect(Unit) {
        TernApp.instance.accounts.events.collect { if (it is dev.tern.beta.sync.AppEvent.Synced) block() }
    }
}

/** An app.css `input` / `textarea`: surface, 1px border (accent when focused), radius-sm, padding .5rem .7rem. */
@Composable
internal fun Field(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    singleLine: Boolean = false,
    minLines: Int = 1,
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    suffix: (@Composable () -> Unit)? = null,
) {
    val tk = LocalTokens.current
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(tk.radiusSm)
    Column(modifier) {
        if (label != null) {
            Box(Modifier.padding(bottom = 0.25.rem)) {
                CompositionLocalProvider(LocalContentColor provides tk.muted, LocalTextStyle provides LocalTextStyle.current.copy(fontSize = 0.85.remSp, color = tk.muted)) { label() }
            }
        }
        androidx.compose.foundation.text.BasicTextField(
            value, onValueChange, singleLine = singleLine, minLines = minLines,
            textStyle = TextStyle(color = tk.fg, fontSize = 14.sp, lineHeight = 20.sp),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(tk.accent),
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
            decorationBox = { inner ->
                Row(
                    Modifier.fillMaxWidth()
                        .then(if (focused) Modifier.border(3.dp, tk.accentSoft, shape) else Modifier)
                        .clip(shape).background(tk.surface).border(1.dp, if (focused) tk.accent else tk.border, shape)
                        .padding(horizontal = 0.7.rem, vertical = 0.5.rem + 1.dp),
                    verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
                ) {
                    if (leadingIcon != null) {
                        CompositionLocalProvider(LocalContentColor provides tk.faint) { leadingIcon() }
                        Spacer(Modifier.width(0.5.rem))
                    }
                    Box(Modifier.weight(1f)) {
                        if (value.isEmpty() && placeholder != null) {
                            CompositionLocalProvider(LocalContentColor provides tk.faint, LocalTextStyle provides TextStyle(fontSize = 14.sp, color = tk.faint)) { placeholder() }
                        }
                        inner()
                    }
                    if (suffix != null) {
                        Spacer(Modifier.width(0.4.rem))
                        CompositionLocalProvider(LocalContentColor provides tk.muted, LocalTextStyle provides TextStyle(fontSize = 14.sp, color = tk.muted)) { suffix() }
                    }
                }
            },
        )
    }
}
