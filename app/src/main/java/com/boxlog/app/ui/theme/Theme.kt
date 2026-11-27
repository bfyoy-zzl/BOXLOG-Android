package com.boxlog.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val TechBlue = Color(0xFF1E6FFF)
val RecordRed = Color(0xFFE53935)
val WarnAmber = Color(0xFFFFB300)
val InkBlack = Color(0xFF0A0C10)
val PanelDark = Color(0xFF12161D)
val PanelElevated = Color(0xFF1A1F28)
val TextPrimary = Color(0xFFF2F5FA)
val TextSecondary = Color(0xFF9BA6B5)
val SuccessGreen = Color(0xFF2ECC71)

private val BoxLogColors = darkColorScheme(
    primary = TechBlue,
    onPrimary = Color.White,
    secondary = WarnAmber,
    onSecondary = Color(0xFF141414),
    tertiary = RecordRed,
    background = InkBlack,
    onBackground = TextPrimary,
    surface = PanelDark,
    onSurface = TextPrimary,
    surfaceVariant = PanelElevated,
    onSurfaceVariant = TextSecondary,
    error = RecordRed,
    outline = Color(0xFF2A313D)
)

@Composable
fun BoxLogTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = BoxLogColors, content = content)
}
