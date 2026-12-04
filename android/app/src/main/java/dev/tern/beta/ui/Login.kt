package dev.tern.beta.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.sync.AuthMethod
import kotlinx.coroutines.launch

/** Discovery found no server: the Server field appears with a hint instead of an error. */
private class ServerNotFound : Exception()

/**
 * Sign-in (Login.svelte): a card over the canvas with the app tile, Password / Browser,
 * the address, the Server field only when discovery fails or on "Change", and Sign in.
 */
@Composable
fun LoginScreen(onDone: () -> Unit, onCancel: (() -> Unit)? = null, prefill: String = "") {
    val tk = LocalTokens.current
    var email by remember { mutableStateOf(prefill) }
    var server by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var browserMode by remember { mutableStateOf(false) }
    var showServer by remember { mutableStateOf(false) }
    /** The domain discovery failed for (the hint under the Server field). */
    var notFoundFor by remember { mutableStateOf<String?>(null) }
    /** The browser sign-in in progress (cancel_login on the desktop): cancelled by Cancel. */
    var signInJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    /** True while the browser is open and Tern waits for the redirect. */
    var browserWaiting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current

    /** The server typed, or found from the address like the desktop. */
    suspend fun serverUrl(): String = if (server.isNotBlank()) server.let {
            when {
                it.startsWith("https://") || it.startsWith("http://") -> it
                // Plain http only to this device (local test servers), like the desktop's ServerUrl.
                it.startsWith("127.0.0.1") || it.startsWith("localhost") -> "http://$it"
                else -> "https://$it"
            }
        }
        else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { dev.tern.core.jmap.discoverServer(email) }?.server
            ?: run {
                // Not found: ask for the server (the desktop's Server field with its hint).
                notFoundFor = email.substringAfter('@', "").ifBlank { null }
                showServer = true
                throw ServerNotFound()
            }

    // Browser sign-in (Stalwart's OAuth; also for accounts with two-factor sign-in).
    fun browserSignIn() {
        busy = true; error = null
        signInJob = scope.launch {
            try {
                val url = serverUrl(); server = url
                val meta = dev.tern.core.oauth.discoverStalwart(url)
                val redirect = dev.tern.beta.auth.OAuthRedirect.URI
                val clientId = dev.tern.core.oauth.register(meta, "Tern", redirect)
                val p = dev.tern.core.oauth.beginRedirect(meta, clientId, redirect)
                val waiting = kotlinx.coroutines.CompletableDeferred<Map<String, String>>()
                dev.tern.beta.auth.OAuthRedirect.waiting = waiting
                browserWaiting = true
                androidx.browser.customtabs.CustomTabsIntent.Builder().setShowTitle(true).build()
                    .launchUrl(context, android.net.Uri.parse(p.authorizeUrl))
                val params = kotlinx.coroutines.withTimeoutOrNull(5 * 60_000L) { waiting.await() }
                    ?: throw IllegalStateException(tr("sign-in timed out; please try again"))
                val tokens = p.complete(params)
                val refresh = tokens.refresh ?: throw IllegalStateException(tr("The server gave no refresh token; Tern can't stay signed in."))
                TernApp.instance.accounts.addAccount(url, email, refresh,
                    AuthMethod.OAuth(meta.issuer, clientId, meta.tokenEndpoint, meta.revocationEndpoint))
                onDone()
            } catch (e: ServerNotFound) {
                error = null
            } catch (e: kotlinx.coroutines.CancellationException) {
                error = null
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            } finally {
                // A cancelled attempt finishes after Cancel: leave a newer attempt alone.
                if (signInJob == null || signInJob === coroutineContext[kotlinx.coroutines.Job]) {
                    busy = false; browserWaiting = false; signInJob = null
                    dev.tern.beta.auth.OAuthRedirect.waiting = null
                }
            }
        }
    }

    /** Stops waiting for the browser at once (desktop `cancel`): the form is usable again. */
    fun cancelBrowserSignIn() {
        dev.tern.beta.auth.OAuthRedirect.waiting?.cancel()
        signInJob?.cancel()
        signInJob = null; busy = false; browserWaiting = false; error = null
    }

    fun passwordSignIn() {
        busy = true; error = null
        scope.launch {
            try {
                // No server typed: find it like the desktop (PACC, the domain, autoconfig hosts, mail., jmap.).
                val url = serverUrl()
                server = url
                TernApp.instance.accounts.addAccount(url, email, password, AuthMethod.Basic)
                onDone()
            } catch (e: ServerNotFound) {
                error = null
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            } finally { busy = false }
        }
    }

    Canvas(Modifier.fillMaxSize()) {
    BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(vertical = 1.rem),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // `form.card`: width min(24rem, 92vw), padding 2rem, --radius, --shadow-lg, gap 0.95rem.
        val cardShape = RoundedCornerShape(tk.radius)
        Column(
            Modifier.widthIn(max = 24.rem).fillMaxWidth(0.92f)
                .shadow(24.dp, cardShape, ambientColor = Color(0x2E101828), spotColor = Color(0x2E101828))
                .clip(cardShape).background(tk.surface).border(1.dp, tk.border, cardShape)
                .padding(2.rem),
            verticalArrangement = Arrangement.spacedBy(0.95.rem),
        ) {
            // The app tile (TernMark tile, 48px) with its indigo glow.
            TernMark(48.dp, tile = true, modifier = Modifier.shadow(12.dp, RoundedCornerShape(23), ambientColor = Color(0x994F46E5), spotColor = Color(0x994F46E5)))
            Column {
                Text(tr("Welcome to Tern"), fontSize = 1.45.remSp, lineHeight = (1.45 * 14 * 1.25).sp, fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.01 * 1.45 * 14).sp, color = tk.fg, modifier = Modifier.padding(top = 0.3.rem))
                Text(tr("Sign in to your mail account."), color = tk.muted, modifier = Modifier.padding(top = 0.35.rem, bottom = 0.2.rem))
            }
            // `.segmented`: Password / Browser.
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(tk.surface2).border(1.dp, tk.border, RoundedCornerShape(10.dp)).padding(0.2.rem),
                horizontalArrangement = Arrangement.spacedBy(0.2.rem),
            ) {
                for ((browser, label) in listOf(false to "Password", true to "Browser")) {
                    val on = browserMode == browser
                    val shape = RoundedCornerShape(tk.radius * 0.55f)
                    Box(
                        Modifier.weight(1f)
                            .then(if (on) Modifier.shadow(1.dp, shape, ambientColor = Color(0x1A101828), spotColor = Color(0x1A101828)) else Modifier)
                            .clip(shape).background(if (on) tk.surface else Color.Transparent)
                            .clickable(enabled = !busy || browserWaiting) {
                                if (browserWaiting && !browser) cancelBrowserSignIn()
                                browserMode = browser; error = null
                            }.padding(0.4.rem),
                        contentAlignment = Alignment.Center,
                    ) { Text(tr(label), fontWeight = FontWeight.Medium, color = if (on) tk.fg else tk.muted) }
                }
            }
            LoginField(tr("Email address"), email, {
                email = it.trim()
                // A new address is looked up again (unless the server was typed).
                if (!showServer) server = ""
            }, placeholder = "you@example.com", keyboard = KeyboardType.Email)
            if (showServer) {
                LoginField(tr("Server"), server, { server = it.trim() }, placeholder = "mail.example.com", keyboard = KeyboardType.Uri) {
                    notFoundFor?.let { d -> Hint(tr("Couldn't find the mail server for {domain}. Enter its address.", "domain" to d)) }
                }
            } else if (server.isNotBlank()) {
                // The server found earlier, with "Change" (`.server-line.found`).
                Row(Modifier.padding(top = 0.dp).offset(y = (-0.4).rem), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                    val host = server.substringAfter("://").substringBefore('/')
                    Text(tr("Mail server: {host}", "host" to host), fontSize = (0.9 * 14).sp, color = tk.muted, modifier = Modifier.weight(1f, fill = false))
                    Text(tr("Change"), fontSize = (0.9 * 14).sp, color = tk.accent, textDecoration = TextDecoration.Underline,
                        modifier = Modifier.clickable(enabled = !busy) { showServer = true; notFoundFor = null })
                }
            }
            if (!browserMode) {
                LoginField(tr("Password"), password, { password = it }, keyboard = KeyboardType.Password, secret = true) {
                    Hint(tr("Two-factor authentication? Use \"Browser\" above, or an app password from your mail server's account settings."))
                }
            } else {
                Hint(tr("Your browser opens your mail server's sign-in page. Two-factor codes are entered there."))
            }
            error?.let { Text(translateMessage(it), color = tk.danger) }
            if (browserWaiting) {
                Text(tr("Waiting for you to finish signing in in your browser…"), color = tk.muted)
                // `button.secondary` (Login.svelte's Cancel while waiting).
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radius * 0.55f)).background(tk.surface)
                        .border(1.dp, tk.border, RoundedCornerShape(tk.radius * 0.55f)).clickable { cancelBrowserSignIn() }
                        .padding(horizontal = 1.rem, vertical = 0.5.rem),
                    contentAlignment = Alignment.Center,
                ) { Text(tr("Cancel"), color = tk.fg, fontWeight = FontWeight.Medium) }
            } else {
            // Submit: full width, the primary gradient, padding 0.65rem 1rem.
            val ready = if (browserMode) email.contains('@') else email.isNotBlank() && password.isNotBlank()
            Box(
                Modifier.padding(top = 0.3.rem).fillMaxWidth().alpha(if (busy) 0.55f else 1f)
                    .clip(RoundedCornerShape(tk.radius * 0.55f)).background(primaryBrush())
                    .clickable(enabled = !busy) { if (ready) { if (browserMode) browserSignIn() else passwordSignIn() } }
                    .padding(horizontal = 1.rem, vertical = 0.65.rem),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (busy) tr("Signing in…") else if (browserMode) tr("Continue in browser") else tr("Sign in"),
                    color = Color.White, fontWeight = FontWeight.SemiBold,
                )
            }
            onCancel?.let { cancel ->
                // `button.secondary`.
                Box(
                    Modifier.fillMaxWidth().alpha(if (busy) 0.55f else 1f).clip(RoundedCornerShape(tk.radius * 0.55f)).background(tk.surface)
                        .border(1.dp, tk.border, RoundedCornerShape(tk.radius * 0.55f)).clickable(enabled = !busy, onClick = cancel)
                        .padding(horizontal = 1.rem, vertical = 0.5.rem),
                    contentAlignment = Alignment.Center,
                ) { Text(tr("Cancel"), color = tk.fg, fontWeight = FontWeight.Medium) }
            }
            }
        }
    }
    }
    }
}

