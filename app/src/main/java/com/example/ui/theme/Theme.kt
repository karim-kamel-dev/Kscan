package com.example.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

private val MeshCraftDarkScheme = darkColorScheme(
    primary = CyanPulse,
    onPrimary = CyanOnPrimary,
    primaryContainer = CyanContainer,
    onPrimaryContainer = CyanOnContainer,
    secondary = EmeraldCoverage,
    onSecondary = EmeraldOnSecondary,
    secondaryContainer = EmeraldContainer,
    onSecondaryContainer = EmeraldOnContainer,
    tertiary = AmberCaution,
    onTertiary = AmberOnTertiary,
    tertiaryContainer = AmberContainer,
    onTertiaryContainer = AmberOnContainer,
    error = CoralError,
    onError = CoralOnError,
    errorContainer = CoralContainer,
    onErrorContainer = CoralOnContainer,
    background = ObsidianBg,
    onBackground = TextPrimaryDark,
    surface = SlateSurface,
    onSurface = TextPrimaryDark,
    surfaceVariant = SlateSurfaceElevated,
    onSurfaceVariant = TextSecondaryDark,
    surfaceContainerLow = SlateSurface,
    surfaceContainer = SlateSurfaceElevated,
    surfaceContainerHigh = SlateSurfaceHigh,
    outline = OutlineDark
)

private val MeshCraftLightScheme = lightColorScheme(
    primary = CyanDeep,
    onPrimary = StudioLightSurface,
    primaryContainer = CyanLightContainer,
    onPrimaryContainer = CyanDeep,
    secondary = EmeraldDeep,
    onSecondary = StudioLightSurface,
    secondaryContainer = EmeraldLightContainer,
    onSecondaryContainer = EmeraldDeep,
    tertiary = AmberDeep,
    onTertiary = StudioLightSurface,
    tertiaryContainer = AmberLightContainer,
    onTertiaryContainer = AmberDeep,
    background = StudioLightBg,
    onBackground = TextPrimaryLight,
    surface = StudioLightSurface,
    onSurface = TextPrimaryLight,
    surfaceVariant = StudioLightElevated,
    onSurfaceVariant = TextSecondaryLight,
    surfaceContainerLow = StudioLightSurface,
    surfaceContainer = StudioLightElevated,
    outline = OutlineLight
)

val MeshCraftShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp)
)

@Composable
fun MeshCraftTheme(
    darkTheme: Boolean = true, // Precision 3D Studio defaults to dark viewport-first theme
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> MeshCraftDarkScheme
        else -> MeshCraftLightScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = MeshCraftTypography,
        shapes = MeshCraftShapes,
        content = content
    )
}
