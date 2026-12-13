// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

private val AirDarkColorScheme = darkColorScheme(
    primary = AirEmerald,
    onPrimary = OnAirEmerald,
    primaryContainer = AirEmeraldContainer,
    onPrimaryContainer = OnAirEmeraldContainer,
    secondary = CobaltBlue,
    onSecondary = CobaltBlueContainer,
    secondaryContainer = CobaltBlueContainer,
    onSecondaryContainer = OnCobaltContainer,
    background = ObsidianCanvas,
    onBackground = TextPrimary,
    surface = SurfaceLayer,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceElevated,
    onSurfaceVariant = TextSecondary,
    surfaceContainerLowest = ObsidianCanvas,
    surfaceContainerLow = SurfaceLayer,
    surfaceContainer = SurfaceElevated,
    surfaceContainerHigh = SurfaceBright,
    surfaceContainerHighest = SurfaceBright,
    outline = OutlineStrong,
    outlineVariant = OutlineSubtle,
    error = StatusError,
    onError = StatusErrorContainer,
    errorContainer = StatusErrorContainer,
    onErrorContainer = OnStatusErrorContainer
)

private val AirLightColorScheme = lightColorScheme(
    primary = AirEmeraldDark,
    onPrimary = LightSurface,
    primaryContainer = OnAirEmeraldContainer,
    onPrimaryContainer = OnAirEmerald,
    secondary = CobaltBlueContainer,
    onSecondary = LightSurface,
    secondaryContainer = OnCobaltContainer,
    onSecondaryContainer = CobaltBlueContainer,
    background = LightCanvas,
    onBackground = LightTextPrimary,
    surface = LightSurface,
    onSurface = LightTextPrimary,
    surfaceVariant = LightSurfaceContainer,
    onSurfaceVariant = LightTextSecondary,
    surfaceContainerLowest = LightSurface,
    surfaceContainerLow = LightCanvas,
    surfaceContainer = LightSurfaceContainer,
    surfaceContainerHigh = LightSurfaceContainer,
    outline = LightOutline,
    outlineVariant = LightOutline,
    error = StatusError,
    onError = LightSurface
)

@Composable
fun IDroidAirTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> AirDarkColorScheme
        else -> AirLightColorScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = AirTypography,
        shapes = AirShapes,
        content = content
    )
}
