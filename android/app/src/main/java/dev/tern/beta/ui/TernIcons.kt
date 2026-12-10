package dev.tern.beta.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.concurrent.ConcurrentHashMap

/**
 * The desktop app's icons (ui/src/Icon.svelte, generated into [ICON_PATHS]): 24×24, stroke
 * 1.8, round caps and joins; `filled` also fills the shape (a flagged star, …).
 */
object TernIcons {
    private val cache = ConcurrentHashMap<String, ImageVector>()

    fun get(name: String, filled: Boolean = false): ImageVector = cache.getOrPut("$name|$filled") {
        val d = ICON_PATHS[name] ?: ICON_PATHS.getValue("folder")
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).addPath(
            pathData = PathParser().parsePathString(d).toNodes(),
            fill = if (filled) SolidColor(Color.Black) else null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ).build()
    }

    /** The icon for a folder's role (Inbox, Sent, …), else a folder. */
    fun forRole(role: String?): ImageVector = get(role?.let { ICON_FOR_ROLE[it] } ?: "folder")
}

/** An icon from Tern's set, tinted like Material's [Icon]. */
@Composable
fun TernIcon(name: String, contentDescription: String?, modifier: Modifier = Modifier, size: Dp = 18.dp, filled: Boolean = false, tint: Color = LocalContentColor.current) {
    Icon(TernIcons.get(name, filled), contentDescription, modifier.size(size), tint = tint)
}

internal const val BIRD = "M12 4 C12.28 4.7 12.5 5.35 12.63 6.05 C12.73 6.6 12.78 7.15 12.8 7.7 C14.2 6.5 16 5.95 17.9 6.15 C19.9 6.4 21.6 7.6 23.2 9.9 C21.3 8.95 19.3 8.75 17.4 9.05 C15.7 9.35 14.2 10.05 13.35 11.2 L13.3 12.9 L15.35 19.6 L14.55 19.75 L12 15.4 L9.45 19.75 L8.65 19.6 L10.7 12.9 L10.65 11.2 C9.8 10.05 8.3 9.35 6.6 9.05 C4.7 8.75 2.7 8.95 0.8 9.9 C2.4 7.6 4.1 6.4 6.1 6.15 C8 5.95 9.8 6.5 11.2 7.7 C11.22 7.15 11.27 6.6 11.37 6.05 C11.5 5.35 11.72 4.7 12 4 Z"
private val birdPath: Path by lazy { PathParser().parsePathString(BIRD).toPath() }

/**
 * Tern's mark (ui/src/TernMark.svelte): the tern in flight; `tile` draws the whole app icon
 * (gradient tile, shine, tilted white bird) exactly like src-tauri/icons/icon-source.svg.
 */
@Composable
fun TernMark(size: Dp = 24.dp, tile: Boolean = false, color: Color = LocalContentColor.current, modifier: Modifier = Modifier) {
    Canvas(modifier.size(size)) {
        if (!tile) {
            scale(this.size.width / 24f, this.size.height / 24f, Offset.Zero) { drawPath(birdPath, color) }
            return@Canvas
        }
        val s = this.size.width / 1024f
        scale(s, s, Offset.Zero) {
            val corner = androidx.compose.ui.geometry.CornerRadius(232f, 232f)
            drawRoundRect(
                Brush.linearGradient(0f to Color(0xFF3FA7E8), 0.45f to Color(0xFF4F46E5), 1f to Color(0xFFA44AD8), start = Offset.Zero, end = Offset(1024f, 1024f)),
                cornerRadius = corner, size = androidx.compose.ui.geometry.Size(1024f, 1024f),
            )
            drawRoundRect(
                Brush.verticalGradient(0f to Color.White.copy(alpha = 0.28f), 0.5f to Color.White.copy(alpha = 0f), startY = 0f, endY = 1024f),
                cornerRadius = corner, size = androidx.compose.ui.geometry.Size(1024f, 1024f),
            )
            // translate(512 540) rotate(-8) scale(38) translate(-12 -12)
            translate(512f, 540f) {
                rotate(-8f, pivot = Offset.Zero) {
                    scale(38f, 38f, pivot = Offset.Zero) {
                        translate(-12f, -12f) { drawPath(birdPath, Color.White) }
                    }
                }
            }
        }
    }
}
