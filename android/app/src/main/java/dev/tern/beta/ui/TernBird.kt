package dev.tern.beta.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Tern's bird (the mark, `BIRD` in TernIcons.kt) with moving wings: every point of the outline
 * further than the body from the middle (x = 12) is a wing point. A wing beat (seen from above)
 * narrows the span and lifts the wing a little; folding (diving) pulls the wings in along the body.
 */
object TernBird {
    private val commands: List<Pair<Char, FloatArray>> by lazy {
        val out = ArrayList<Pair<Char, FloatArray>>()
        val tokens = Regex("[MCLZ]|-?[0-9.]+").findAll(BIRD).map { it.value }.toList()
        var i = 0
        while (i < tokens.size) {
            val c = tokens[i++][0]
            val n = when (c) { 'M', 'L' -> 2; 'C' -> 6; else -> 0 }
            out += c to FloatArray(n) { tokens[i + it].toFloat() }
            i += n
        }
        out
    }

    /** The outline on the 24-unit grid; [beat] = wing angle in radians, [fold] 0 (spread) … 1 (folded). */
    fun path(beat: Float, fold: Float): Path {
        val spread = (1f - fold) * (0.76f + 0.24f * cos(beat)) + fold * 0.22f
        val lift = sin(beat) * 0.22f * (1f - fold)
        fun x(px: Float, py: Float): Float {
            val dx = px - 12f
            val w = max(abs(dx) - 1.3f, 0f)
            return 12f + kotlin.math.sign(dx) * (min(abs(dx), 1.3f) + w * spread)
        }
        fun y(px: Float, py: Float): Float {
            val w = max(abs(px - 12f) - 1.3f, 0f)
            // Folded wings sweep back along the body (towards the tail).
            return py - w * lift + w * fold * 0.55f
        }
        val p = Path()
        for ((c, a) in commands) when (c) {
            'M' -> p.moveTo(x(a[0], a[1]), y(a[0], a[1]))
            'L' -> p.lineTo(x(a[0], a[1]), y(a[0], a[1]))
            'C' -> p.cubicTo(x(a[0], a[1]), y(a[0], a[1]), x(a[2], a[3]), y(a[2], a[3]), x(a[4], a[5]), y(a[4], a[5]))
            'Z' -> p.close()
        }
        return p
    }

    /** The bird centred on [at], [size] px wide, turned [degrees] (0 = head up). */
    fun DrawScope.drawBird(at: Offset, size: Float, degrees: Float, beat: Float, fold: Float, color: Color, fish: Boolean = false, shadow: Float = 0f) {
        val s = size / 24f
        // A soft shadow under it (the bird flies above the page).
        if (shadow > 0f) translate(at.x + size * 0.06f, at.y + size * 0.16f) {
            rotate(degrees, pivot = Offset.Zero) {
                scale(s * 1.04f, s * 1.04f, pivot = Offset.Zero) {
                    translate(-12f, -12f) { drawPath(path(beat, fold), Color.Black.copy(alpha = 0.28f * shadow * color.alpha)) }
                }
            }
        }
        translate(at.x, at.y) {
            rotate(degrees, pivot = Offset.Zero) {
                scale(s, s, pivot = Offset.Zero) {
                    translate(-12f, -12f) {
                        drawPath(path(beat, fold), color)
                        // The catch: a small silver fish held crosswise in the beak.
                        if (fish) {
                            val body = Path().apply {
                                moveTo(9.6f, 3.6f)
                                cubicTo(10.6f, 2.7f, 13.2f, 2.7f, 14.2f, 3.6f)
                                cubicTo(13.2f, 4.5f, 10.6f, 4.5f, 9.6f, 3.6f)
                                close()
                                moveTo(14.0f, 3.6f); lineTo(15.3f, 2.7f); lineTo(15.1f, 4.5f); close()
                            }
                            drawPath(body, Brush.verticalGradient(listOf(Color(0xFFF2F6FA), Color(0xFF9FB3C8)), startY = 2.8f, endY = 4.4f))
                        }
                    }
                }
            }
        }
    }
}

/** A splash drop or a ripple ring of the dive. */
private class Splash(var x: Float, var y: Float, var vx: Float, var vy: Float, val r: Float, var life: Float, val span: Float, val ring: Boolean)

