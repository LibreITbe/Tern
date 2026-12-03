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
import androidx.compose.ui.graphics.Color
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

/** A full-height view with a back arrow (the desktop's wide views on a phone). */
@OptIn(ExperimentalMaterial3Api::class)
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
        Scaffold(
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets.statusBars,
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                    title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = tk.titleSize, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp) },
                    navigationIcon = { IconButton({ nav.back() }) { TernIcon("left", tr("Back")) } },
                    actions = actions,
                )
            },
        ) { pad ->
            LazyColumn(Modifier.padding(pad).fillMaxSize(), contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 24.dp)) {
                if (subtitle != null) item { Muted(subtitle, Modifier.padding(start = 4.dp, bottom = 12.dp)) }
                content()
            }
        }
    }
}

@Composable
internal fun Muted(text: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) {
    Text(text, modifier, color = LocalTokens.current.muted, style = MaterialTheme.typography.bodySmall, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

/** The desktop's `.card`: a bordered, half-see-through block with an uppercase heading. */
@Composable
internal fun TodayCard(
    title: String,
    icon: String,
    modifier: Modifier = Modifier,
    link: String? = null,
    onLink: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val tk = LocalTokens.current
    Column(
        modifier.fillMaxWidth().padding(bottom = 12.dp)
            .clip(RoundedCornerShape(tk.radius))
            .background(tk.surface.copy(alpha = 0.7f))
            .border(BorderStroke(1.dp, tk.border), RoundedCornerShape(tk.radius))
            .padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 8.dp)) {
            TernIcon(icon, null, size = 16.dp, tint = tk.muted)
            Spacer(Modifier.width(7.dp))
            Text(title.uppercase(I18n.locale), color = tk.muted, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp, modifier = Modifier.weight(1f))
            if (link != null && onLink != null) {
                Text(link, color = tk.accent, fontSize = 13.sp, modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onLink).padding(4.dp))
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
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(who?.name, who?.email ?: "", 30)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    s.from.joinToString(", ") { it.display }.ifBlank { tr("(no sender)") },
                    fontWeight = if (!s.seen) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(shortDate(s.receivedAt), color = tk.muted, fontSize = 12.sp)
            }
            Text(s.subject.ifBlank { tr("(no subject)") }, color = tk.muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (trailing != null) trailing()
    }
}

/** A small ghost button (text, optional icon). */
@Composable
internal fun Ghost(label: String, icon: String? = null, color: Color = LocalTokens.current.accent, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { TernIcon(icon, null, size = 15.dp, tint = color); Spacer(Modifier.width(5.dp)) }
        Text(label, color = color, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

/** An icon-only dismiss / action button. */
@Composable
internal fun IconAction(icon: String, label: String, tint: Color = LocalTokens.current.muted, onClick: () -> Unit) {
    IconButton(onClick, Modifier.size(36.dp)) { TernIcon(icon, label, size = 16.dp, tint = tint) }
}

/** The primary gradient button. */
@Composable
internal fun PrimaryButton(label: String, icon: String? = null, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Row(
        modifier.clip(RoundedCornerShape(LocalTokens.current.radius)).background(primaryBrush()).clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) { TernIcon(icon, null, size = 17.dp, tint = Color.White); Spacer(Modifier.width(8.dp)) }
        Text(label, color = Color.White, fontWeight = FontWeight.SemiBold)
    }
}

/** A selectable chip (filters, tabs). */
@Composable
internal fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    val tk = LocalTokens.current
    Text(
        label,
        Modifier.padding(end = 6.dp, bottom = 6.dp).clip(RoundedCornerShape(999.dp))
            .background(if (selected) tk.navSelectedBg else tk.surface.copy(alpha = 0.6f))
            .border(1.dp, if (selected) tk.accent.copy(alpha = 0.5f) else tk.border, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp),
        color = if (selected) tk.navSelectedFg else tk.fg, fontSize = 14.sp,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
    )
}

/** The quiet empty state (big icon, one line). */
@Composable
internal fun Calm(icon: String, text: String) {
    val tk = LocalTokens.current
    Column(Modifier.fillMaxWidth().padding(vertical = 48.dp, horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        TernIcon(icon, null, size = 44.dp, tint = tk.muted)
        Spacer(Modifier.height(10.dp))
        Text(text, color = tk.muted, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

@Composable
internal fun Loading(text: String? = null) {
    Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp)
        if (text != null) { Spacer(Modifier.height(10.dp)); Muted(text) }
    }
}

/** Section heading inside a view (not a card). */
@Composable
internal fun SectionTitle(text: String) {
    Text(text.uppercase(I18n.locale), color = LocalTokens.current.muted, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp,
        modifier = Modifier.padding(start = 4.dp, top = 14.dp, bottom = 6.dp))
}

/** A pane-coloured block for list content. */
@Composable
internal fun Pane(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val tk = LocalTokens.current
    Column(modifier.fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(tk.radius)).background(tk.paneBg).padding(vertical = 4.dp), content = content)
}

/** Refreshes when a sync of any account brings something new. */
@Composable
internal fun OnSynced(block: suspend () -> Unit) {
    LaunchedEffect(Unit) {
        TernApp.instance.accounts.events.collect { if (it is dev.tern.beta.sync.AppEvent.Synced) block() }
    }
}
