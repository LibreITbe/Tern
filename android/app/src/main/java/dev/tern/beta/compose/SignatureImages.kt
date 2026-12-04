package dev.tern.beta.compose

import android.annotation.SuppressLint
import android.util.Base64
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.LocalTokens
import dev.tern.beta.ui.RemoteImages
import dev.tern.core.jmap.TernJson
import dev.tern.core.render.cleanHtml
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jsoup.Jsoup
import kotlin.coroutines.resume

/**
 * Web images of the user's own signatures in the editors (CLAUDE.md, security rules: "One
 * exception, chosen by the user"). The editor page blocks every network load, so it shows a
 * copy fetched here with the reader's remote-image rules ([RemoteImages]: no cookies, 15 s,
 * ≤ 5 MB, raster sniffed) as a `data:` URL, the original kept in `data-tern-remote`
 * (desktop: `signature_image` → `remote::preview`). Reading the editor back puts the link
 * back ([restore], RichEditor.svelte `getHtml`), so neither the copy nor the attribute ever
 * reaches a saved draft or sent mail; the sanitizer still decides which links stay.
 */
object SignatureImages {
    const val ATTR = "data-tern-remote"
    private const val MAX_CACHE_BYTES = 8 * 1024 * 1024

    /** URL → data: URL, oldest first (small: signature logos). */
    private val cache = LinkedHashMap<String, String>(16, 0.75f, true)

    /** `data:` copies of [urls] (https only); failures are left out and tried again next time. */
    suspend fun dataUrls(urls: Collection<String>): Map<String, String> {
        val want = urls.filter { it.startsWith("https://", ignoreCase = true) }.distinct()
        if (want.isEmpty()) return emptyMap()
        val missing = synchronized(cache) { want.filter { it !in cache } }
        if (missing.isNotEmpty()) {
            val got = runCatching { RemoteImages.fetch(missing) }.getOrDefault(emptyMap())
            synchronized(cache) {
                got.forEach { (u, img) -> cache[u] = "data:${img.mimeType};base64," + Base64.encodeToString(img.data, Base64.NO_WRAP) }
                while (cache.size > 1 && cache.values.sumOf { it.length } > MAX_CACHE_BYTES) cache.remove(cache.keys.first())
            }
        }
        return synchronized(cache) { want.mapNotNull { u -> cache[u]?.let { u to it } }.toMap() }
    }

    /** The `src` of every image in [html] (as the DOM gives it back: entities decoded). */
    fun sources(html: String): List<String> =
        Jsoup.parseBodyFragment(html).select("img[src]").map { it.attr("src") }.distinct()

    /**
     * Run in the editor: images whose `src` is a key of [map] show the fetched copy and keep
     * the link in [ATTR]. Setting attributes from script fires no `input`, so it isn't an edit.
     */
    fun inlineScript(map: Map<String, String>): String {
        val m = JsonObject(map.mapValues { JsonPrimitive(it.value) })
        return "(function(m){document.querySelectorAll('img').forEach(function(i){var s=i.getAttribute('src');" +
            "if(s&&Object.prototype.hasOwnProperty.call(m,s)){i.setAttribute('$ATTR',s);i.setAttribute('src',m[s]);}});})($m)"
    }

    /**
     * The editor's HTML with each [ATTR] image's link back in `src` (only links [allowed]
     * accepts; others keep the copy) and the attribute gone. HTML without it is returned as is.
     */
    fun restore(html: String, allowed: (String) -> Boolean): String {
        if (!html.contains(ATTR)) return html
        val doc = Jsoup.parseBodyFragment(html)
        doc.outputSettings().prettyPrint(false)
        for (img in doc.select("img[$ATTR]")) {
            val url = img.attr(ATTR)
            if (url.startsWith("https://", ignoreCase = true) && allowed(url)) img.attr("src", url)
            img.removeAttr(ATTR)
        }
        return doc.body().html()
    }

    /** Shows the copies of [own] links found in [web]'s content (call after loading / changing it). */
    suspend fun inlineIn(web: WebView, own: Collection<String>) {
        val html = readEditor(web) ?: return
        val present = sources(html).filter { it in own }
        if (present.isEmpty()) return
        val map = dataUrls(present)
        if (map.isNotEmpty()) web.evaluateJavascript(inlineScript(map), null)
    }
}

/** The editor page's body as the WebView serialises it (copies and attributes included). */
internal suspend fun readEditor(web: WebView): String? = evalString(web, "document.body.innerHTML")

/**
 * The editor's HTML with every shown copy back as its link ([allowed] links only; null = any
 * https link) and no [SignatureImages.ATTR] left. Done on a copy of the page in the page, so
 * the serialisation is the editor's own (an untouched draft doesn't look changed).
 */
