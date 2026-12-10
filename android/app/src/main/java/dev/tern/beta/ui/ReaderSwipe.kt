package dev.tern.beta.ui

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import androidx.compose.runtime.withFrameNanos
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sign

/**
 * The open reader's sideways drag to the older (finger to the left) / newer (to the right)
 * conversation. MainActivity.dispatchTouchEvent sees the touches before the mail's WebView,
 * decides when a move is a sideways drag and reports it here live.
 */
object ReaderSwipe {
    interface Listener {
        fun start(rawY: Float)
        fun move(dx: Float, rawY: Float)
        /** [dx] = the whole drag (0 = cancelled), [vx] = the finger's speed in px/s. */
        fun end(dx: Float, vx: Float)
    }
    @Volatile var listener: Listener? = null
    /** Set by a finished swipe: the next reader slides in from this side (1 = right, -1 = left). */
    var enterFrom = 0
}

/**
 * The reader's message area that follows a sideways drag: the message moves with the finger,
 * the gap behind it shows who's next, and a blob grows out of the screen edge at the finger's
 * height. Past a third of the width (or a flick) the blob fills in with a tick of the phone and
 * letting go moves on; otherwise everything springs back. At the end of the list the message
 * only stretches a little.
 */
@Composable
fun SwipeStage(
    modifier: Modifier,
    neighbour: (older: Boolean) -> Row?,
    onSwipe: (Row) -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    val tk = LocalTokens.current
    val view = LocalView.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val reduced = remember { reducedMotion(view.context) }
    val screenW = with(density) { androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp.toPx() }
    var width by remember { mutableFloatStateOf(screenW) }
    var height by remember { mutableFloatStateOf(0f) }
    var windowY by remember { mutableFloatStateOf(0f) }
    // Coming from a swipe: slide in from that side.
    val enterFrom = remember { ReaderSwipe.enterFrom.also { ReaderSwipe.enterFrom = 0 } }
    val offset = remember { Animatable(if (enterFrom != 0 && !reduced) enterFrom * screenW * 0.3f else 0f) }
    val fade = remember { Animatable(if (enterFrom != 0) 0f else 1f) }
    LaunchedEffect(Unit) {
        if (enterFrom != 0) {
            launch { fade.animateTo(1f, tween(200)) }
            offset.animateTo(0f, spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow))
        }
    }
    var dragging by remember { mutableStateOf(false) }
    var drag by remember { mutableFloatStateOf(0f) }
    var fingerY by remember { mutableFloatStateOf(0f) }
    var next by remember { mutableStateOf<Row?>(null) }
    var side by remember { mutableIntStateOf(0) }
    var past by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    /** 0 → 1 as the blob fills in (springs a little past 1: the "pop"). */
    val fill = remember { Animatable(0f) }
    /** The blob as a little liquid simulation (wobble, a lagging tip, drops), stepped every frame. */
    val liquid = remember { Liquid() }
    var frame by remember { mutableLongStateOf(0L) }
    var simulating by remember { mutableStateOf(false) }

    fun threshold() = width / 3f
    fun shown(dx: Float, n: Row?): Float = if (n != null) dx
        // Nothing that way: a short stretch that gets harder.
        else sign(dx) * min(abs(dx) * 0.25f, 48 * density.density)

    val neighbourNow by rememberUpdatedState(neighbour)
    val swipeNow by rememberUpdatedState(onSwipe)
    DisposableEffect(Unit) {
        val l = object : ReaderSwipe.Listener {
            override fun start(rawY: Float) {
                if (leaving) return
                scope.launch { offset.stop() }
                dragging = true
                drag = 0f; side = 0; past = false
                fingerY = rawY - windowY
                liquid.reset(fingerY)
                simulating = true
            }
            override fun move(dx: Float, rawY: Float) {
                if (!dragging) return
                val s = if (dx < 0) -1 else 1
                if (s != side) { side = s; next = neighbourNow(s < 0) }
                drag = dx
                fingerY = rawY - windowY
                val nowPast = next != null && abs(dx) > threshold()
                if (nowPast != past) {
                    past = nowPast
                    if (nowPast) { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); if (!reduced) liquid.burst(10, density.density) }
                    scope.launch { fill.animateTo(if (nowPast) 1f else 0f, spring(dampingRatio = 0.45f, stiffness = Spring.StiffnessMedium)) }
                }
            }
            override fun end(dx: Float, vx: Float) {
                if (!dragging) return
                val n = next
                val from = shown(drag, n)
                val flick = abs(vx) > 900 * density.density && sign(vx) == sign(dx) && abs(dx) > width * 0.08f
                val go = n != null && dx != 0f && (abs(dx) > threshold() || flick)
                scope.launch {
                    offset.snapTo(from)
                    dragging = false
                    if (go && n != null) {
                        leaving = true
                        if (!past) { past = true; launch { fill.animateTo(1f, tween(120)) } }
                        if (!reduced) liquid.burst(7, density.density)
                        ReaderSwipe.enterFrom = if (dx < 0) 1 else -1
                        launch { fade.animateTo(0.6f, tween(170)) }
                        offset.animateTo(sign(dx) * width, tween(170, easing = FastOutLinearInEasing))
                        swipeNow(n)
                    } else {
                        past = false
                        launch { fill.animateTo(0f, tween(150)) }
                        offset.animateTo(0f, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMedium))
                        side = 0
                    }
                }
            }
        }
        ReaderSwipe.listener = l
        onDispose { if (ReaderSwipe.listener === l) ReaderSwipe.listener = null }
    }

    LaunchedEffect(simulating) {
        if (!simulating) return@LaunchedEffect
        var last = 0L
        while (true) {
            val now = withFrameNanos { it }
            val dt = if (last == 0L) 1f / 60f else ((now - last) / 1e9f).coerceIn(0.001f, 0.05f)
            last = now
            val gapNow = abs(if (dragging) shown(drag, next) else offset.value)
            val progress = if (next != null) (gapNow / threshold()).coerceIn(0f, 1f) else 0.35f
            val target = if (side == 0 || gapNow < 1f) 0f
                else 30 * density.density * (0.25f + 0.75f * progress) + 8 * density.density * fill.value
            liquid.step(dt, fingerY, target, progress, if (side < 0) width else 0f, if (side < 0) -1f else 1f, density.density, !reduced)
            frame++
            if (side == 0 && liquid.settled()) break
        }
        simulating = false
    }

    val x = if (dragging) shown(drag, next) else offset.value
    val water = remember { if (android.os.Build.VERSION.SDK_INT >= 33) WaterShader() else null }
    Box(modifier.clipToBounds()) {
    Box(Modifier.fillMaxSize().onGloballyPositioned {
        width = it.size.width.toFloat(); height = it.size.height.toFloat(); windowY = it.positionInWindow().y
    }.graphicsLayer {
        frame // a new effect every simulated frame
        renderEffect = if (simulating && water != null && android.os.Build.VERSION.SDK_INT >= 33)
            water.effect(liquid, size.height, density.density, fill.value.coerceIn(0f, 1f), if (next != null) tk.accent else tk.muted)
        else null
    }) {
        val gap = abs(x)
        // Behind the message: who's next, in the gap the drag opens.
        val n = next
        if (side != 0 && gap > 1f) {
            val gapDp = with(density) { gap.toDp() }
            if (n != null && gapDp > 64.dp) {
                val a = ((gapDp.value - 64f) / 60f).coerceIn(0f, 1f)
                Column(
                    Modifier.align(if (x < 0) Alignment.TopEnd else Alignment.TopStart)
                        .width(gapDp - 12.dp).padding(horizontal = 0.8.rem, vertical = 1.rem)
                        .graphicsLayer { alpha = a },
                    horizontalAlignment = if (x < 0) Alignment.End else Alignment.Start,
                    verticalArrangement = Arrangement.spacedBy(0.3.rem),
                ) {
                    val from = n.summary.from.firstOrNull()
                    Text(if (x < 0) tr("Older") else tr("Newer"), color = tk.muted, fontSize = 0.72.remSp, fontWeight = FontWeight.SemiBold)
                    Avatar(from?.name, from?.email ?: "", size = 30)
                    Text(from?.display ?: "", color = tk.fg, fontSize = 0.9.remSp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(n.summary.subject.ifBlank { tr("(no subject)") }, color = tk.muted, fontSize = 0.82.remSp,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        content(Modifier.fillMaxSize().graphicsLayer {
            translationX = x
            alpha = fade.value
            // A shadow only under solid panes (through a see-through one it shows as a dark box).
            if (gap > 0.5f && tk.paneBg.alpha >= 0.99f) shadowElevation = 10 * density.density
        })
        // The blob, from the edge the finger came from, at the finger's height (Liquid moves it).
        // Android 13+: drawn as water by this layer's shader (WaterShader). Older phones: a flat
        // blob and drops.
        if (simulating && water == null) Canvas(Modifier.fillMaxSize()) {
            frame // redraw every simulated frame
            val l = liquid
            val f = fill.value.coerceIn(0f, 1f)
            val base = if (n != null) tk.accent else tk.muted
            val colour = lerp(base.copy(alpha = 0.16f + 0.2f * l.progress), base, f)
            val g = l.geometry(size.height, density.density)
            if (l.depth > 0.5f) {
                val tip = l.edge + l.out * g.d
                drawPath(Path().apply {
                    moveTo(l.edge, g.y - g.hT)
                    cubicTo(l.edge, g.y - g.hT * 0.45f, tip, g.ty - g.hT * 0.4f, tip, g.ty)
                    cubicTo(tip, g.ty + g.hB * 0.4f, l.edge, g.y + g.hB * 0.45f, l.edge, g.y + g.hB)
                    close()
                }, colour)
            }
            for (s in l.sats) if (s.r > 0.3f) drawCircle(colour, s.r, Offset(s.x, s.y))
            for (p in l.drops) drawCircle(colour, l.radius(p), Offset(p.x, p.y))
        }
    }
    // The arrow, on top of the water: it points where the finger goes; at the end of the list a
    // bar ("no more").
    if (simulating) Canvas(Modifier.fillMaxSize()) {
        frame
        val l = liquid
        if (l.depth <= 0.5f) return@Canvas
        val n = next
        val f = fill.value.coerceIn(0f, 1f)
        val base = if (n != null) tk.accent else tk.muted
        val g = l.geometry(size.height, density.density)
        val out = l.out
        val cx = l.edge + out * g.d * 0.45f
        val ty = g.ty
        val inkBase = if (water != null) Color.White else lerp(base, Color.White, f)
        val ink = inkBase.copy(alpha = (0.4f + 0.6f * l.progress) * (g.d / (30 * density.density)).coerceIn(0f, 1f))
        val sz = 6.dp.toPx() * (0.8f + 0.2f * l.progress + 0.15f * f)
        val stroke = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        if (n != null) {
            // Finger to the left: the arrow points left (the message goes that way).
            drawPath(Path().apply {
                moveTo(cx - out * sz * 0.5f, ty - sz)
                lineTo(cx + out * sz * 0.5f, ty)
                lineTo(cx - out * sz * 0.5f, ty + sz)
            }, ink, style = stroke)
        } else drawLine(ink, Offset(cx, ty - sz), Offset(cx, ty + sz), strokeWidth = stroke.width, cap = StrokeCap.Round)
    }
    }
}

/**
 * The swipe blob as a small liquid: the base follows the finger, the tip follows the base on an
 * underdamped spring (it trails and sloshes), the bulge overshoots its depth, moving the finger
 * makes the surface ripple, a few drops hang around the tip on slower springs (they lag like
 * water), and passing the point of no return splashes drops off the tip.
 */
private class Liquid {
    class Drop(var x: Float, var y: Float, var vx: Float, var vy: Float, var r: Float, var life: Float, val span: Float)
    class Sat(var x: Float = 0f, var y: Float = 0f, var vx: Float = 0f, var vy: Float = 0f, var r: Float = 0f)

    var baseY = 0f
    var tipY = 0f
    var tipVy = 0f
    var depth = 0f
    var depthV = 0f
    var amp = 0f
    var phase = 0f
    var time = 0f
    var progress = 0f
    var edge = 0f
    var out = 1f
    private var lastFinger = 0f
    private var fresh = true
    val sats = List(3) { Sat() }
    val drops = ArrayList<Drop>()

    fun reset(y: Float) {
        baseY = y; tipY = y; tipVy = 0f; lastFinger = y; amp = 0f; fresh = true
        if (drops.isEmpty()) { depth = 0f; depthV = 0f }
    }

    fun step(dt: Float, finger: Float, target: Float, progress: Float, edge: Float, out: Float, dp: Float, alive: Boolean) {
        this.progress = progress
        time += dt
        if (target > 0f) { this.edge = edge; this.out = out }
        baseY += (finger - baseY) * min(1f, dt * 30f)
        // Underdamped: the tip trails the finger and sloshes back.
        tipVy += ((baseY - tipY) * 160f - tipVy * 9f) * dt
        tipY += tipVy * dt
        depthV += ((target - depth) * 240f - depthV * (if (target == 0f) 22f else 11f)) * dt
        depth = (depth + depthV * dt).coerceAtLeast(0f)
        if (alive) {
            val speed = abs(finger - lastFinger) / dt / dp
            amp = min(0.32f, amp + speed * 0.00006f + abs(depthV) / dp * 0.00008f) * kotlin.math.exp(-dt * 3.2f)
            phase += dt * 13f
        } else amp = 0f
        lastFinger = finger
        // Drops around the tip: each on its own, slower spring.
        val tipX = this.edge + this.out * depth
        val show = if (alive) ((progress - 0.25f) / 0.45f).coerceIn(0f, 1f) * (depth / (12 * dp)).coerceIn(0f, 1f) else 0f
        for ((i, s) in sats.withIndex()) {
            val rx = tipX + this.out * dp * floatArrayOf(14f, 24f, 12f)[i]
            val ry = tipY + dp * floatArrayOf(-22f, 5f, 28f)[i] + dp * 3f * kotlin.math.sin(phase * 0.45f + i * 2.1f)
            if (fresh || s.r < 0.3f) { s.x = tipX; s.y = tipY; s.vx = 0f; s.vy = 0f }
            val k = floatArrayOf(95f, 60f, 40f)[i]
            s.vx += ((rx - s.x) * k - s.vx * 8f) * dt
            s.vy += ((ry - s.y) * k - s.vy * 8f) * dt
            s.x += s.vx * dt; s.y += s.vy * dt
            s.r = dp * floatArrayOf(4.2f, 3.2f, 2.6f)[i] * show
        }
        fresh = false
        val it = drops.iterator()
        while (it.hasNext()) {
            val p = it.next()
            p.life -= dt
            if (p.life <= 0f) { it.remove(); continue }
            // Air drag and gravity: drops fly out in an arc and fall.
            val drag = kotlin.math.exp(-dt * 2.2f)
            p.vx *= drag; p.vy = p.vy * drag + 1100f * dp * dt
            p.x += p.vx * dt; p.y += p.vy * dt
        }
    }

    /**
     * A splash off the tip, into the screen: drops leave over the bulge's front, mostly outward
     * and a little upward (they fall back in an arc), many small and a few bigger ones.
     */
    fun burst(n: Int, dp: Float) {
        val tipX = edge + out * depth
        repeat(n) {
            val rnd = { Math.random().toFloat() }
            val a = (rnd() - 0.5f) * 2.4f - 0.35f
            val v = dp * (140f + rnd().let { it * it } * 360f)
            val span = 0.55f + rnd() * 0.4f
            val y = tipY + (rnd() - 0.5f) * 24f * dp
            val r = dp * (1.1f + rnd().let { it * it * it } * 3.6f)
            drops += Drop(tipX - out * 2f * dp, y, out * v * kotlin.math.cos(a), v * kotlin.math.sin(a), r, span, span)
        }
    }

    /** A drop's radius now: full while flying, shrinking away in the last third of its life. */
    fun radius(p: Drop) = p.r * (p.life / p.span / 0.33f).coerceIn(0f, 1f)

    class Geometry(val d: Float, val hT: Float, val hB: Float, val y: Float, val ty: Float)

    /** The blob's shape now: depth with its ripple, upper / lower half heights, base and tip centre. */
    fun geometry(height: Float, dp: Float): Geometry {
        val d = depth * (1f + amp * 0.35f * kotlin.math.sin(phase * 1.3f + 0.5f))
        val half = (70 + 20 * progress) * dp
        val hT = half * (1f + amp * 0.5f * kotlin.math.sin(phase))
        val hB = half * (1f + amp * 0.5f * kotlin.math.sin(phase + 1.7f))
        val lo = half * 0.55f
        val hi = (height - half * 0.55f).coerceAtLeast(lo)
        return Geometry(d, hT, hB, baseY.coerceIn(lo, hi), tipY.coerceIn(lo, hi))
    }

    fun settled() = depth < 0.5f && abs(depthV) < 1f && drops.isEmpty()
}

private fun lerp(a: Color, b: Color, t: Float) = androidx.compose.ui.graphics.lerp(a, b, t)

private fun reducedMotion(ctx: android.content.Context): Boolean =
    android.provider.Settings.Global.getFloat(ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

/**
 * The blob as water (Android 13+, an AGSL RuntimeShader applied to the whole stage as a
 * RenderEffect, so it can bend what lies under it). One field for the blob and its drops (smooth
 * minimum: drops near each other or the blob join with a neck), a rounded surface from the field
 * (flat top, curved rim), refraction with a little colour split, a tint that deepens past the
 * threshold, a sharp highlight from the top left, a bright Fresnel rim, faint moving caustics and
 * a soft contact shadow. Pixels outside the blob's box are passed through untouched.
 */
@androidx.annotation.RequiresApi(33)
private class WaterShader {
    private val shader = android.graphics.RuntimeShader(SRC)
    private val drops = FloatArray(3 * MAX)
    private val tails = FloatArray(2 * MAX)

    fun effect(l: Liquid, height: Float, dp: Float, fill: Float, tint: Color): androidx.compose.ui.graphics.RenderEffect? {
        val g = l.geometry(height, dp)
        var n = 0
        // The blob's box always reaches the screen edge (else the water is cut off before it).
        var minX = minOf(l.edge, l.edge + l.out * g.d); var maxX = maxOf(l.edge, l.edge + l.out * g.d)
        var minY = minOf(g.y - g.hT, g.ty - g.hT); var maxY = maxOf(g.y + g.hB, g.ty + g.hB)
        // A moving drop stretches into a teardrop: its tail points back along its path.
        fun add(x: Float, y: Float, r: Float, vx: Float, vy: Float, k: Float) {
            if (n >= MAX || r < 0.3f) return
            var tx = -vx * k; var ty = -vy * k
            val len = kotlin.math.sqrt(tx * tx + ty * ty)
            if (len > 2.2f * r) { tx *= 2.2f * r / len; ty *= 2.2f * r / len }
            drops[3 * n] = x; drops[3 * n + 1] = y; drops[3 * n + 2] = r
            tails[2 * n] = tx; tails[2 * n + 1] = ty; n++
            minX = minOf(minX, x - r, x + tx - r); maxX = maxOf(maxX, x + r, x + tx + r)
            minY = minOf(minY, y - r, y + ty - r); maxY = maxOf(maxY, y + r, y + ty + r)
        }
        for (s in l.sats) add(s.x, s.y, s.r, s.vx, s.vy, 0.012f)
        for (p in l.drops) add(p.x, p.y, l.radius(p), p.vx, p.vy, 0.014f)
        if (n == 0 && g.d < 0.5f) return null
        for (i in n until MAX) { drops[3 * i] = -1e4f; drops[3 * i + 1] = -1e4f; drops[3 * i + 2] = 0f; tails[2 * i] = 0f; tails[2 * i + 1] = 0f }
        val m = 16 * dp
        val lo = minOf(minX, maxX) - m; val hi = maxOf(minX, maxX) + m
        shader.setFloatUniform("bounds", lo, minY - m, hi, maxY + m)
        shader.setFloatUniform("edge", l.edge)
        shader.setFloatUniform("outv", l.out)
        shader.setFloatUniform("baseY", g.y)
        shader.setFloatUniform("tipY", g.ty)
        shader.setFloatUniform("depth", g.d)
        shader.setFloatUniform("hT", g.hT)
        shader.setFloatUniform("hB", g.hB)
        shader.setFloatUniform("dp", dp)
        shader.setFloatUniform("time", l.time)
        shader.setFloatUniform("fill", fill)
        shader.setFloatUniform("tint", tint.red, tint.green, tint.blue)
        shader.setFloatUniform("drops", drops)
        shader.setFloatUniform("tails", tails)
        return android.graphics.RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
    }

    companion object {
        const val MAX = 24
        val SRC = """
            uniform shader content;
            uniform float4 bounds;
            uniform float edge;
            uniform float outv;
            uniform float baseY;
            uniform float tipY;
            uniform float depth;
            uniform float hT;
            uniform float hB;
            uniform float dp;
            uniform float time;
            uniform float fill;
            uniform float3 tint;
            uniform float3 drops[24];
            uniform float2 tails[24];

            float smin(float a, float b, float k) {
                float h = max(k - abs(a - b), 0.0) / k;
                return min(a, b) - h * h * k * 0.25;
            }

            float field(float2 p) {
                float u = (p.x - edge) * outv;
                float f = 1e4;
                if (depth > 0.5) {
                    float c = mix(baseY, tipY, clamp(u / depth, 0.0, 1.0));
                    float dy = p.y - c;
                    float t = dy / (dy < 0.0 ? hT : hB);
                    float b = abs(t) < 1.0 ? (1.0 - t * t) * (1.0 - t * t) : 0.0;
                    f = u - depth * b + (1.0 - b) * 3.0;
                }
                // Drops join each other only when they touch, but the blob from a little further.
                float fd = 1e4;
                for (int i = 0; i < 24; i++) {
                    float3 d = drops[i];
                    if (d.z > 0.0) {
                        // A teardrop: round at the front, tapering along its tail.
                        float2 ba = tails[i];
                        float2 pa = p - d.xy;
                        float h = clamp(dot(pa, ba) / max(dot(ba, ba), 0.001), 0.0, 1.0);
                        fd = smin(fd, length(pa - ba * h) - d.z * (1.0 - 0.6 * h), 2.5 * dp);
                    }
                }
                return smin(f, fd, 9.0 * dp);
            }

            half4 main(float2 p) {
                if (p.x < bounds.x || p.x > bounds.z || p.y < bounds.y || p.y > bounds.w) return content.eval(p);
                float f = field(p);
                float2 grad = float2(field(p + float2(1.0, 0.0)) - f, field(p + float2(0.0, 1.0)) - f);
                float gl = max(length(grad), 0.001);
                float sd = f / gl;
                half4 under = content.eval(p);
                // Soft contact shadow just outside.
                float sh = sd > 0.0 ? (1.0 - smoothstep(0.0, 7.0 * dp, sd)) * 0.16 : 0.0;
                half4 outside = half4(under.rgb * (1.0 - sh), under.a + sh * (1.0 - under.a));
                float mask = clamp(0.5 - sd, 0.0, 1.0);
                if (mask <= 0.0) return outside;
                // A rounded surface: flat on top, curving down at the rim.
                float R = 11.0 * dp;
                float s = clamp(-sd / R, 0.0, 1.0);
                float h = sqrt(max(1.0 - (1.0 - s) * (1.0 - s), 0.0));
                float slope = (1.0 - s) / max(h, 0.06);
                float2 dir = grad / gl;
                float3 n = normalize(float3(dir * slope * 0.9, 1.0));
                // Refraction (red, green and blue bent a little differently).
                float2 off = -n.xy * 16.0 * dp;
                half4 bg = content.eval(p + off);
                bg.r = content.eval(p + off * 1.08).r;
                bg.b = content.eval(p + off * 0.92).b;
                float fres = pow(1.0 - n.z, 2.5);
                float a = 0.08 + 0.12 * fill + 0.2 * fres;
                half3 col = bg.rgb * (1.0 - a) + half3(tint) * a;
                float alpha = bg.a * (1.0 - a) + a;
                // Light from the top left: a sharp highlight and a soft sheen, a bright rim.
                float3 L = normalize(float3(-0.45, -0.7, 0.85));
                float3 H = normalize(L + float3(0.0, 0.0, 1.0));
                float nh = max(dot(n, H), 0.0);
                float spec = pow(nh, 90.0) * 1.3 + pow(nh, 10.0) * 0.12;
                // Faint caustics moving inside.
                float c1 = sin(p.x / dp * 0.21 + time * 2.0 + sin(p.y / dp * 0.13 + time * 1.3) * 2.0);
                float c2 = sin(p.y / dp * 0.17 - time * 1.6 + sin(p.x / dp * 0.09 - time) * 2.0);
                float caustic = pow(max(c1 * c2, 0.0), 3.0) * 0.22 * s;
                float light = spec + caustic + fres * 0.35 * (0.5 + 0.5 * dot(dir, normalize(L.xy)));
                col += half3(light);
                alpha = clamp(alpha + light * 0.8, 0.0, 1.0);
                col = min(col, half3(alpha));
                return mix(outside, half4(col, alpha), mask);
            }
        """.trimIndent()
    }
}
