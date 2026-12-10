package dev.tern.beta.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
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
