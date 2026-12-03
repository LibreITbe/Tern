package dev.tern.beta.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

val TernBlue = Color(0xFF2563EB)

@Composable
fun TernTheme(dark: Boolean = isSystemInDarkTheme(), dynamic: Boolean = true, content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val scheme = when {
        dynamic && Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme(primary = Color(0xFF8AB4FF), secondary = Color(0xFF8AB4FF))
        else -> lightColorScheme(primary = TernBlue, secondary = TernBlue)
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

/** Avatar colour hashed from the address (like the desktop app). */
fun avatarColor(email: String): Color {
    val h = (email.lowercase().hashCode().toLong() and 0xffffffff) % 360
    return Color.hsl(h.toFloat(), 0.55f, 0.45f)
}

fun initials(name: String): String {
    val parts = name.replace(Regex("[^\\p{L}\\p{N} ]"), " ").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return when {
        parts.isEmpty() -> "?"
        parts.size == 1 -> parts[0].take(1).uppercase()
        else -> (parts[0].take(1) + parts.last().take(1)).uppercase()
    }
}
