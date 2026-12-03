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
                            val url = if (server.isNotBlank()) server.let { if (it.startsWith("http")) it else "https://$it" }
                            else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { dev.tern.core.jmap.discoverServer(email) }?.server
                                ?: throw IllegalStateException(tr("Tern couldn't find the mail server for this address. Type the server's address."))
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
    }
    }
}
