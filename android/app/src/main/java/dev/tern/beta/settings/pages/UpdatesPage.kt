package dev.tern.beta.settings.pages

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import dev.tern.beta.BuildConfig
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.*
import dev.tern.core.misc.BetaRelease
import dev.tern.core.misc.RELEASES_API
import dev.tern.core.misc.newerVersion
import dev.tern.core.misc.newestBetaApk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Settings › Updates (UpdatePanel.svelte in its Android "apk" mode): asks GitHub's release list
 * for the newest Tern Beta APK (an asset named `Tern-Beta_<version>….apk`) and links to it;
 * Android installs it over Tern Beta (same signing key). Desktop and Tauri releases have no
 * such asset, so until the first beta is published this says there is no update channel yet.
 */
object BetaUpdates {
    sealed class Result {
        data class Available(val release: BetaRelease) : Result()
        data class UpToDate(val at: Long) : Result()
        data object NoChannel : Result()
    }

    /** The newer beta found by the last check (the start-up check or Settings › Updates), for the banner. */
    val available = kotlinx.coroutines.flow.MutableStateFlow<BetaRelease?>(null)

    private val http by lazy { OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build() }

    suspend fun check(): Result = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(RELEASES_API).header("Accept", "application/vnd.github+json").header("User-Agent", "Tern").build()
        val body = http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("could not check for updates: HTTP ${r.code}")
            r.body.string()
        }
        val newest = newestBetaApk(Json.parseToJsonElement(body)) ?: return@withContext Result.NoChannel
        if (newerVersion(newest.version, BuildConfig.VERSION_NAME)) Result.Available(newest).also { available.value = newest }
        else Result.UpToDate(System.currentTimeMillis() / 1000).also { available.value = null }
    }
}

@Composable
fun UpdatesPage() {
    val tk = LocalTokens.current
    val s by Prefs.value.collectAsState()
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<BetaUpdates.Result?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notes by remember { mutableStateOf(false) }
    fun check() {
        busy = true; error = null
        scope.launch {
            runCatching { BetaUpdates.check() }.onSuccess { result = it }.onFailure { error = translateMessage(it.message ?: "could not check for updates") }
            busy = false
        }
    }
    LaunchedEffect(Unit) { if (s.checkUpdates) check() }

    SettingRow(tr("Version")) { Text("Tern Beta ${BuildConfig.VERSION_NAME}", color = tk.fg, fontWeight = FontWeight(550)) }
    SettingRow(tr("Updates"), divider = false) {
        CheckLine(tr("Check for updates automatically"), s.checkUpdates) { v -> Prefs.update { it.copy(checkUpdates = v) } }
    }
    val r = result
    Row(horizontalArrangement = Arrangement.spacedBy(0.6.rem), modifier = Modifier.padding(vertical = 0.4.rem)) {
        if (r is BetaUpdates.Result.Available) {
            Btn(tr("Download the update"), { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(r.release.apk))) } })
            if (r.release.notes != null) Btn(tr("What's new"), { notes = !notes }, kind = Kind.GHOST)
        } else {
            Btn(if (busy) tr("Checking…") else tr("Check now"), ::check, kind = Kind.SECONDARY, enabled = !busy)
        }
    }
    when {
        error != null -> ErrorLine(error)
        r is BetaUpdates.Result.Available -> Text(tr("Version {version} is available.", "version" to r.release.version), color = tk.fg)
        r is BetaUpdates.Result.NoChannel -> Text(tr("No update channel yet: Tern Beta isn't published as a release. Updates come with each new test build."), color = tk.muted)
        r is BetaUpdates.Result.UpToDate -> Text(tr("Tern is up to date (checked {when}).", "when" to fmtDateTime(r.at)), color = tk.muted)
    }
    if (notes && r is BetaUpdates.Result.Available) {
        Text(r.release.notes ?: "", color = tk.fg, fontFamily = FontFamily.Monospace, fontSize = 0.85.remSp, modifier = Modifier.padding(vertical = 0.5.rem))
    }
    Spacer(Modifier.height(0.6.rem))
    Hint(tr("Tern asks github.com for the newest release; nothing about you or your mail is sent. Updates are signed and checked before they are installed."))
    Label(tr("Tern Beta"))
    Hint(tr("The native Android version of Tern, a mail client for Stalwart."))
    // Settings › Help on the desktop (Android has no Help tab).
    Label(tr("Help"))
    SettingRow(tr("Welcome tour"), divider = false) {
        Btn(tr("Show the tour again"), { Tour.start() }, kind = Kind.SECONDARY)
    }
}

/** Setting row: the version whose banner was closed ("Later"). */
private const val DISMISSED = "update_dismissed"

/**
 * "Version X is available" (UpdateBanner.svelte, its Android "apk" mode): shown on the main
 * screens while a newer beta is known, until closed for that version. "Download the update"
 * opens the APK link in the browser; Android installs it over Tern Beta.
 */
@Composable
fun UpdateBanner(modifier: Modifier = Modifier) {
    val r by BetaUpdates.available.collectAsState()
    val release = r ?: return
    val tk = LocalTokens.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val db = dev.tern.beta.TernApp.instance.db.settings()
    val dismissed by db.watch(DISMISSED).collectAsState(release.version)
    if (dismissed == release.version) return
    var notes by remember { mutableStateOf(false) }
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(tk.radius)
    Column(
        modifier.fillMaxWidth().shadow(8.dp, shape).clip(shape).background(tk.surface).border(1.dp, tk.border, shape)
            .semantics { liveRegion = LiveRegionMode.Polite; contentDescription = tr("Update") }
            .padding(horizontal = 1.rem, vertical = 0.85.rem),
        verticalArrangement = Arrangement.spacedBy(0.6.rem),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
            TernIcon("download", null, size = 18.dp, tint = tk.accent)
            Text(tr("Version {version} is available", "version" to release.version), color = tk.fg, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Box(Modifier.clip(shape).clickable(onClickLabel = tr("Later")) {
                scope.launch { db.put(dev.tern.beta.store.SettingRow(DISMISSED, release.version)) }
            }.semantics { contentDescription = tr("Later") }.padding(horizontal = 0.45.rem, vertical = 0.15.rem)) {
                Text("✕", color = tk.muted, fontSize = 0.85.remSp)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(0.5.rem, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            if (release.notes != null) Btn(tr("What's new"), { notes = !notes }, kind = Kind.GHOST)
            Btn(tr("Download the update"), { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.apk))) } })
        }
        if (notes && release.notes != null) {
            Text(release.notes ?: "", color = tk.fg, fontFamily = FontFamily.Monospace, fontSize = 0.85.remSp,
                modifier = Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()))
        }
    }
}
