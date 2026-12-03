package dev.tern.beta.ui

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * App lock (port of AppLock.svelte + MainActivity.unlock): covers everything until the phone's
 * fingerprint/face or screen lock answers; locks at start and after the chosen time away.
 * A UI lock, not encryption.
 */
object AppLock {
    val locked = mutableStateOf(false)
    @Volatile var awayAt = 0L
    @Volatile var prompting = false

    const val AUTH = BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL

    fun available(a: FragmentActivity) = BiometricManager.from(a).canAuthenticate(AUTH) == BiometricManager.BIOMETRIC_SUCCESS

    fun unlock(a: FragmentActivity, onDone: (Boolean) -> Unit = {}) {
        if (prompting) return
        prompting = true
        val prompt = BiometricPrompt(a, ContextCompat.getMainExecutor(a), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) { prompting = false; locked.value = false; onDone(true) }
            override fun onAuthenticationError(code: Int, msg: CharSequence) { prompting = false; onDone(false) }
        })
        prompt.authenticate(BiometricPrompt.PromptInfo.Builder().setTitle(tr("Unlock Tern")).setAllowedAuthenticators(AUTH).build())
    }
}

@Composable
fun LockScreen(onUnlock: () -> Unit) {
    val tk = LocalTokens.current
    Canvas(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            TernMark(size = 96.dp, tile = true)
            Spacer(Modifier.height(24.dp))
            Text(tr("Tern is locked"), fontSize = 24.sp, fontWeight = FontWeight.Bold, color = tk.fg)
            Spacer(Modifier.height(24.dp))
            Button(onUnlock) { Text(tr("Unlock")) }
        }
    }
    LaunchedEffect(Unit) { onUnlock() }
}
