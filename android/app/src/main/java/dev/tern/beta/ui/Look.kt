package dev.tern.beta.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.settings.auroraBackdrop

/**
 * Tern's "looks" (port of the design tokens in ui/src/app.css): Glass (default), Aurora,
 * Business, Classic and Minimal, each light or dark, with the chosen accent colour.
 */
enum class Style { GLASS, AURORA, BUSINESS, CLASSIC, MINIMAL;
    val key get() = name.lowercase()
    companion object { fun of(s: String?) = entries.firstOrNull { it.key == s } ?: GLASS }
}

val ACCENTS = listOf("#4f46e5", "#2563eb", "#0d9488", "#16a34a", "#e11d48", "#d97706", "#475569")

/** A radial glow of the canvas: centre as fractions of the screen, radius in fractions of its width. */
data class Glow(val color: Color, val x: Float, val y: Float, val radius: Float)

@Immutable
data class Tokens(
    val dark: Boolean,
    val accent: Color,
    val accentStrong: Color,
    val accentSoft: Color,
    val fg: Color,
    val muted: Color,
    val faint: Color,
    val border: Color,
    val surface: Color,
    val surface2: Color,
    /** Canvas: base gradient + glows (Glass, Aurora) or a flat colour. */
    val canvasTop: Color,
    val canvasBottom: Color,
    val glows: List<Glow>,
    /** Panes (list, reader, sheets) over the canvas. */
    val paneBg: Color,
    val navSelectedBg: Color,
    val navSelectedFg: Color,
    val countBg: Color,
    val countFg: Color,
    val rowSelected: Color,
    /** Primary buttons: a gradient from/to (equal = flat). */
    val primaryFrom: Color,
    val primaryTo: Color,
    val danger: Color,
    val ok: Color,
    val radius: Dp,
    val titleSize: TextUnit,
    /** Business: the ink column (drawer, bars). */
    val ink: Color?,
)

private fun mix(a: Color, b: Color, amountOfA: Float) = lerp(b, a, amountOfA)
fun hex(s: String): Color = runCatching { Color(android.graphics.Color.parseColor(s)) }.getOrDefault(Color(0xFF4F46E5))

