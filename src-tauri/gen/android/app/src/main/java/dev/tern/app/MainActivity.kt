package dev.tern.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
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
    webView.addJavascriptInterface(Bridge(), "TernAndroid")
    ViewCompat.setOnApplyWindowInsetsListener(webView) { view, all ->
      val density = view.resources.displayMetrics.density
      val bars = all.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
      )
      val keyboard = all.getInsets(WindowInsetsCompat.Type.ime())
      insets.top = bars.top / density
      insets.bottom = maxOf(bars.bottom, keyboard.bottom) / density
      insets.left = bars.left / density
      insets.right = bars.right / density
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

  /** What the UI may ask of Android (window.TernAndroid; android.svelte.ts). */
  inner class Bridge {
    /** "Stay connected" on or off (Settings › Notifications). */
    @JavascriptInterface
    fun setStayConnected(on: Boolean) {
      runOnUiThread { ConnectionService.setEnabled(this@MainActivity, on) }
    }

    @JavascriptInterface
    fun notificationsAllowed(): Boolean =
      Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Android 13+ asks the user once; later the app's settings page is the way. */
    @JavascriptInterface
    fun askNotifications() {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
      runOnUiThread { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1) }
    }

    @JavascriptInterface
    fun openNotificationSettings() {
      runOnUiThread {
        startActivity(
          Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        )
      }
    }

    /** Android's page for the "Tern is connected" notification (to hide it: some
     *  launchers count it in the app icon's badge). */
    @JavascriptInterface
    fun openConnectionNotificationSettings() {
      runOnUiThread {
        startActivity(
          Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, "connection")
        )
      }
    }

    @JavascriptInterface
    fun batteryExempt(): Boolean =
      getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    /** The system dialog "Let Tern always run in the background?". */
    @JavascriptInterface
    fun askBatteryExemption() {
      runOnUiThread {
        startActivity(
          Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        )
      }
    }
  }

  class Insets {
    @Volatile var top = 0f
    @Volatile var bottom = 0f
    @Volatile var left = 0f
    @Volatile var right = 0f

    @JavascriptInterface fun top(): Float = top
    @JavascriptInterface fun bottom(): Float = bottom
    @JavascriptInterface fun left(): Float = left
    @JavascriptInterface fun right(): Float = right
  }
}
