package app.nearbox.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val Indigo = Color(0xFF5B5FF1)
val Sky = Color(0xFF0EA5E9)
val Ok = Color(0xFF12B76A)
val Warn = Color(0xFFF79009)
val Bad = Color(0xFFF04438)
val BrandGradient = Brush.linearGradient(listOf(Color(0xFF6366F1), Sky))

data class Extra(val muted: Color, val line: Color, val card2: Color)
val LocalExtra = staticCompositionLocalOf { Extra(Color.Gray, Color.LightGray, Color.White) }

private val Light = lightColorScheme(
    primary = Indigo, onPrimary = Color.White, secondary = Sky,
    background = Color(0xFFF4F6FB), surface = Color.White, onSurface = Color(0xFF0B1220), onBackground = Color(0xFF0B1220),
    surfaceVariant = Color(0xFFF8F9FC), outline = Color(0x140F172A), error = Bad,
)
private val Dark = darkColorScheme(
    primary = Color(0xFF7C7FF5), onPrimary = Color.White, secondary = Sky,
    background = Color(0xFF0A0D16), surface = Color(0xFF121826), onSurface = Color(0xFFEEF2FF), onBackground = Color(0xFFEEF2FF),
    surfaceVariant = Color(0xFF171E2E), outline = Color(0x12FFFFFF), error = Bad,
)

private val Type = Typography(
    headlineSmall = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp),
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp),
    bodyMedium = TextStyle(fontSize = 14.sp),
    bodySmall = TextStyle(fontSize = 12.5.sp),
    labelLarge = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp),
)

@Composable
fun NearboxTheme(theme: String, content: @Composable () -> Unit) {
    val dark = when (theme) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
    val extra = if (dark) Extra(Color(0xFF98A2B3), Color(0x12FFFFFF), Color(0xFF171E2E)) else Extra(Color(0xFF667085), Color(0x140F172A), Color(0xFFF8F9FC))
    val scheme = if (dark) Dark else Light
    androidx.compose.runtime.CompositionLocalProvider(LocalExtra provides extra) {
        MaterialTheme(colorScheme = scheme, typography = Type) {
            // Text drawn straight on the background (not inside a card) uses the theme's text colour
            // instead of the default black, which was unreadable in dark mode.
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides scheme.onBackground, content = content)
        }
    }
}
