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
                    if (nowPast) { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); if (!reduced) liquid.burst(7, density.density) }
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
                        if (!reduced) liquid.burst(5, density.density)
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
    Box(modifier.clipToBounds().onGloballyPositioned {
        width = it.size.width.toFloat(); height = it.size.height.toFloat(); windowY = it.positionInWindow().y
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
        if (simulating) Canvas(Modifier.fillMaxSize()) {
            frame // redraw every simulated frame
            val l = liquid
            val f = fill.value.coerceIn(0f, 1.3f)
            val base = if (n != null) tk.accent else tk.muted
            val colour = lerp(base.copy(alpha = 0.16f + 0.2f * l.progress), base, f.coerceIn(0f, 1f))
            if (l.depth > 0.5f) {
                val edge = l.edge
                val out = l.out
                val d = l.depth * (1f + l.amp * 0.35f * kotlin.math.sin(l.phase * 1.3f + 0.5f))
                val half = (70 + 20 * l.progress) * density.density
                val hT = half * (1f + l.amp * 0.5f * kotlin.math.sin(l.phase))
                val hB = half * (1f + l.amp * 0.5f * kotlin.math.sin(l.phase + 1.7f))
                val lo = half * 0.55f
                val hi = (size.height - half * 0.55f).coerceAtLeast(lo)
                val y = l.baseY.coerceIn(lo, hi)
                val ty = l.tipY.coerceIn(lo, hi)
                val tip = edge + out * d
                val path = Path().apply {
                    moveTo(edge, y - hT)
                    cubicTo(edge, y - hT * 0.45f, tip, ty - hT * 0.4f, tip, ty)
                    cubicTo(tip, ty + hB * 0.4f, edge, y + hB * 0.45f, edge, y + hB)
                    close()
                }
                drawPath(path, colour)
                // The arrow points where the finger goes; at the end of the list a bar ("no more").
                val cx = edge + out * d * 0.45f
                val ink = lerp(base, Color.White, f.coerceIn(0f, 1f)).copy(alpha = (0.4f + 0.6f * l.progress) * (d / (30 * density.density)).coerceIn(0f, 1f))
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
            // Drops: the ones hanging around the tip, and the splash.
            for (s in l.sats) if (s.r > 0.3f) drawCircle(colour, s.r, Offset(s.x, s.y))
            for (p in l.drops) drawCircle(colour.copy(alpha = colour.alpha * (p.life / p.span).coerceIn(0f, 1f)), p.r * (0.4f + 0.6f * p.life / p.span), Offset(p.x, p.y))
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
            val drag = kotlin.math.exp(-dt * 3.5f)
            p.vx *= drag; p.vy *= drag
            p.x += p.vx * dt; p.y += p.vy * dt
        }
    }

    /** A splash off the tip, into the screen. */
    fun burst(n: Int, dp: Float) {
        val tipX = edge + out * depth
        repeat(n) { i ->
            val a = (i - (n - 1) / 2f) / n * 2.2f + (Math.random().toFloat() - 0.5f) * 0.4f
            val v = dp * (160f + Math.random().toFloat() * 220f)
            val span = 0.45f + Math.random().toFloat() * 0.3f
            drops += Drop(tipX, tipY, out * v * kotlin.math.cos(a), v * kotlin.math.sin(a), dp * (1.6f + Math.random().toFloat() * 2.2f), span, span)
        }
    }

    fun settled() = depth < 0.5f && abs(depthV) < 1f && drops.isEmpty()
}

private fun lerp(a: Color, b: Color, t: Float) = androidx.compose.ui.graphics.lerp(a, b, t)

private fun reducedMotion(ctx: android.content.Context): Boolean =
    android.provider.Settings.Global.getFloat(ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
