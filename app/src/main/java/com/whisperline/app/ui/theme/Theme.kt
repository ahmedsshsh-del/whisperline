package com.whisperline.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val WhisperEmerald = Color(0xFF10B981)
val WhisperTeal = Color(0xFF2DD4BF)
val WhisperNavy = Color(0xFF0B1117)
val WhisperSurface = Color(0xFF131C26)
val WhisperSurfaceVariant = Color(0xFF1D2936)
val WhisperOnSurface = Color(0xFFE6EDF3)
val WhisperMutedText = Color(0xFF8B98A5)
val WhisperDanger = Color(0xFFEF4444)
val WhisperAmber = Color(0xFFF59E0B)

private val WhisperDarkColorScheme = darkColorScheme(
    primary = WhisperEmerald,
    onPrimary = Color(0xFF032117),
    primaryContainer = Color(0xFF0A3D2E),
    onPrimaryContainer = Color(0xFFA7F3D0),
    secondary = WhisperTeal,
    onSecondary = Color(0xFF042622),
    secondaryContainer = Color(0xFF134E4A),
    onSecondaryContainer = Color(0xFF99F6E4),
    background = WhisperNavy,
    onBackground = WhisperOnSurface,
    surface = WhisperSurface,
    onSurface = WhisperOnSurface,
    surfaceVariant = WhisperSurfaceVariant,
    onSurfaceVariant = WhisperMutedText,
    error = WhisperDanger,
    onError = Color.White,
    outline = Color(0xFF2D3B4A)
)

@Composable
fun WhisperLineTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = WhisperDarkColorScheme,
        content = content
    )
}
