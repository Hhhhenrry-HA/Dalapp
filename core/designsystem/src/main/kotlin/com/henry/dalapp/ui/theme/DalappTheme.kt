package com.henry.dalapp.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.henry.dalapp.model.StaticPalette
import com.henry.dalapp.model.ThemeMode

private fun staticLightScheme(palette: StaticPalette): ColorScheme = when (palette) {
    StaticPalette.SLATE_BLUE -> lightColorScheme(
        primary = Color(0xFF285EA8),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFD8E6FF),
        onPrimaryContainer = Color(0xFF0A244D),
        secondary = Color(0xFF535F70),
        secondaryContainer = Color(0xFFD9E3F3),
        surface = Color(0xFFF9FAFD),
        surfaceContainerLowest = Color.White,
        surfaceContainerLow = Color(0xFFF3F5FA),
        surfaceContainer = Color(0xFFEDF0F7),
        surfaceContainerHigh = Color(0xFFE7EBF3),
        background = Color(0xFFF9FAFD),
    )

    StaticPalette.WARM_AMBER -> lightColorScheme(
        primary = Color(0xFF8B5A1B),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFFFE0B5),
        onPrimaryContainer = Color(0xFF311B00),
        secondary = Color(0xFF705C44),
        secondaryContainer = Color(0xFFF8E0C4),
        surface = Color(0xFFFDF9F4),
        surfaceContainerLowest = Color.White,
        surfaceContainerLow = Color(0xFFF7F2EA),
        surfaceContainer = Color(0xFFF1EAE0),
        surfaceContainerHigh = Color(0xFFEBE3D7),
        background = Color(0xFFFDF9F4),
    )

    StaticPalette.FOREST_SAGE -> lightColorScheme(
        primary = Color(0xFF236A4C),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFC4EED7),
        onPrimaryContainer = Color(0xFF06291A),
        secondary = Color(0xFF4D6357),
        secondaryContainer = Color(0xFFD2E8DA),
        surface = Color(0xFFF7FBF8),
        surfaceContainerLowest = Color.White,
        surfaceContainerLow = Color(0xFFF0F6F2),
        surfaceContainer = Color(0xFFE9F0EC),
        surfaceContainerHigh = Color(0xFFE3EBE6),
        background = Color(0xFFF7FBF8),
    )

    StaticPalette.ROSE_QUARTZ -> lightColorScheme(
        primary = Color(0xFF93435E),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFFFD9E3),
        onPrimaryContainer = Color(0xFF3C0A1E),
        secondary = Color(0xFF735760),
        secondaryContainer = Color(0xFFFEDAE4),
        surface = Color(0xFFFDF8F9),
        surfaceContainerLowest = Color.White,
        surfaceContainerLow = Color(0xFFF7F0F2),
        surfaceContainer = Color(0xFFF1E9EC),
        surfaceContainerHigh = Color(0xFFEBE2E5),
        background = Color(0xFFFDF8F9),
    )
}

private fun staticDarkScheme(palette: StaticPalette): ColorScheme = when (palette) {
    StaticPalette.SLATE_BLUE -> darkColorScheme(
        primary = Color(0xFF9BC4FF),
        onPrimary = Color(0xFF0A2A56),
        primaryContainer = Color(0xFF1A437E),
        onPrimaryContainer = Color(0xFFD8E6FF),
        surface = Color(0xFF111318),
        surfaceContainerLow = Color(0xFF181B22),
        surfaceContainer = Color(0xFF1E222B),
        surfaceContainerHigh = Color(0xFF262B36),
        background = Color(0xFF111318),
    )

    StaticPalette.WARM_AMBER -> darkColorScheme(
        primary = Color(0xFFF4BF75),
        onPrimary = Color(0xFF472A00),
        primaryContainer = Color(0xFF68410C),
        onPrimaryContainer = Color(0xFFFFE0B5),
        surface = Color(0xFF15120F),
        surfaceContainerLow = Color(0xFF1D1915),
        surfaceContainer = Color(0xFF24201B),
        surfaceContainerHigh = Color(0xFF2D2822),
        background = Color(0xFF15120F),
    )

    StaticPalette.FOREST_SAGE -> darkColorScheme(
        primary = Color(0xFF95D8B7),
        onPrimary = Color(0xFF003824),
        primaryContainer = Color(0xFF115138),
        onPrimaryContainer = Color(0xFFC4EED7),
        surface = Color(0xFF101512),
        surfaceContainerLow = Color(0xFF171D19),
        surfaceContainer = Color(0xFF1D2420),
        surfaceContainerHigh = Color(0xFF252D28),
        background = Color(0xFF101512),
    )

    StaticPalette.ROSE_QUARTZ -> darkColorScheme(
        primary = Color(0xFFFFB1C7),
        onPrimary = Color(0xFF56172F),
        primaryContainer = Color(0xFF742C46),
        onPrimaryContainer = Color(0xFFFFD9E3),
        surface = Color(0xFF161113),
        surfaceContainerLow = Color(0xFF1E181A),
        surfaceContainer = Color(0xFF261F22),
        surfaceContainerHigh = Color(0xFF30272B),
        background = Color(0xFF161113),
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DalappTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    dynamicColor: Boolean = true,
    amoledDark: Boolean = false,
    staticPalette: StaticPalette = StaticPalette.SLATE_BLUE,
    fontScale: Float = 1f,
    content: @Composable () -> Unit,
) {
    val isDark = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val context = LocalContext.current
    val baseScheme = if (dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        if (isDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        if (isDark) staticDarkScheme(staticPalette) else staticLightScheme(staticPalette)
    }
    val colorScheme = if (isDark && amoledDark) {
        baseScheme.copy(
            background = Color.Black,
            surface = Color.Black,
            surfaceContainerLowest = Color.Black,
            surfaceContainerLow = Color(0xFF0C0C0E),
            surfaceContainer = Color(0xFF141418),
        )
    } else {
        baseScheme
    }

    val currentDensity = LocalDensity.current
    val themedDensity = if (fontScale == 1f) currentDensity else Density(
        density = currentDensity.density,
        fontScale = currentDensity.fontScale * fontScale,
    )
    CompositionLocalProvider(LocalDensity provides themedDensity) {
        MaterialExpressiveTheme(
            colorScheme = colorScheme,
            motionScheme = MotionScheme.expressive(),
            content = content,
        )
    }
}
