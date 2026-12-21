package dev.tern.beta.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.webkit.WebView
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.staticCompositionLocalOf

/** The reader's scrolling column: pinch zoom scrolls it so the point under the fingers stays put. */
val LocalBodyScroll = staticCompositionLocalOf<ScrollState?> { null }

/**
 * The message body's WebView, with Tern's own pinch zoom instead of WebView's built-in one.
 * The body sits in the reader's scrolling column at its full height, so the built-in zoom
 * (which zooms inside the view and resizes it afterwards) clipped the zoomed page while the
 * fingers moved and then jumped. Here a two-finger gesture is reported to Compose
 * ([onPinch]: start / move / end with the scale since the start and the first focus point, in
 * view pixels) and never reaches WebView; one-finger touches (links, sideways scrolling of a
 * zoomed page) do. Like the Tauri phone app: Compose stretches the view while the fingers move
 * (GPU), and on release the page is laid out again at the new size.
 */
@SuppressLint("ViewConstructor")
class ZoomWebView(context: Context) : WebView(context) {
    enum class Phase { START, MOVE, END }

    var onPinch: ((Phase, Float, Float, Float) -> Unit)? = null

    /** Pinched bigger than fit-to-width (set by the reader). */
    var zoomedIn = false

    /** Moves the reader's column by a vertical distance (view pixels) while panning; returns what it used. */
    var onPanY: ((Float) -> Float)? = null

    /**
     * Does a one-finger drag move the page freely (zoomed in, or wider than the view)? Then Tern
     * pans it itself: sideways inside the page and up/down by moving the reader, both at once,
     * following the finger, with a fling after. Left to WebView and the reader's column, a drag
     * went one way at a time and switched between them (jerky).
     */
    fun pans(): Boolean = zoomedIn || contentWidth() > width + 2

    /** The page's laid-out width in view pixels (more than [getWidth] when it scrolls sideways). */
    fun contentWidth(): Int = computeHorizontalScrollRange()

    init { synchronized(live) { live[this] = Unit } }

    companion object {
        private val live = java.util.WeakHashMap<ZoomWebView, Unit>()

        /**
         * Is (rawX, rawY) on a body that scrolls sideways (zoomed in, or wider than the screen)?
         * A sideways swipe there scrolls the message; it must not open the next one.
         */
        fun scrollsSidewaysAt(rawX: Float, rawY: Float): Boolean {
            val views = synchronized(live) { live.keys.toList() }
            val at = IntArray(2)
            return views.any { v ->
                if (!v.isAttachedToWindow || !v.isShown || v.width == 0) return@any false
                v.getLocationOnScreen(at)
                rawX >= at[0] && rawX < at[0] + v.width && rawY >= at[1] && rawY < at[1] + v.height &&
                    (v.zoomedIn || v.contentWidth() > v.width + 2)
            }
        }
    }

    /** Two fingers are down: the distance and midpoint they started at. */
    private var twoFingers = false
    private var startSpan = 0f
    /** Zooming: from a 4 % change in the fingers' distance until every finger is up. */
    private var pinching = false
    private var ended = false
    private var scale = 1f
    private var fx = 0f
    private var fy = 0f

    private var panning = false
    private var tracker: android.view.VelocityTracker? = null
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    /** Sideways position kept as a float (scrollX is whole pixels; slow drags would round away). */
    private var panX = 0f
    private val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val scroller = android.widget.OverScroller(context)
    private var flinging = false

    /** Screen coordinates (the view itself moves while the reader scrolls under the finger). */
    private fun track(t: android.view.VelocityTracker, e: MotionEvent) {
        val r = MotionEvent.obtain(e)
        r.setLocation(e.rawX, e.rawY)
        t.addMovement(r)
        r.recycle()
    }

    private fun panBy(dx: Float, dy: Float) {
        val maxX = (contentWidth() - width).coerceAtLeast(0).toFloat()
        if (kotlin.math.abs(panX - scrollX) >= 1f) panX = scrollX.toFloat()
        panX = (panX + dx).coerceIn(0f, maxX)
        val x = panX.toInt()
        if (x != scrollX) scrollTo(x, 0)
        if (dy != 0f) onPanY?.invoke(dy)
    }

