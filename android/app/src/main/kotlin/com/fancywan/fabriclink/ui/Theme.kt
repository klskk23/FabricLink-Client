package com.fancywan.fabriclink.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/** Colours outside the Material scheme: status tones and the two chart series. */
data class ExtraColors(
    val success: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val chartDown: Color,
    val chartUp: Color,
)

private val lightScheme = lightColorScheme(
    primary = Color(0xFF33618E), onPrimary = Color.White,
    primaryContainer = Color(0xFFD0E4FF), onPrimaryContainer = Color(0xFF001D35),
    secondaryContainer = Color(0xFFD9E3F4), onSecondaryContainer = Color(0xFF121C28),
    surface = Color(0xFFF8F9FF), onSurface = Color(0xFF181C20), onSurfaceVariant = Color(0xFF42474E),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF1F3FA),
    surfaceContainer = Color(0xFFEBEEF4), surfaceContainerHigh = Color(0xFFE5E8EE),
    surfaceContainerHighest = Color(0xFFE0E2E9), background = Color(0xFFF8F9FF), onBackground = Color(0xFF181C20),
    outline = Color(0xFF72777F), outlineVariant = Color(0xFFC2C7CF),
    error = Color(0xFFBA1A1A), onError = Color.White, errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF410002),
)

private val darkScheme = darkColorScheme(
    primary = Color(0xFF9FCAFC), onPrimary = Color(0xFF003258),
    primaryContainer = Color(0xFF194975), onPrimaryContainer = Color(0xFFD0E4FF),
    secondaryContainer = Color(0xFF3C4758), onSecondaryContainer = Color(0xFFD9E3F4),
    surface = Color(0xFF101418), onSurface = Color(0xFFE0E2E9), onSurfaceVariant = Color(0xFFC2C7CF),
    surfaceContainerLowest = Color(0xFF0B0E12), surfaceContainerLow = Color(0xFF181C20),
    surfaceContainer = Color(0xFF1C2024), surfaceContainerHigh = Color(0xFF272A2F),
    surfaceContainerHighest = Color(0xFF32353A), background = Color(0xFF101418), onBackground = Color(0xFFE0E2E9),
    outline = Color(0xFF8C9199), outlineVariant = Color(0xFF42474E),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005), errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
)

private val lightExtra = ExtraColors(
    success = Color(0xFF1B6B3A), successContainer = Color(0xFFB3F1C3), onSuccessContainer = Color(0xFF00210D),
    warningContainer = Color(0xFFFFDF9E), onWarningContainer = Color(0xFF261A00),
    chartDown = Color(0xFF33618E), chartUp = Color(0xFF00796B),
)

private val darkExtra = ExtraColors(
    success = Color(0xFF87D7A0), successContainer = Color(0xFF005229), onSuccessContainer = Color(0xFFB3F1C3),
    warningContainer = Color(0xFF5C4300), onWarningContainer = Color(0xFFFFDF9E),
    chartDown = Color(0xFF9FCAFC), chartUp = Color(0xFF5FD8C5),
)

val LocalExtraColors = staticCompositionLocalOf { lightExtra }

/** The desktop app's palette, light or dark following the system. */
@Composable
fun FabricTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalExtraColors provides if (dark) darkExtra else lightExtra) {
        MaterialTheme(colorScheme = if (dark) darkScheme else lightScheme, content = content)
    }
}
