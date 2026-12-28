package com.btrelay.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val BgDark = Color(0xFF0B0F17)
val SurfaceDark = Color(0xFF121826)
val SurfaceElevated = Color(0xFF192234)
val BorderSubtle = Color(0xFF26324A)
val AccentCyan = Color(0xFF22D3EE)
val AccentTeal = Color(0xFF14B8A6)
val AccentGreen = Color(0xFF34D399)
val AccentAmber = Color(0xFFFBBF24)
val AccentRed = Color(0xFFF87171)
val TextPrimary = Color(0xFFE8EEF8)
val TextMuted = Color(0xFF94A3B8)

private val BtRelayColorScheme = darkColorScheme(
    primary = AccentCyan,
    onPrimary = Color(0xFF04131A),
    primaryContainer = Color(0xFF0E3A4A),
    onPrimaryContainer = Color(0xFFA5F3FC),
    secondary = AccentTeal,
    onSecondary = Color(0xFF05201D),
    secondaryContainer = Color(0xFF113834),
    onSecondaryContainer = Color(0xFF99F6E4),
    tertiary = AccentAmber,
    onTertiary = Color(0xFF241A02),
    background = BgDark,
    onBackground = TextPrimary,
    surface = SurfaceDark,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceElevated,
    onSurfaceVariant = TextMuted,
    outline = BorderSubtle,
    error = AccentRed,
    onError = Color(0xFF290707)
)

@Composable
fun BtRelayTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = BtRelayColorScheme,
        content = content
    )
}