    private fun fling(vx: Float, vy: Float) {
        if (kotlin.math.abs(vx) < 50f && kotlin.math.abs(vy) < 50f) return
        scroller.fling(0, 0, vx.toInt(), vy.toInt(), Int.MIN_VALUE, Int.MAX_VALUE, Int.MIN_VALUE, Int.MAX_VALUE)
        flinging = true
        var px = 0
        var py = 0
        fun frame() {
            if (!flinging || !isAttachedToWindow) return
            if (!scroller.computeScrollOffset()) { flinging = false; return }
            panBy((scroller.currX - px).toFloat(), (scroller.currY - py).toFloat())
            px = scroller.currX; py = scroller.currY
            postOnAnimation { frame() }
        }
        postOnAnimation { frame() }
    }

    private fun span(e: MotionEvent): Float =
        kotlin.math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            // A new touch always starts fresh (an earlier gesture whose end never arrived, e.g. while
            // the page reloaded, kept its old start distance: the next pinch then shrank the page).
            MotionEvent.ACTION_DOWN -> {
                pinching = false; ended = false; twoFingers = false; scale = 1f
                flinging = false; scroller.forceFinished(true)
                panning = false
                tracker?.recycle(); tracker = null
                if (pans()) {
                    // The reader's column must not scroll by itself: the page moves as a whole.
                    parent?.requestDisallowInterceptTouchEvent(true)
                    tracker = android.view.VelocityTracker.obtain().also { track(it, e) }
                }
                downX = e.rawX; downY = e.rawY; lastX = e.rawX; lastY = e.rawY
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2 && !pinching) {
                panning = false
                twoFingers = true
                startSpan = span(e).coerceAtLeast(1f)
                fx = (e.getX(0) + e.getX(1)) / 2
                fy = (e.getY(0) + e.getY(1)) / 2
            }
            MotionEvent.ACTION_MOVE -> if (tracker != null && e.pointerCount == 1 && !pinching && !twoFingers) {
                tracker?.let { track(it, e) }
                if (!panning && kotlin.math.hypot(e.rawX - downX, e.rawY - downY) > slop) {
                    panning = true
                    val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                    super.onTouchEvent(cancel)
                    cancel.recycle()
                }
                if (panning) {
                    panBy(lastX - e.rawX, lastY - e.rawY)
                    lastX = e.rawX; lastY = e.rawY
                    return true
                }
                lastX = e.rawX; lastY = e.rawY
            } else if (twoFingers && e.pointerCount >= 2 && !ended) {
                val s = (span(e) / startSpan).coerceIn(0.3f, 5f)
                if (!pinching && kotlin.math.abs(s - 1f) > 0.04f) {
                    pinching = true
                    // The reader must not scroll, and WebView forgets the touch (no click, no drag).
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                    super.onTouchEvent(cancel)
                    cancel.recycle()
                    onPinch?.invoke(Phase.START, 1f, fx, fy)
                }
                if (pinching) {
                    scale = s
                    onPinch?.invoke(Phase.MOVE, s, fx, fy)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> if (pinching && !ended && e.pointerCount <= 2) {
                ended = true
                onPinch?.invoke(Phase.END, scale, fx, fy)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val t = tracker
                tracker = null
                if (panning && !pinching) {
                    panning = false
                    if (e.actionMasked == MotionEvent.ACTION_UP && t != null) {
                        track(t, e)
                        t.computeCurrentVelocity(1000)
                        fling(-t.xVelocity, -t.yVelocity)
                    }
                    t?.recycle()
                    twoFingers = false
                    return true
                }
                t?.recycle()
                panning = false
                if (pinching && !ended) onPinch?.invoke(Phase.END, scale, fx, fy)
                val was = pinching
                pinching = false; ended = false; twoFingers = false; scale = 1f
                if (was) return true
            }
        }
        return if (pinching) true else super.onTouchEvent(e)
    }
}

/**
 * Keeps WebView warm while Tern is open: an off-screen, empty WebView made when the main
 * thread first goes idle. Creating the first WebView of a process loads Chromium (~0.5 s), and
 * the renderer process is stopped whenever the last WebView goes away, so every opened
 * message paid for a fresh renderer (another ~0.5–1 s) before its body could show.
 */
object WebViewWarm {
    private var keeper: WebView? = null

    fun start(context: Context) {
        if (keeper != null) return
        android.os.Looper.myQueue().addIdleHandler {
            if (keeper == null) keeper = runCatching {
                WebView(context.applicationContext).apply {
                    settings.javaScriptEnabled = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.blockNetworkLoads = true
                    loadDataWithBaseURL(null, "<!DOCTYPE html><html></html>", "text/html", "utf-8", null)
                }
            }.getOrNull()
            false
        }
    }

    fun stop() {
        keeper?.destroy()
        keeper = null
    }
}
