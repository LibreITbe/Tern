package dev.tern.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.os.PowerManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : TauriActivity() {
  /** The system bars and keyboard around the app, in CSS pixels. */
  private val insets = Insets()
  private var web: WebView? = null

  /** A share or mailto: link waiting for the page (JSON; Bridge.takeShare). */
  @Volatile private var pendingShare: String? = null

  /** A tapped Tern notification's id, waiting for the page (Bridge.takeNotificationTap).
   *  The notification plugin reports a tap without saying which notification it was. */
  @Volatile private var pendingTap: Int = -1

  /** A module chosen from the launcher icon's shortcuts (Today, Calendar), waiting
   *  for the page (Bridge.takeModule). */
  @Volatile private var pendingModule: String? = null

  // A quick sideways swipe of one finger, seen here because touches on a message
  // body go to its (script-less) frame and never reach the page. The page decides
  // what it means (MailView: newer / older message) via window.ternSwipe; every
  // touch still goes to the WebView as usual.
  private var swipeX = 0f
  private var swipeY = 0f
  private var swipeAt = 0L
  private var swipeOne = false

  // Two fingers spreading or pinching (the mail frame can't see gestures either):
  // the page follows it live (window.ternPinch('start' | 'move' | 'end', scale, x, y),
  // scale relative to the start, x/y the fingers' midpoint in CSS pixels).
  private var pinchFrom = 0f
  private var pinching = false
  private var pinchSent = 1f

  private fun spread(ev: MotionEvent): Float =
    Math.hypot((ev.getX(0) - ev.getX(1)).toDouble(), (ev.getY(0) - ev.getY(1)).toDouble()).toFloat()

  private fun pinch(phase: String, ev: MotionEvent, scale: Float) {
    val density = resources.displayMetrics.density
    val x = (ev.getX(0) + ev.getX(1)) / 2f / density
    val y = (ev.getY(0) + ev.getY(1)) / 2f / density
    web?.evaluateJavascript("window.ternPinch && window.ternPinch('$phase', $scale, $x, $y)", null)
  }

  override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
    when (ev.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        swipeX = ev.rawX
        swipeY = ev.rawY
        swipeAt = ev.eventTime
        swipeOne = true
        pinchFrom = 0f
      }
      MotionEvent.ACTION_POINTER_DOWN -> {
        swipeOne = false
        if (ev.pointerCount == 2) {
          pinchFrom = spread(ev)
          pinching = false
        } else pinchFrom = 0f
      }
      MotionEvent.ACTION_MOVE -> if (pinchFrom > 0f && ev.pointerCount == 2) {
        val scale = spread(ev) / pinchFrom
        // Only a real spread or pinch counts (two fingers scrolling together don't).
        if (!pinching && Math.abs(scale - 1f) > 0.04f) {
          pinching = true
          pinchSent = 1f
          pinch("start", ev, 1f)
        }
        // Only changes the eye can see (touch events come faster than the screen).
        if (pinching && Math.abs(scale - pinchSent) > 0.005f) {
          pinchSent = scale
          pinch("move", ev, scale)
        }
      }
      MotionEvent.ACTION_POINTER_UP -> if (pinchFrom > 0f) {
        if (pinching && ev.pointerCount == 2) pinch("end", ev, spread(ev) / pinchFrom)
        pinchFrom = 0f
        pinching = false
      }
      MotionEvent.ACTION_CANCEL -> {
        swipeOne = false
        if (pinching && ev.pointerCount >= 2) pinch("end", ev, spread(ev) / pinchFrom)
        pinchFrom = 0f
        pinching = false
      }
      MotionEvent.ACTION_UP -> if (swipeOne) {
        swipeOne = false
        val dx = ev.rawX - swipeX
        val dy = ev.rawY - swipeY
        val width = resources.displayMetrics.widthPixels
        if (ev.eventTime - swipeAt < 600 && Math.abs(dx) > width * 0.22f && Math.abs(dx) > Math.abs(dy) * 2.5f) {
          val density = resources.displayMetrics.density
          val dir = if (dx < 0) "left" else "right"
          web?.evaluateJavascript(
            "window.ternSwipe && window.ternSwipe('$dir', ${swipeX / density}, ${swipeY / density})", null
          )
        }
      }
    }
    return super.dispatchTouchEvent(ev)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    // Opened by "Share" or a mail link: the page asks for it once it's ready.
    if (savedInstanceState == null) {
      readShare(intent)
      readTap(intent)
      readModule(intent)
    }
  }

  /** The launcher icon's shortcuts (res/xml/shortcuts.xml): open a module. */
  private fun readModule(intent: Intent?): Boolean {
    intent ?: return false
    if (intent.action != "dev.tern.app.OPEN") return false
    val module = intent.getStringExtra("module") ?: return false
    if (module !in setOf("today", "mail", "calendar", "contacts")) return false
    pendingModule = module
    intent.action = null
    return true
  }

  /** Opened by tapping one of Tern's notifications (the plugin's intent extras). */
  private fun readTap(intent: Intent?): Boolean {
    intent ?: return false
    if (intent.getStringExtra("NotificationUserAction") != "tap") return false
    val id = intent.getIntExtra("NotificationId", Int.MIN_VALUE)
    if (id == Int.MIN_VALUE) return false
    pendingTap = id
    return true
  }

  /** On screen (between onResume and onPause). */
  private var resumed = false

  override fun onResume() {
    super.onResume()
    resumed = true
  }

  override fun onPause() {
    resumed = false
    super.onPause()
  }

  override fun onNewIntent(intent: Intent) {
    // The notification plugin delivers its buttons through this activity, which
    // brings Tern to the front. Archive, Mark as read and a reply typed in the
    // notification ("send:") are done in Rust without the page, so if Tern was in
    // the background it goes straight back there.
    val action = intent.getStringExtra("NotificationUserAction")
    val background =
      !resumed && action != null &&
        (action.startsWith("archive:") || action.startsWith("read:") || action.startsWith("send:"))
    super.onNewIntent(intent)
    setIntent(intent)
    if (background) {
      window.decorView.postDelayed({ moveTaskToBack(true) }, 300)
    }
    if (readShare(intent)) {
      web?.evaluateJavascript("window.dispatchEvent(new Event('tern-share'))", null)
    }
    if (readTap(intent)) {
      web?.evaluateJavascript("window.dispatchEvent(new Event('tern-notification-tap'))", null)
    }
    if (readModule(intent)) {
      web?.evaluateJavascript("window.dispatchEvent(new Event('tern-module'))", null)
    }
  }

  /** "Share" from another app (text, links, files) or a mailto: link. Only
   *  plain values go to the page: the files are content:// URIs Android lets Tern
   *  read (Rust opens them, picked.rs). */
  private fun readShare(intent: Intent?): Boolean {
    intent ?: return false
    val share = JSONObject()
    when (intent.action) {
      Intent.ACTION_SENDTO, Intent.ACTION_VIEW -> {
        val data = intent.data ?: return false
        if (!data.scheme.equals("mailto", ignoreCase = true)) return false
        share.put("mailto", data.toString())
      }
      Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
        val files = JSONArray()
        streams(intent).forEach { files.put(it.toString()) }
        share.put("files", files)
      }
      else -> return false
    }
    intent.getStringArrayExtra(Intent.EXTRA_EMAIL)?.let { share.put("to", JSONArray(it.toList())) }
    intent.getStringArrayExtra(Intent.EXTRA_CC)?.let { share.put("cc", JSONArray(it.toList())) }
    intent.getStringArrayExtra(Intent.EXTRA_BCC)?.let { share.put("bcc", JSONArray(it.toList())) }
    intent.getStringExtra(Intent.EXTRA_SUBJECT)?.let { share.put("subject", it) }
    intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.let { share.put("text", it.toString()) }
    pendingShare = share.toString()
    // Handled: don't hand the same intent over again (rotation, coming back).
    intent.action = null
    return true
  }

  @Suppress("DEPRECATION")
  private fun streams(intent: Intent): List<Uri> {
    val list = mutableListOf<Uri>()
    if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
      val many: ArrayList<out Parcelable>? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
          intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM)
      many?.forEach { (it as? Uri)?.let(list::add) }
    } else {
      val one: Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
          intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri
      one?.let(list::add)
    }
    // Only documents shared with us; never our own files.
    return list.filter { it.scheme == "content" && it.authority != "$packageName.fileprovider" }
  }

  // Tern draws edge to edge. The WebView doesn't report the navigation bar or the
  // keyboard to CSS, so the page asks here (window.TernInsets, read by
  // compact.svelte.ts) and is told when they change ("tern-insets" event).
  // Only numbers are exposed; mail is shown in script-less frames anyway.
  override fun onWebViewCreate(webView: WebView) {
    web = webView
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

  /** Fingerprint, face or the phone's own screen lock (PIN, pattern, password). */
  private fun lockAuthenticators(): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
      BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
    else BiometricManager.Authenticators.BIOMETRIC_WEAK

  private fun unlockResult(ok: Boolean) {
    web?.evaluateJavascript(
      "window.dispatchEvent(new CustomEvent('tern-unlock', { detail: $ok }))", null
    )
  }

  /** What the UI may ask of Android (window.TernAndroid; android.svelte.ts). */
  inner class Bridge {
    /** The app lock can be used: the phone has a screen lock or biometrics set up. */
    @JavascriptInterface
    fun canLock(): Boolean =
      BiometricManager.from(this@MainActivity).canAuthenticate(lockAuthenticators()) ==
        BiometricManager.BIOMETRIC_SUCCESS ||
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
          getSystemService(android.app.KeyguardManager::class.java).isDeviceSecure)

    /** Show Android's unlock prompt; the page hears `tern-unlock` (detail: ok). */
    @JavascriptInterface
    fun unlock(title: String, subtitle: String) {
      runOnUiThread {
        val prompt = BiometricPrompt(
          this@MainActivity,
          ContextCompat.getMainExecutor(this@MainActivity),
          object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) =
              unlockResult(true)
            override fun onAuthenticationError(code: Int, message: CharSequence) =
              unlockResult(false)
          }
        )
        val info = BiometricPrompt.PromptInfo.Builder().setTitle(title).setSubtitle(subtitle)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
          info.setAllowedAuthenticators(lockAuthenticators())
        } else {
          @Suppress("DEPRECATION")
          info.setDeviceCredentialAllowed(true)
        }
        try {
          prompt.authenticate(info.build())
        } catch (e: Exception) {
          unlockResult(false)
        }
      }
    }

    /** Keep Tern's content out of the recent-apps overview and screenshots. */
    @JavascriptInterface
    fun setSecure(on: Boolean) {
      runOnUiThread {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
      }
    }

    /** The share or mailto: link waiting, once (JSON or null). */
    @JavascriptInterface
    fun takeShare(): String? {
      val share = pendingShare
      pendingShare = null
      return share
    }

    /** The module chosen from a launcher shortcut, once (null: none). */
    @JavascriptInterface
    fun takeModule(): String? {
      val module = pendingModule
      pendingModule = null
      return module
    }

    /** A short vibration as feedback: "tick" (a swipe reaches its action),
     *  "long" (long press), "confirm" (an action happened). Follows the
     *  system's touch-feedback setting; needs no permission. */
    @JavascriptInterface
    fun haptic(kind: String) {
      val constant = when (kind) {
        "long" -> HapticFeedbackConstants.LONG_PRESS
        "confirm" ->
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) HapticFeedbackConstants.CONFIRM
          else HapticFeedbackConstants.VIRTUAL_KEY
        else -> HapticFeedbackConstants.CLOCK_TICK
      }
      runOnUiThread { web?.performHapticFeedback(constant) }
    }

    /** "Open with…": hands an attachment Rust wrote to cache/open/ (open_attachment)
     *  to the app the user picks or set as default, with read access to that one
     *  file only. Anything outside cache/open/ is refused. No app for the type:
     *  the page gets `tern-open-failed`. */
    @JavascriptInterface
    fun openFile(path: String, mime: String): Boolean {
      val base = File(cacheDir, "open").canonicalFile
      val file = File(path).canonicalFile
      if (!file.path.startsWith(base.path + File.separator) || !file.isFile) return false
      val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", file)
      val type = mime.lowercase().takeIf { Regex("^[a-z0-9.+-]+/[a-z0-9.+-]+$").matches(it) } ?: "application/octet-stream"
      val view = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, type)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      runOnUiThread {
        try {
          startActivity(view)
        } catch (e: ActivityNotFoundException) {
          web?.evaluateJavascript("window.dispatchEvent(new Event('tern-open-failed'))", null)
        }
      }
      return true
    }

    /** The phone's accent colour from the wallpaper (Material You, Android 12+),
     *  as #rrggbb; "" on older versions. */
    @JavascriptInterface
    fun systemAccent(): String {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return ""
      val color = resources.getColor(android.R.color.system_accent1_600, theme)
      return String.format("#%06x", color and 0xffffff)
    }

    /** The tapped notification's id, once (-1: none). */
    @JavascriptInterface
    fun takeNotificationTap(): Int {
      val id = pendingTap
      pendingTap = -1
      return id
    }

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
