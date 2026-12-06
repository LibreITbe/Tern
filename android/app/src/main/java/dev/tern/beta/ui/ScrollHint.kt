package dev.tern.beta.ui

import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * A row that scrolls sideways and shows it: the side with more to see fades out
 * (whatever the background), so a cut-off button reads as "there's more".
 */
fun Modifier.hintScroll(state: ScrollState, fade: Dp = 36.dp): Modifier =
    fadeEdges(state, fade).horizontalScroll(state)

/** Fades the start / end edge while there is content past it. Put it before `horizontalScroll`. */
fun Modifier.fadeEdges(state: ScrollState, fade: Dp = 36.dp): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val w = fade.toPx().coerceAtMost(size.width / 3)
        if (state.value > 0) drawRect(
            Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), startX = 0f, endX = w),
            size = Size(w, size.height), blendMode = BlendMode.DstIn,
        )
        if (state.value < state.maxValue) drawRect(
            Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = size.width - w, endX = size.width),
            topLeft = Offset(size.width - w, 0f), size = Size(w, size.height), blendMode = BlendMode.DstIn,
        )
    }

private val nudged = HashSet<String>()

/**
 * Once per app start for [key]: when the row doesn't fit, it slides a little to the side and back,
 * showing that it scrolls. Not with reduced motion; a finger on it simply takes over.
 */
@Composable
fun NudgeOnce(state: ScrollState, key: String) {
    val px = with(LocalDensity.current) { 64.dp.toPx() }.toInt()
    val context = androidx.compose.ui.platform.LocalContext.current
    val overflows = state.maxValue in 1 until Int.MAX_VALUE
    LaunchedEffect(overflows) {
        if (!overflows || state.value != 0 || android.provider.Settings.Global.getFloat(context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f || !nudged.add(key)) return@LaunchedEffect
        delay(650)
        if (state.isScrollInProgress || state.value != 0) return@LaunchedEffect
        state.animateScrollTo(minOf(px, state.maxValue), tween(420))
        delay(200)
        state.animateScrollTo(0, tween(480))
    }
}
