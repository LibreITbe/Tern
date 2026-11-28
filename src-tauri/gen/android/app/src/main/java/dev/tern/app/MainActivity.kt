package dev.tern.app

import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

class MainActivity : TauriActivity() {
  /** The system bars and keyboard around the app, in CSS pixels. */
  private val insets = Insets()

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
  }

  // Tern draws edge to edge. The WebView doesn't report the navigation bar or the
  // keyboard to CSS, so the page asks here (window.TernInsets, read by
  // compact.svelte.ts) and is told when they change ("tern-insets" event).
  // Only numbers are exposed; mail is shown in script-less frames anyway.
  override fun onWebViewCreate(webView: WebView) {
    webView.addJavascriptInterface(insets, "TernInsets")
    ViewCompat.setOnApplyWindowInsetsListener(webView) { view, all ->
      val density = view.resources.displayMetrics.density
      val bars = all.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
      )
      val keyboard = all.getInsets(WindowInsetsCompat.Type.ime())
      insets.top = bars.top / density
      insets.bottom = maxOf(bars.bottom, keyboard.bottom) / density
      webView.evaluateJavascript("window.dispatchEvent(new Event('tern-insets'))", null)
      ViewCompat.onApplyWindowInsets(view, all)
    }

    // The back gesture first asks the page (compact.svelte.ts: closes the newest
    // drawer, message or composer); when nothing is open, Android goes back as usual.
    // Added after Tauri's own callback, so it is asked first.
    val back = object : OnBackPressedCallback(true) {
      override fun handleOnBackPressed() {
        webView.evaluateJavascript("window.ternBack ? window.ternBack() : false") { handled ->
          if (handled != "true") {
            isEnabled = false
            moveTaskToBack(true)
            isEnabled = true
          }
        }
      }
    }
    onBackPressedDispatcher.addCallback(this, back)
  }

  class Insets {
    @Volatile var top = 0f
    @Volatile var bottom = 0f

    @JavascriptInterface fun top(): Float = top
    @JavascriptInterface fun bottom(): Float = bottom
  }
}
