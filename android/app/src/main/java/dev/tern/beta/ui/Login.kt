package dev.tern.beta.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.tern.beta.TernApp
import dev.tern.beta.sync.AuthMethod
import kotlinx.coroutines.launch

/** Sign-in with address + password (browser sign-in and server discovery come with the OAuth port). */
@Composable
fun LoginScreen(onDone: () -> Unit, onCancel: (() -> Unit)? = null, prefill: String = "") {
    var email by remember { mutableStateOf(prefill) }
    var server by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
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
            ?: throw IllegalStateException(tr("Tern couldn't find the mail server for this address. Type the server's address."))

    // Browser sign-in (Stalwart's OAuth; also for accounts with two-factor sign-in).
    fun browserSignIn() {
        busy = true; error = null
        scope.launch {
            try {
                val url = serverUrl(); server = url
                val meta = dev.tern.core.oauth.discoverStalwart(url)
                val redirect = dev.tern.beta.auth.OAuthRedirect.URI
                val clientId = dev.tern.core.oauth.register(meta, "Tern", redirect)
                val p = dev.tern.core.oauth.beginRedirect(meta, clientId, redirect)
                val waiting = kotlinx.coroutines.CompletableDeferred<Map<String, String>>()
                dev.tern.beta.auth.OAuthRedirect.waiting = waiting
                androidx.browser.customtabs.CustomTabsIntent.Builder().setShowTitle(true).build()
                    .launchUrl(context, android.net.Uri.parse(p.authorizeUrl))
                val params = kotlinx.coroutines.withTimeoutOrNull(5 * 60_000L) { waiting.await() }
                    ?: throw IllegalStateException(tr("sign-in timed out; please try again"))
                val tokens = p.complete(params)
                val refresh = tokens.refresh ?: throw IllegalStateException(tr("The server gave no refresh token; Tern can't stay signed in."))
                TernApp.instance.accounts.addAccount(url, email, refresh,
                    AuthMethod.OAuth(meta.issuer, clientId, meta.tokenEndpoint, meta.revocationEndpoint))
                onDone()
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            } finally { busy = false; dev.tern.beta.auth.OAuthRedirect.waiting = null }
        }
    }

    Canvas(Modifier.fillMaxSize()) {
    Column(
        Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(32.dp))
        Text(tr("Welcome to Tern"), fontSize = LocalTokens.current.titleSize * 1.2f, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
        Text(tr("Sign in to your Stalwart mail server."), color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(
            email, { email = it.trim() }, label = { Text(tr("Email address")) }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            server, { server = it.trim() }, label = { Text(tr("Server (optional)")) }, singleLine = true,
            placeholder = { Text("https://mail.example.com") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            password, { password = it }, label = { Text(tr("Password or app password")) }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
        )
        error?.let { Text(translateMessage(it), color = MaterialTheme.colorScheme.error) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            onCancel?.let { TextButton(it) { Text(tr("Cancel")) } }
            Button(
                enabled = !busy && email.isNotBlank() && password.isNotBlank(),
                onClick = {
                    busy = true; error = null
                    scope.launch {
                        try {
                            // No server typed: find it like the desktop (PACC, the domain, autoconfig hosts, mail., jmap.).
                            val url = serverUrl()
                            server = url
                            TernApp.instance.accounts.addAccount(url, email, password, AuthMethod.Basic)
                            onDone()
                        } catch (e: Exception) {
                            error = e.message ?: e.javaClass.simpleName
                        } finally { busy = false }
                    }
                },
            ) { Text(if (busy) tr("Signing in…") else tr("Sign in")) }
        }
        TextButton(enabled = !busy && email.contains('@'), onClick = ::browserSignIn) { Text(tr("Sign in with the browser")) }
        Text(tr("Accounts with two-factor sign-in use the browser, or an app password."), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    }
}
