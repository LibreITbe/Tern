package dev.tern.beta.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.tern.beta.TernApp
import dev.tern.core.model.FullEmail
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(row: Row, mailbox: String?, onBack: () -> Unit, onReply: (FullEmail, String) -> Unit) {
    val app = TernApp.instance
    val scope = rememberCoroutineScope()
    var emails by remember(row.key) { mutableStateOf<List<FullEmail>?>(null) }
    var error by remember(row.key) { mutableStateOf<String?>(null) }

    LaunchedEffect(row.key) {
        try {
            val list = app.accounts.withEngine(row.account) { it.loadThread(row.summary.threadId) }
            emails = list.sortedByDescending { it.receivedAt }
            if (list.any { !it.seen }) MailData.act(row, "read", mailbox)
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
        }
    }

    fun act(action: String) {
        scope.launch { MailData.act(row, action, mailbox) }
        if (action in setOf("archive", "trash", "spam", "destroy", "unread")) onBack()
    }

    val tk = LocalTokens.current
    Canvas(Modifier.fillMaxSize()) {
    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                title = {},
                navigationIcon = { IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Back")) } },
                actions = {
                    IconButton({ act("archive") }) { Icon(Icons.Outlined.Archive, tr("Archive")) }
                    IconButton({ act("trash") }) { Icon(Icons.Outlined.Delete, tr("Delete")) }
                    IconButton({ act("unread") }) { Icon(Icons.Outlined.MarkEmailUnread, tr("Mark as unread")) }
                    val flagged = emails?.any { it.flagged } ?: row.summary.flagged
                    IconButton({ act(if (flagged) "unflag" else "flag") }) {
                        Icon(if (flagged) Icons.Filled.Flag else Icons.Outlined.Flag, tr("Flag"))
                    }
                },
            )
        },
        bottomBar = {
            val newest = emails?.firstOrNull()
            if (newest != null) {
                Surface(color = tk.paneBg) {
                    Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                        TextButton({ onReply(newest, "reply") }) { Icon(Icons.AutoMirrored.Filled.Reply, null); Spacer(Modifier.width(6.dp)); Text(tr("Reply")) }
                        TextButton({ onReply(newest, "replyAll") }) { Icon(Icons.AutoMirrored.Filled.ReplyAll, null); Spacer(Modifier.width(6.dp)); Text(tr("Reply all")) }
                        TextButton({ onReply(newest, "forward") }) { Icon(Icons.AutoMirrored.Filled.Forward, null); Spacer(Modifier.width(6.dp)); Text(tr("Forward")) }
                    }
                }
            }
        },
    ) { pad ->
        val list = emails
        when {
            error != null -> Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) { Text(translateMessage(error!!), color = MaterialTheme.colorScheme.error) }
            list == null -> Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else -> LazyColumn(Modifier.padding(pad).fillMaxSize().background(tk.paneBg)) {
                item {
                    Text(row.summary.subject.ifBlank { tr("(no subject)") }, fontSize = tk.titleSize * 0.85f, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(16.dp))
                }
                items(list, key = { it.id }) { e -> MessageCard(row.account, e, expandedAtStart = e == list.first() || !e.seen) }
            }
        }
    }
    }
}

@Composable
private fun MessageCard(account: String, e: FullEmail, expandedAtStart: Boolean) {
    var expanded by remember(e.id) { mutableStateOf(expandedAtStart) }
    val who = e.from.firstOrNull()
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Avatar(who?.name, who?.email ?: "", 36)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(who?.display ?: tr("(no sender)"), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (expanded) tr("to {who}", "who" to (e.to + e.cc).joinToString(", ") { it.display }) else e.preview,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                Instant.ofEpochSecond(e.sentAt ?: e.receivedAt).atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(I18n.locale)),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (expanded) MailBody(account, e)
        HorizontalDivider()
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MailBody(account: String, e: FullEmail) {
    val dark = isSystemInDarkTheme()
    val context = androidx.compose.ui.platform.LocalContext.current
    var doc by remember(e.id, dark) { mutableStateOf<RenderedBody?>(null) }
    LaunchedEffect(e.id, dark) {
        val images = mutableMapOf<String, dev.tern.core.render.InlineImage>()
        val engine = TernApp.instance.accounts.engine(account)
        for ((key, a) in BodyRender.wantedImages(e)) {
            if (a.size > 5_000_000) continue
            val bytes = runCatching { engine?.blob(a.blobId, a.name ?: "image", a.mimeType) }.getOrNull() ?: continue
            images[key] = dev.tern.core.render.InlineImage(a.mimeType, bytes)
        }
        doc = BodyRender.render(e, images, emptyMap(), dark)
    }
    val d = doc ?: return Box(Modifier.fillMaxWidth().height(80.dp))
    AndroidView(
        modifier = Modifier.fillMaxWidth(),
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.blockNetworkLoads = true
                settings.loadWithOverviewMode = true
                settings.useWideViewPort = false
                isVerticalScrollBarEnabled = false
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val url = request.url
                        if (url.scheme in setOf("http", "https", "mailto")) {
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        }
                        return true
                    }
                }
            }
        },
        update = { w -> w.loadDataWithBaseURL(null, d.html, "text/html", "utf-8", null) },
    )
}