fun tokens(style: Style, dark: Boolean, accent: Color): Tokens {
    val white = Color.White; val black = Color.Black
    // Classic (the base tokens).
    var t = if (!dark) Tokens(
        dark = false, accent = accent, accentStrong = mix(accent, black, 0.85f), accentSoft = accent.copy(alpha = 0.13f),
        fg = hex("#111827"), muted = hex("#525a67"), faint = hex("#5f6672"), border = hex("#e4e6eb"),
        surface = white, surface2 = hex("#f8f9fb"), canvasTop = hex("#f3f4f7"), canvasBottom = hex("#f3f4f7"), glows = emptyList(),
        paneBg = white, navSelectedBg = accent.copy(alpha = 0.13f), navSelectedFg = accent, countBg = accent, countFg = white,
        rowSelected = mix(accent, white, 0.11f), primaryFrom = accent, primaryTo = accent, danger = hex("#dc2626"), ok = hex("#16a34a"),
        radius = 12.dp, titleSize = 17.5.sp, ink = null,
    ) else Tokens(
        dark = true, accent = accent, accentStrong = mix(accent, black, 0.85f), accentSoft = accent.copy(alpha = 0.22f),
        fg = hex("#e7e9ee"), muted = hex("#9aa1ae"), faint = hex("#858d9b"), border = hex("#272b34"),
        surface = hex("#171a21"), surface2 = hex("#1c2028"), canvasTop = hex("#0e1015"), canvasBottom = hex("#0e1015"), glows = emptyList(),
        paneBg = hex("#171a21"), navSelectedBg = accent.copy(alpha = 0.22f), navSelectedFg = mix(accent, white, 0.7f), countBg = accent, countFg = white,
        rowSelected = mix(accent, hex("#171a21"), 0.2f), primaryFrom = accent, primaryTo = accent, danger = hex("#f87171"), ok = hex("#4ade80"),
        radius = 12.dp, titleSize = 17.5.sp, ink = null,
    )
    val purple = hex("#a855f7"); val cyan = hex("#22d3ee"); val pink = hex("#f472b6")
    t = when (style) {
        Style.CLASSIC -> t
        Style.GLASS -> if (!dark) t.copy(
            canvasTop = hex("#eef0f7"), canvasBottom = hex("#e8eaf3"),
            glows = listOf(Glow(accent.copy(alpha = 0.22f), -0.05f, -0.1f, 1.6f), Glow(cyan.copy(alpha = 0.16f), 1.05f, 1.1f, 1.4f), Glow(pink.copy(alpha = 0.10f), 0.8f, -0.1f, 0.9f)),
            paneBg = white.copy(alpha = 0.82f), navSelectedBg = white.copy(alpha = 0.9f), navSelectedFg = t.accentStrong,
            countBg = mix(accent, white, 0.14f), countFg = t.accentStrong, rowSelected = mix(accent, white, 0.12f),
            primaryFrom = accent, primaryTo = mix(accent, purple, 0.55f), radius = 18.dp, titleSize = 21.7.sp,
        ) else t.copy(
            surface = hex("#161922"), surface2 = hex("#1b1f29"), border = white.copy(alpha = 0.08f),
            canvasTop = hex("#0a0c12"), canvasBottom = hex("#0d1017"),
            glows = listOf(Glow(accent.copy(alpha = 0.42f), -0.05f, -0.1f, 1.4f), Glow(cyan.copy(alpha = 0.18f), 1.05f, 1.1f, 1.3f), Glow(pink.copy(alpha = 0.12f), 0.75f, -0.1f, 0.9f)),
            paneBg = hex("#14171f").copy(alpha = 0.8f), navSelectedBg = white.copy(alpha = 0.09f), navSelectedFg = mix(accent, white, 0.45f),
            countBg = accent.copy(alpha = 0.28f), countFg = mix(accent, white, 0.35f), rowSelected = mix(accent, hex("#14171f"), 0.25f),
            primaryFrom = accent, primaryTo = mix(accent, purple, 0.55f), radius = 18.dp, titleSize = 21.7.sp,
        )
        Style.AURORA -> {
            val glows = listOf(
                Glow(accent.copy(alpha = if (dark) 0.85f else 0.38f), 0.12f, 0.08f, 1.0f),
                Glow(hex("#e879f9").copy(alpha = if (dark) 0.55f else 0.24f), 0.88f, 0.04f, 0.9f),
                Glow(cyan.copy(alpha = if (dark) 0.55f else 0.26f), 0.78f, 0.96f, 1.1f),
                Glow(hex("#34d399").copy(alpha = if (dark) 0.35f else 0.16f), 0.3f, 1.0f, 0.75f),
            )
            val grad = accent to mix(accent, hex("#d946ef"), 0.45f)
            if (!dark) t.copy(
                canvasTop = hex("#f4f2fb"), canvasBottom = hex("#f6eef7"), glows = glows, muted = hex("#4d5462"),
                border = hex("#1e1e3c").copy(alpha = 0.1f), paneBg = white.copy(alpha = 0.55f),
                navSelectedBg = white.copy(alpha = 0.8f), navSelectedFg = mix(accent, black, 0.8f),
                countBg = accent, countFg = white, rowSelected = white.copy(alpha = 0.75f),
                primaryFrom = mix(accent, cyan, 0.9f), primaryTo = grad.second, radius = 22.dp, titleSize = 23.8.sp,
            ) else t.copy(
                canvasTop = hex("#0b0a1c"), canvasBottom = hex("#071016"), glows = glows, fg = hex("#eef0f7"), muted = hex("#a3a9ba"),
                border = white.copy(alpha = 0.09f), surface = hex("#12131c"), surface2 = hex("#181a25"), paneBg = hex("#0a0b16").copy(alpha = 0.5f),
                navSelectedBg = white.copy(alpha = 0.12f), navSelectedFg = white, countBg = accent, countFg = white,
                rowSelected = white.copy(alpha = 0.1f), primaryFrom = mix(accent, cyan, 0.9f), primaryTo = grad.second, radius = 22.dp, titleSize = 23.8.sp,
            )
        }
        Style.BUSINESS -> if (!dark) t.copy(
            fg = hex("#0f172a"), muted = hex("#475569"), faint = hex("#556070"), border = hex("#e6e8ec"),
            canvasTop = hex("#121a2b"), canvasBottom = hex("#0b111d"), glows = listOf(Glow(accent.copy(alpha = 0.16f), 0f, 0f, 1.2f)), paneBg = white, ink = hex("#0e1422"),
            navSelectedBg = hex("#eceff3"), navSelectedFg = hex("#0f172a"), countBg = hex("#eef1f5"), countFg = hex("#334155"), radius = 12.dp, titleSize = 20.3.sp, rowSelected = mix(accent, white, 0.07f),
        ) else t.copy(
            fg = hex("#e6e8ec"), muted = hex("#a0a7b3"), faint = hex("#8c93a0"), border = hex("#262a32"), surface = hex("#15181d"),
            canvasTop = hex("#0c0e13"), canvasBottom = hex("#07080b"), glows = listOf(Glow(accent.copy(alpha = 0.12f), 0f, 0f, 1.2f)), paneBg = hex("#15181d"), ink = hex("#090b0f"),
            navSelectedBg = hex("#262a32"), navSelectedFg = hex("#e6e8ec"), countBg = hex("#262a32"), countFg = hex("#d4d8de"), radius = 12.dp, titleSize = 20.3.sp, rowSelected = mix(accent, hex("#15181d"), 0.14f), surface2 = hex("#1b1f25"),
        )
        Style.MINIMAL -> {
            val s = if (dark) hex("#121419") else white
            t.copy(surface = s, surface2 = if (dark) hex("#1a1d24") else t.surface2, canvasTop = s, canvasBottom = s, paneBg = s, navSelectedBg = t.surface2, navSelectedFg = t.fg,
                countBg = Color.Transparent, countFg = t.muted, rowSelected = t.surface2, radius = 10.dp, titleSize = 22.4.sp)
        }
    }
    return t
}

