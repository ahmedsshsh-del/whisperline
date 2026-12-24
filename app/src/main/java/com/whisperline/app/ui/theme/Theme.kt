package com.whisperline.app.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

val WhisperEmerald = Color(0xFF10B981)
val WhisperTeal = Color(0xFF2DD4BF)
val WhisperNavy = Color(0xFF0B1117)
val WhisperSurface = Color(0xFF131C26)
val WhisperSurfaceVariant = Color(0xFF1D2936)
val WhisperOnSurface = Color(0xFFE6EDF3)
val WhisperMutedText = Color(0xFF8B98A5)
val WhisperDanger = Color(0xFFEF4444)
val WhisperAmber = Color(0xFFF59E0B)

@Immutable
data class WhisperExtendedColors(
    val emerald: Color,
    val amber: Color,
    val danger: Color,
    val mutedText: Color,
    val cardBorder: Color
)

private val WhisperDarkExtendedColors = WhisperExtendedColors(
    emerald = Color(0xFF10B981),
    amber = Color(0xFFF59E0B),
    danger = Color(0xFFEF4444),
    mutedText = Color(0xFF8B98A5),
    cardBorder = Color(0xFF223040)
)

private val WhisperLightExtendedColors = WhisperExtendedColors(
    emerald = Color(0xFF059669),
    amber = Color(0xFFB45309),
    danger = Color(0xFFDC2626),
    mutedText = Color(0xFF475569),
    cardBorder = Color(0xFFE2E8F0)
)

val LocalWhisperColors = staticCompositionLocalOf { WhisperDarkExtendedColors }

object WhisperTheme {
    val colors: WhisperExtendedColors
        @Composable
        @ReadOnlyComposable
        get() = LocalWhisperColors.current
}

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

private val WhisperLightColorScheme = lightColorScheme(
    primary = Color(0xFF059669),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD1FAE5),
    onPrimaryContainer = Color(0xFF065F46),
    secondary = Color(0xFF0D9488),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCCFBF1),
    onSecondaryContainer = Color(0xFF115E59),
    background = Color(0xFFF4F7FA),
    onBackground = Color(0xFF0F172A),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFEAF0F6),
    onSurfaceVariant = Color(0xFF475569),
    error = Color(0xFFDC2626),
    onError = Color.White,
    outline = Color(0xFFCBD5E1)
)

@Composable
fun WhisperLineTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) WhisperDarkColorScheme else WhisperLightColorScheme
    val extendedColors = if (darkTheme) WhisperDarkExtendedColors else WhisperLightExtendedColors

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !darkTheme
            insetsController.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    CompositionLocalProvider(LocalWhisperColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            content = content
        )
    }
}