/** `small` under a field: normal weight, muted, a bit smaller. */
@Composable
private fun Hint(text: String) {
    Text(text, fontSize = (0.83 * 14).sp, lineHeight = (0.83 * 14 * 1.45).sp, color = LocalTokens.current.muted)
}

/** A label above an input (Login.svelte `label`: weight 500, 0.3rem gap; app.css inputs). */
@Composable
private fun LoginField(
    label: String, value: String, onChange: (String) -> Unit, placeholder: String = "", keyboard: KeyboardType = KeyboardType.Text,
    secret: Boolean = false, below: @Composable () -> Unit = {},
) {
    val tk = LocalTokens.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(tk.radius * 0.55f)
    Column(verticalArrangement = Arrangement.spacedBy(0.3.rem)) {
        Text(label, fontWeight = FontWeight.Medium, color = tk.fg)
        BasicTextField(
            value, onChange, singleLine = true, interactionSource = interaction,
            textStyle = TextStyle(fontSize = 14.sp, lineHeight = 20.3.sp, color = tk.fg),
            cursorBrush = SolidColor(tk.accent),
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = keyboard),
            modifier = Modifier.fillMaxWidth()
                // Focus: accent border + a 3px soft ring (app.css `input:focus`).
                .drawBehind {
                    if (focused) {
                        val ring = 3.dp.toPx(); val r = (tk.radius * 0.55f).toPx() + ring
                        drawRoundRect(tk.accentSoft, Offset(-ring, -ring), Size(size.width + 2 * ring, size.height + 2 * ring), CornerRadius(r, r))
                    }
                }
                .clip(shape).background(tk.surface).border(1.dp, if (focused) tk.accent else tk.border, shape),
            decorationBox = { inner ->
                Box(Modifier.padding(horizontal = 0.7.rem, vertical = 0.5.rem)) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, color = tk.faint, fontSize = 14.sp)
                    inner()
                }
            },
        )
        below()
    }
}