val LocalTokens = staticCompositionLocalOf { tokens(Style.GLASS, false, hex(ACCENTS[0])) }

/** The look the user picked (Settings › Appearance); updated by [Looks.apply]. */
object Looks {
    val style = mutableStateOf(Style.GLASS)
    /** "system" | "light" | "dark". */
    val theme = mutableStateOf("system")
    /** `#rrggbb` or "auto" (Material You). */
    val accent = mutableStateOf(ACCENTS[0])
    /** Settings › Text size (80–150 %): the root font size scales, like `--text-scale`. */
    val textScale = mutableStateOf(1f)
    /** Density "compact": 13px text and tighter rows (`:root[data-density="compact"]`). */
    val compact = mutableStateOf(false)
}

@Composable
fun TernTheme(content: @Composable () -> Unit) {
    val dark = when (Looks.theme.value) { "light" -> false; "dark" -> true; else -> isSystemInDarkTheme() }
    val ctx = LocalContext.current
    val accent = if (Looks.accent.value == "auto" && Build.VERSION.SDK_INT >= 31) {
        Color(ctx.getColor(android.R.color.system_accent1_600))
    } else hex(Looks.accent.value.takeIf { it.startsWith("#") } ?: ACCENTS[0])
    val t = tokens(Looks.style.value, dark, accent)
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val scheme = base.copy(
        primary = t.accent, onPrimary = Color.White, primaryContainer = t.accentSoft, onPrimaryContainer = t.accentStrong.takeIf { !dark } ?: Color.White,
        secondary = t.accent, secondaryContainer = t.navSelectedBg, onSecondaryContainer = t.navSelectedFg,
        background = t.canvasTop, onBackground = t.fg,
        surface = t.surface, onSurface = t.fg, onSurfaceVariant = t.muted, surfaceVariant = t.surface2,
        surfaceContainer = t.surface, surfaceContainerLow = t.surface, surfaceContainerHigh = t.surface2, surfaceContainerHighest = t.surface2,
        surfaceContainerLowest = t.surface,
        outline = t.border, outlineVariant = t.border, error = t.danger,
    )
    CompositionLocalProvider(LocalTokens provides t) {
        MaterialTheme(colorScheme = scheme, typography = TernType) {
            // Text outside a Surface/Scaffold (Reader, Canvas screens) is the look's fg, not black.
            val d = androidx.compose.ui.platform.LocalDensity.current
            val scale = Looks.textScale.value * (if (Looks.compact.value) 13f / 14f else 1f)
            CompositionLocalProvider(
                LocalContentColor provides t.fg,
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, d.fontScale * scale),
                content = content,
            )
        }
    }
}