internal suspend fun readRestored(web: WebView, allowed: Collection<String>?): String? {
    val ok = allowed?.let { kotlinx.serialization.json.JsonArray(it.map(::JsonPrimitive)).toString() } ?: "null"
    val a = SignatureImages.ATTR
    val h = evalString(web, "(function(ok){var b=document.body.cloneNode(true);b.querySelectorAll('img[$a]').forEach(function(i){var u=i.getAttribute('$a')||'';" +
        "if(/^https:\\/\\//i.test(u)&&(ok===null||ok.indexOf(u)>=0))i.setAttribute('src',u);i.removeAttribute('$a');});return b.innerHTML;})($ok)") ?: return null
    // Belt and braces: nothing of the copies' bookkeeping may reach a draft.
    return SignatureImages.restore(h) { allowed == null || it in allowed }
}

private suspend fun evalString(web: WebView, script: String): String? {
    val raw = suspendCancellableCoroutine<String?> { c -> web.evaluateJavascript(script) { c.resume(it) } }
    return runCatching { (TernJson.parseToJsonElement(raw ?: "\"\"") as JsonPrimitive).content }.getOrNull()
}

/** Lets the signature editor's owner read the content when saving. */
class RichEditorHandle {
    internal var web: WebView? = null

    /** The signature as written: web images back as links (sanitizeSignature decides the rest). */
    suspend fun html(): String? {
        val w = web ?: return null
        return readRestored(w, null)
    }
}

/**
 * The signature editor (Settings › Writing; RichEditor.svelte, as in the composer): the
 * composer's editor page and formatting bar (no images or attachments: the server keeps
 * signatures under 2 KB), pastes cleaned in Kotlin, web images shown through [SignatureImages].
 * [onChange] gets the content (restored) with `user = false` for the editor's first reading
 * (its own serialisation, not an edit).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SignatureRichEditor(initial: String, handle: RichEditorHandle, onChange: (html: String, user: Boolean) -> Unit, onError: (String) -> Unit, modifier: Modifier = Modifier) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var web by remember { mutableStateOf<WebView?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var last by remember { mutableStateOf<String?>(null) }
    val token = remember { java.util.UUID.randomUUID().toString() }
    fun js(cmd: String) { web?.evaluateJavascript(cmd, null) }
    suspend fun read(user: Boolean) {
        val h = handle.html() ?: return
        if (h != last) { last = h; onChange(h, user) }
    }
    val bridge = remember { EditorBridge(token) }
    bridge.onInput = { scope.launch { read(true) } }
    bridge.onPaste = { html, text ->
        val clean = if (html.isBlank()) "" else runCatching { dev.tern.core.render.sanitizePaste(html) }.getOrDefault("")
        when {
            clean.isNotBlank() -> js("window.__ternPut&&window.__ternPut(${JsonPrimitive(clean)})")
            text.isNotEmpty() -> js("window.__ternText&&window.__ternText(${JsonPrimitive(text)})")
        }
    }
    // Files don't fit in a signature (embedded images make it larger than the server allows).
    bridge.onFile = { _, _, _ -> }
    // Typing is reported at most twice a second; this catches the last keystrokes too.
    LaunchedEffect(loaded) {
        if (!loaded) return@LaunchedEffect
        while (true) { delay(1000); read(true) }
    }
    val dark = tk.dark && Prefs.current.darkMessages
    val page = remember(initial) {
        editorPage(cleanHtml(initial, emptyList(), signature = true), dark, css(tk.surface), css(tk.fg), css(tk.muted), Prefs.current.spellCheck)
    }
    Column(modifier) {
        FormatBar(::js, onImage = null, onAttach = null, onError = onError)
        AndroidView(
            modifier = Modifier.fillMaxWidth().height(220.dp).graphicsLayer { clip = true },
            factory = { c ->
                WebView(c).apply {
                    settings.javaScriptEnabled = true // only for evaluateJavascript; the page has no scripts (CSP)
                    addJavascriptInterface(bridge, EditorBridge.NAME)
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.blockNetworkLoads = true
                    setBackgroundColor(if (dark) android.graphics.Color.TRANSPARENT else android.graphics.Color.WHITE)
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest) = true
                        override fun onPageFinished(view: WebView, url: String?) {
                            view.evaluateJavascript(PASTE_SCRIPT.replace("__TOKEN__", token).replace("__MAX__", EditorBridge.MAX_FILE_BYTES.toString()), null)
                            scope.launch {
                                read(false)
                                loaded = true
                                // Every https image is the user's own here (sanitizeSignature keeps them).
                                val h = readEditor(view) ?: return@launch
                                SignatureImages.inlineIn(view, SignatureImages.sources(h).filter { it.startsWith("https://", ignoreCase = true) })
                            }
                        }
                    }
                    loadDataWithBaseURL(null, page, "text/html", "utf-8", null)
                    web = this
                    handle.web = this
                }
            },
        )
    }
}