/**
 * Pull to refresh with the tern (replaces Material's spinner in MailScreen): pulling, a tern
 * hovers over the list looking down, beating its wings faster the further you pull (a tick
 * when far enough); refreshing, it folds its wings and dives into the list with a splash and
 * rings; when the refresh ends it comes back up and flies off the top, with a fish when new
 * mail came in ([caught]). Runs only around a pull; with animations off: Material's indicator.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TernPullIndicator(state: PullToRefreshState, refreshing: Boolean, caught: Boolean, modifier: Modifier = Modifier) {
    val tk = LocalTokens.current
    val view = LocalView.current
    val bird = if (tk.dark) Color(0xFFF1F4F8) else Color(0xFF26304A)
    val water = tk.accent
    // Animation clock and the dive's phases, stepped per frame while anything shows.
    var frame by remember { mutableLongStateOf(0L) }
    val sim = remember { DiveSim() }
    val pull = state.distanceFraction
    var ready by remember { mutableStateOf(false) }
    LaunchedEffect(pull >= 1f) {
        val now = pull >= 1f
        if (now && !ready && !refreshing) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        ready = now
    }
    LaunchedEffect(refreshing) {
        if (refreshing) sim.dive() else sim.rise(caught)
    }
    val active = pull > 0.01f || refreshing || sim.busy()
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        var last = 0L
        while (true) {
            val now = withFrameNanos { it }
            val dt = if (last == 0L) 1f / 60f else ((now - last) / 1e9f).coerceIn(0.001f, 0.05f)
            last = now
            sim.step(dt, state.distanceFraction, view.resources.displayMetrics.density)
            frame++
            if (state.distanceFraction <= 0.01f && !sim.refreshing && !sim.busy()) break
        }
    }
    sim.refreshing = refreshing
    Canvas(modifier.fillMaxWidth().height(220.dp)) {
        frame
        sim.draw(this, bird, water)
    }
}

private class DiveSim {
    var refreshing = false
    private var t = 0f
    private var beat = 0f
    private var pull = 0f
    /** Seconds since the dive started (-1 = no dive), since the rise started (-1 = none). */
    private var diveT = -1f
    private var riseT = -1f
    private var fish = false
    private var hoverY = 0f
    private var impactY = 0f
    private var dp = 1f
    private var width = 0f
    private val splash = ArrayList<Splash>()

    fun dive() { if (diveT < 0f) { diveT = 0f; riseT = -1f } }
    fun rise(caught: Boolean) {
        if (diveT < 0f) return
        // A refresh shorter than the dive: it still lands first.
        if (diveT < DIVE) { diveT = DIVE + 0.001f; impactY = hoverY + 104f * dp; splashAt(width / 2f, impactY) }
        riseT = 0f; fish = caught
    }
    fun busy() = diveT >= 0f || splash.isNotEmpty()

    fun step(dt: Float, pullNow: Float, density: Float) {
        dp = density
        t += dt
        pull = pullNow
        // Hovering: faster beats the further you pull; diving: none; rising: strong beats.
        val rate = when {
            riseT >= 0f -> 7f
            diveT >= 0f -> 0f
            else -> 2.6f + 4.5f * pull.coerceIn(0f, 1.2f)
        }
        beat += dt * rate * 2f * PI.toFloat()
        if (diveT < 0f) hoverY = (16f + 58f * pull.coerceIn(0f, 1.25f)) * dp
        if (diveT >= 0f) {
            val before = diveT
            diveT += dt
            if (before < DIVE && diveT >= DIVE) {
                impactY = hoverY + 104f * dp
                splashAt(width / 2f, impactY)
            }
        }
        if (riseT >= 0f) {
            val before = riseT
            riseT += dt
            if (before == 0f || (before < 0.08f && riseT >= 0.08f)) drip()
            if (riseT > RISE) { riseT = -1f; diveT = -1f; fish = false }
        }
        val it = splash.iterator()
        while (it.hasNext()) {
            val s = it.next()
            s.life -= dt
            if (s.life <= 0f) { it.remove(); continue }
            if (!s.ring) { s.vy += 1300f * dp * dt; s.x += s.vx * dt; s.y += s.vy * dt }
        }
    }

    private fun splashAt(x: Float, y: Float) {
        repeat(11) {
            val a = (-PI / 2).toFloat() + (Math.random().toFloat() - 0.5f) * 2.3f
            val v = dp * (150f + Math.random().toFloat().let { it * it } * 260f)
            val span = 0.5f + Math.random().toFloat() * 0.35f
            splash += Splash(x, y, v * cos(a), v * sin(a), dp * (1.2f + Math.random().toFloat().let { it * it * it } * 2.6f), span, span, false)
        }
        splash += Splash(x, y, 0f, 0f, 0f, 0.75f, 0.75f, true)
        splash += Splash(x, y, 0f, 0f, 0f, 0.5f, 0.5f, true)
    }

    /** A few drops falling off the bird as it leaves the water. */
    private fun drip() {
        repeat(3) {
            splash += Splash(width / 2f + (Math.random().toFloat() - 0.5f) * 14f * dp, impactY, (Math.random().toFloat() - 0.5f) * 60f * dp,
                -dp * (60f + Math.random().toFloat() * 80f), dp * (1.2f + Math.random().toFloat()), 0.45f, 0.45f, false)
        }
    }

    fun draw(d: DrawScope, bird: Color, water: Color) = with(d) {
        width = size.width
        val cx = size.width / 2f
        val birdSize = 46f * dp
        // Rings first (on the "water"), then the bird, then the drops over it.
        for (s in splash) if (s.ring) {
            val k = 1f - s.life / s.span
            val r = (8f + 44f * k) * dp
            drawOval(water.copy(alpha = 0.55f * (1f - k)), Offset(s.x - r, s.y - r * 0.32f), Size(2 * r, r * 0.64f), style = Stroke(1.6f * dp))
        }
        when {
            riseT >= 0f -> {
                val k = (riseT / RISE).coerceIn(0f, 1f)
                val e = k * k * (3f - 2f * k)
                val y = impactY - e * (impactY + 60f * dp)
                val x = cx + sin(k * PI.toFloat()) * 26f * dp
                val a = (riseT / 0.12f).coerceIn(0f, 1f)
                with(TernBird) { drawBird(Offset(x, y), birdSize, -8f + 12f * sin(k * 3f), beat, 0f, bird.copy(alpha = a), fish, shadow = 1f) }
            }
            diveT in 0f..DIVE -> {
                val k = diveT / DIVE
                val y = hoverY + k * k * 104f * dp
                with(TernBird) { drawBird(Offset(cx, y), birdSize * (1f - 0.2f * k), 180f, beat, min(1f, k * 2.2f), bird, shadow = 1f - k) }
            }
            diveT < 0f && pull > 0.01f -> {
                val a = (pull * 1.6f).coerceIn(0f, 1f)
                val sway = sin(t * 1.7f) * 5f
                with(TernBird) {
                    drawBird(Offset(cx + sin(t * 1.1f) * 3f * dp, hoverY), birdSize * (0.75f + 0.25f * pull.coerceIn(0f, 1f)), 180f + sway, beat, 0f, bird.copy(alpha = a), shadow = 1f)
                }
            }
        }
        for (s in splash) if (!s.ring) {
            val k = (s.life / s.span / 0.35f).coerceIn(0f, 1f)
            drawCircle(water.copy(alpha = 0.75f), s.r * k, Offset(s.x, s.y))
            drawCircle(Color.White.copy(alpha = 0.6f * k), s.r * 0.35f * k, Offset(s.x - s.r * 0.3f, s.y - s.r * 0.3f))
        }
    }

    companion object {
        const val DIVE = 0.3f
        const val RISE = 0.75f
    }
}

