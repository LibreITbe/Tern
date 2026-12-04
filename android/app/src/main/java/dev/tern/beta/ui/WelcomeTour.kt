package dev.tern.beta.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.tern.beta.settings.Prefs
import kotlin.math.roundToInt

/**
 * The welcome tour (WelcomeTour.svelte / tour.svelte.ts) on the phone: shown once per device
 * (`Settings.tourSeen`) when the main view shows with accounts, and again from Settings ›
 * Updates › Help. Each step lights up a real part of the screen (a cut-out in a dimmed layer,
 * found through [tourTarget]) with a card next to it; a step whose part isn't on screen shows
 * the card in the middle. Back skips.
 */
object Tour {
    var open by mutableStateOf(false)
        private set

    /** Where the parts are (window coordinates), by name. */
    internal val targets = mutableStateMapOf<String, Rect>()

    fun start() { open = true }

    fun close() {
        open = false
        if (!Prefs.current.tourSeen) Prefs.update { it.copy(tourSeen = true) }
    }
}

/** Marks a part of the screen the tour can point at. */
fun Modifier.tourTarget(name: String): Modifier = composed {
    DisposableEffect(name) { onDispose { Tour.targets.remove(name) } }
    onGloballyPositioned { c ->
        val r = c.boundsInWindow()
        if (r.width > 0f && r.height > 0f) { if (Tour.targets[name] != r) Tour.targets[name] = r } else Tour.targets.remove(name)
    }
}

private class TourStep(val title: String, val text: String, val target: List<String>)

@Composable
fun WelcomeTourOverlay() {
    if (!Tour.open) return
    val tk = LocalTokens.current
    val density = LocalDensity.current
    val steps = listOf(
        TourStep(tr("Welcome to Tern"), tr("A quick look around: a few short steps. Tap Next to go on, or Skip at any time."), emptyList()),
        TourStep(tr("Search"), tr("Search all your mail here, also mail that is only on this phone when you're offline."), listOf("search")),
        TourStep(tr("Folders and views"), tr("Open the menu for your folders and accounts, and views such as Unread and Flagged."), listOf("menu")),
        TourStep(tr("Write a message"), tr("Start a new message here."), listOf("compose")),
        TourStep(
            tr("Inbox tabs"),
            tr("In the Inbox, tabs sort mail into People, Newsletters and Notifications, so the mail from people stays on top. You can switch them off in Settings › Reading."),
            listOf("tabs"),
        ),
        TourStep(tr("Today, calendar and more"), tr("Switch between Today, Mail, Calendar, Contacts and Files at the bottom."), listOf("modules")),
        TourStep(
            tr("Looks and themes"),
            tr("Settings › Appearance has five looks (Aurora, Glass, Business, Classic, Minimal), light and dark themes, accent colours, text size and where the reading pane goes."),
            listOf("settings"),
        ),
    )
    var index by remember { mutableIntStateOf(0) }
    val step = steps[index]
    val last = index == steps.lastIndex
    fun go(next: Int) { if (next >= steps.size) Tour.close() else if (next >= 0) index = next }
    BackHandler { Tour.close() }

    var origin by remember { mutableStateOf(Offset.Zero) }
    var box by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    var cardH by remember { mutableIntStateOf(0) }
    val spot = step.target.firstNotNullOfOrNull { Tour.targets[it] }?.translate(-origin)
    val pad = with(density) { 6.dp.toPx() }
    val ring = tk.accent
    Box(
        Modifier.fillMaxSize()
            .onGloballyPositioned { origin = it.boundsInWindow().topLeft; box = it.size }
            // Nothing under the tour takes touches: being hit here is enough (Compose doesn't pass
            // touches on to siblings below). Don't consume them: a finger always moves a little,
            // and consumed moves made the card's buttons cancel every real tap.
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
            .drawBehind {
                val dim = Color(0x8C080A12)
                if (spot == null) { drawRect(dim); return@drawBehind }
                val hole = spot.inflate(pad)
                val r = 10.dp.toPx()
                val path = Path().apply {
                    fillType = PathFillType.EvenOdd
                    addRect(Rect(Offset.Zero, size))
                    addRoundRect(RoundRect(hole, CornerRadius(r, r)))
                }
                drawPath(path, dim)
                drawRoundRect(ring.copy(alpha = 0.85f), hole.topLeft, hole.size, CornerRadius(r, r), style = Stroke(3.dp.toPx()))
            },
    ) {
        // Where the card goes: below the part, else above it; in the middle without one.
        val margin = with(density) { 16.dp.toPx() }
        val gap = with(density) { 14.dp.toPx() }
        val top: Float = when {
            spot == null || cardH == 0 -> (box.height - cardH) / 2f
            spot.bottom + pad + gap + cardH + margin <= box.height -> spot.bottom + pad + gap
            else -> (spot.top - pad - gap - cardH).coerceAtLeast(margin)
        }
        val shape = RoundedCornerShape(tk.radius)
        Column(
            Modifier.align(Alignment.TopCenter)
                .offset { IntOffset(0, top.roundToInt().coerceAtLeast(0)) }
                .padding(horizontal = 1.rem).widthIn(max = 26.rem).fillMaxWidth()
                .onSizeChanged { cardH = it.height }
                .shadow(24.dp, shape, ambientColor = Color(0x2E101828), spotColor = Color(0x2E101828))
                .clip(shape).background(tk.surface).border(1.dp, tk.border, shape)
                .padding(start = 1.2.rem, end = 1.2.rem, top = 1.1.rem, bottom = 1.rem)
                .semantics { liveRegion = LiveRegionMode.Polite },
        ) {
            Text(tr("Step {n} of {total}", "n" to (index + 1).toString(), "total" to steps.size.toString()),
                color = tk.muted, fontSize = 0.8.remSp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(0.3.rem))
            Text(step.title, color = tk.fg, fontSize = 1.15.remSp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(0.45.rem))
            Text(step.text, color = tk.fg, lineHeight = 1.5.remSp)
            Row(Modifier.padding(top = 0.9.rem, bottom = 0.2.rem), horizontalArrangement = Arrangement.spacedBy(0.35.rem)) {
                for (i in steps.indices) Box(Modifier.size(0.45.rem).clip(CircleShape).background(if (i == index) tk.accent else tk.border))
            }
            Row(Modifier.fillMaxWidth().padding(top = 0.7.rem), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                TourButton(if (last) tr("Close") else tr("Skip"), kind = 0) { Tour.close() }
                Spacer(Modifier.weight(1f))
                if (index > 0) TourButton(tr("Back"), kind = 1) { go(index - 1) }
                TourButton(if (last) tr("Done") else tr("Next"), kind = 2) { go(index + 1) }
            }
        }
    }
}

/** 0 = ghost, 1 = secondary, 2 = primary (app.css buttons). */
@Composable
private fun TourButton(label: String, kind: Int, onClick: () -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius * 0.55f)
    Box(
        Modifier.clip(shape)
            .then(
                when (kind) {
                    2 -> Modifier.background(primaryBrush())
                    1 -> Modifier.background(tk.surface).border(1.dp, tk.border, shape)
                    else -> Modifier
                },
            )
            .clickable(onClick = onClick).padding(horizontal = 0.9.rem, vertical = 0.5.rem),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = when (kind) { 2 -> Color.White; 1 -> tk.fg; else -> tk.muted }, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}
