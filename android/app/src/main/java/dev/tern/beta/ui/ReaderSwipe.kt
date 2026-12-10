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
                    if (nowPast) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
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
        // The blob, from the edge the finger came from, at the finger's height.
        if (side != 0 && gap > 1f) Canvas(Modifier.fillMaxSize()) {
            val right = x < 0
            val edge = if (right) size.width else 0f
            val out = if (right) -1f else 1f
            val f = fill.value
            val progress = if (n != null) (gap / threshold()).coerceIn(0f, 1f) else 0.35f
            val full = 30.dp.toPx()
            val depth = full * (0.25f + 0.75f * progress) + 8.dp.toPx() * f
            val half = 70.dp.toPx() + 20.dp.toPx() * progress
            val y = fingerY.coerceIn(half * 0.55f, (size.height - half * 0.55f).coerceAtLeast(half * 0.55f))
            val tip = edge + out * depth
            val path = Path().apply {
                moveTo(edge, y - half)
                cubicTo(edge, y - half * 0.45f, tip, y - half * 0.4f, tip, y)
                cubicTo(tip, y + half * 0.4f, edge, y + half * 0.45f, edge, y + half)
                close()
            }
            val base = if (n != null) tk.accent else tk.muted
            drawPath(path, lerp(base.copy(alpha = 0.16f + 0.2f * progress), base, f.coerceIn(0f, 1f)))
            // The arrow points where the finger goes; at the end of the list a bar ("no more").
            val cx = edge + out * depth * 0.45f
            val ink = lerp(base, Color.White, f.coerceIn(0f, 1f)).copy(alpha = 0.4f + 0.6f * progress)
            val s = 6.dp.toPx() * (0.8f + 0.2f * progress + 0.15f * f)
            val stroke = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            if (n != null) {
                val p = Path().apply {
                    moveTo(cx - out * s * 0.5f, y - s)
                    lineTo(cx + out * s * 0.5f, y)
                    lineTo(cx - out * s * 0.5f, y + s)
                }
                // Finger to the left: the arrow points left (the message goes that way).
                drawPath(p, ink, style = stroke)
            } else drawLine(ink, Offset(cx, y - s), Offset(cx, y + s), strokeWidth = stroke.width, cap = StrokeCap.Round)
        }
    }
}

private fun lerp(a: Color, b: Color, t: Float) = androidx.compose.ui.graphics.lerp(a, b, t)

private fun reducedMotion(ctx: android.content.Context): Boolean =
    android.provider.Settings.Global.getFloat(ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