/** The phone's "remove animations" (animator duration scale 0): the playful effects stay off. */
@Composable
fun animationsOff(): Boolean {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    return remember { android.provider.Settings.Global.getFloat(ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
}

/**
 * The tern that carries a sent message away: `go()` when a send was handed over (it lifts off
 * the Send button, `origin`, beats its wings, then glides off the top right); `back()` when the
 * send was undone (it comes back in from the top and settles towards the undo bar).
 * `TernFlightOverlay` (MainActivity's root, above everything, never touchable) draws it.
 */
object TernFlight {
    /** The Send button's centre in the window, kept by the composer. */
    @Volatile var origin: Offset? = null
    internal val event = mutableStateOf<Pair<Boolean, Long>?>(null)
    fun go() { event.value = true to System.nanoTime() }
    fun back() { event.value = false to System.nanoTime() }
}

@Composable
fun TernFlightOverlay() {
    val e = TernFlight.event.value ?: return
    if (animationsOff()) return
    val tk = LocalTokens.current
    val bird = if (tk.dark) Color(0xFFF1F4F8) else Color(0xFF26304A)
    var t by remember(e) { mutableStateOf(0f) }
    var beat by remember(e) { mutableStateOf(0f) }
    val out = e.first
    val span = if (out) 1.1f else 0.95f
    LaunchedEffect(e) {
        // Real time (not clamped steps): the flight takes the same second on a slow phone.
        var last = 0L
        while (t < span) {
            val now = withFrameNanos { it }
            val dt = if (last == 0L) 1f / 60f else ((now - last) / 1e9f).coerceIn(0.001f, 0.2f)
            last = now
            t += dt
            // Strong beats to lift off, then a glide (wings held out, an odd beat).
            val k = t / span
            beat += dt * (if (k < 0.45f) 8f else 2.5f) * 2f * PI.toFloat()
        }
        if (TernFlight.event.value == e) TernFlight.event.value = null
    }
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width; val h = size.height
        val k = (t / span).coerceIn(0f, 1f)
        val dp = density
        if (out) {
            val o = TernFlight.origin ?: Offset(w * 0.8f, h * 0.12f)
            // A small dip as it takes off, then up and away to the top right.
            val e2 = k * k
            val x = o.x + (w * 0.55f) * e2 - 20f * dp * sin(k * PI.toFloat())
            val y = o.y + 14f * dp * sin(min(k * 2.5f, 1f) * PI.toFloat()) - (o.y + 120f * dp) * e2
            val size = (34f + 26f * k) * dp
            val a = (k / 0.08f).coerceIn(0f, 1f)
            with(TernBird) { drawBird(Offset(x, y), size, 20f + 30f * k, beat, 0f, bird.copy(alpha = a), shadow = 1f) }
        } else {
            // In from the top right, swooping down towards the undo bar, and gone.
            val s = 1f - (1f - k) * (1f - k)
            val x = w * 1.1f - w * 0.6f * s
            val y = -60f * dp + (h * 0.72f) * s
            val a = if (k > 0.75f) (1f - k) / 0.25f else 1f
            with(TernBird) { drawBird(Offset(x, y), (56f - 20f * k) * dp, 200f + 40f * k, beat, 0.15f * k, bird.copy(alpha = a), shadow = 1f) }
        }
    }
}

/**
 * Inbox zero's tern: glides in from the left beating its wings, flares them to brake over the
 * water, touches down with two ripple rings and rests there, wings folded. Plays once each time
 * the scene appears (about 1.8 s), then nothing moves; with animations off it is simply resting.
 */
@Composable
fun TernLanding(modifier: Modifier) {
    val off = animationsOff()
    var t by remember { mutableStateOf(if (off) 10f else 0f) }
    var beat by remember { mutableStateOf(0f) }
    LaunchedEffect(Unit) {
        if (off) return@LaunchedEffect
        var last = 0L
        while (t < LAND_END) {
            val now = withFrameNanos { it }
            val dt = if (last == 0L) 1f / 60f else ((now - last) / 1e9f).coerceIn(0.001f, 0.2f)
            last = now
            t += dt
            val k = t / LAND
            if (k < 0.72f) beat += dt * (if (k < 0.4f) 5f else 2f) * 2f * PI.toFloat()
        }
    }
    Canvas(modifier) {
        val w = size.width; val h = size.height
        val dp = density
        val bird = 60f * dp
        val water = h * 0.79f
        val restX = w * 0.5f
        val restY = water - bird * 0.1f
        val k = (t / LAND).coerceIn(0f, 1f)
        // Ripples from the touch-down.
        val touch = 0.8f * LAND
        if (t > touch) for (i in 0..1) {
            val r = ((t - touch - i * 0.18f) / 1.1f).coerceIn(0f, 1f)
            if (r > 0f && r < 1f) {
                val rx = (10f + 70f * r) * dp
                drawOval(Color.White.copy(alpha = 0.7f * (1f - r)), Offset(restX - rx, water - rx * 0.16f), Size(2 * rx, rx * 0.32f), style = Stroke(1.5f * dp))
            }
        }
        val x: Float; val y: Float; val deg: Float; val fold: Float; val b: Float
        if (k < 0.8f) {
            val q = k / 0.8f
            val e = 1f - (1f - q) * (1f - q)
            x = -bird + (restX + bird) * e
            y = h * 0.18f + (restY - h * 0.18f) * (q * q * (3f - 2f * q))
            // Head to the right, nose down while descending, up again as it flares.
            deg = 90f + 22f * sin(q * PI.toFloat()) - (if (q > 0.75f) (q - 0.75f) * 60f else 0f)
            fold = 0f
            b = if (q > 0.75f) 0f else beat
        } else {
            val q = ((k - 0.8f) / 0.2f).coerceIn(0f, 1f)
            x = restX; y = restY
            deg = 75f + 15f * q
            fold = 0.75f * q
            b = 0f
        }
        with(TernBird) { drawBird(Offset(x, y), bird, deg, b, fold, Color.White, shadow = 0.6f) }
    }
}

private const val LAND = 1.5f
private const val LAND_END = 2.9f