/** The canvas behind everything (gradient + glows in Glass and Aurora). */
@Composable
fun Canvas(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    Box(modifier.canvasBackground(), content = content)
}

/** The look's canvas (gradient + glows) as a background. */
@Composable
fun Modifier.canvasBackground(): Modifier {
    val t = LocalTokens.current
    return this
        .background(Brush.verticalGradient(listOf(t.canvasTop, t.canvasBottom)))
        .auroraBackdrop() // Settings › Appearance › Background (Aurora only)
        .drawBehind {
            for (g in t.glows) {
                val r = size.width * g.radius
                drawRect(Brush.radialGradient(listOf(g.color, g.color.copy(alpha = 0f)), Offset(size.width * g.x, size.height * g.y), r))
            }
        }
}

/** The primary gradient (New message, Send). */
@Composable
fun primaryBrush(): Brush { val t = LocalTokens.current; return Brush.linearGradient(listOf(t.primaryFrom, t.primaryTo)) }

/** Avatar hue from the address (Avatar.svelte's hash). */
fun avatarHue(email: String): Float {
    var h = 0
    for (c in email.lowercase()) h = (h * 31 + c.code) % 360
    return h.toFloat()
}

/** Initials as on the desktop: a name that is just the address counts as no name. */
fun initials(name: String?, email: String): String {
    val n = name?.takeIf { !it.contains("@") && it.isNotBlank() }
    val source = (n ?: email.substringBefore("@")).trim()
    val parts = source.split(Regex("[\\s._-]+")).filter { p -> p.any { it.isLetterOrDigit() } }
    if (parts.isEmpty()) return "?"
    val letters = if (parts.size > 1) "${parts[0].first { it.isLetterOrDigit() }}${parts.last().first { it.isLetterOrDigit() }}" else "${parts[0].first { it.isLetterOrDigit() }}"
    return letters.uppercase()
}

val TernBlue = Color(0xFF4F46E5)

/**
 * Type scale of the desktop/phone app: a 14px root (`app.css`), system font, no extra
 * letter spacing (Material's defaults are 16sp with tracking, which made everything bigger).
 */
private fun ts(size: Double, line: Double, weight: Int = 400) = androidx.compose.ui.text.TextStyle(
    fontSize = size.sp, lineHeight = line.sp, letterSpacing = 0.sp,
    fontWeight = androidx.compose.ui.text.font.FontWeight(weight),
)
val TernType = Typography(
    displayLarge = ts(40.0, 48.0, 700), displayMedium = ts(34.0, 42.0, 700), displaySmall = ts(28.0, 36.0, 700),
    headlineLarge = ts(26.0, 32.0, 700), headlineMedium = ts(23.0, 30.0, 700), headlineSmall = ts(20.0, 26.0, 700),
    titleLarge = ts(18.0, 24.0, 700), titleMedium = ts(15.0, 21.0, 600), titleSmall = ts(14.0, 20.0, 600),
    bodyLarge = ts(14.0, 20.3), bodyMedium = ts(13.0, 18.5), bodySmall = ts(12.0, 16.5),
    labelLarge = ts(14.0, 20.0, 600), labelMedium = ts(12.0, 16.0, 600), labelSmall = ts(11.0, 14.0, 600),
)

/** CSS rem on the phone layout = 14dp. */
val Number.rem: Dp get() = (toFloat() * 14f).dp
val Number.remSp: TextUnit get() = (toFloat() * 14f).sp

/** Aurora's folder title: fg → accent → orchid (app.css `.pane-title h1`). */
@Composable
fun auroraTitleBrush(): Brush {
    val t = LocalTokens.current
    return Brush.linearGradient(
        0.1f to t.fg, 0.55f to lerp(t.fg, t.accent, 0.55f), 0.95f to lerp(t.fg, hex("#e879f9"), 0.75f),
    )
}
