package com.henry.dalapp.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.henry.dalapp.model.AppearanceDefaults
import com.henry.dalapp.model.StaticPalette
import com.henry.dalapp.model.ThemeMode

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DalappTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    dynamicColor: Boolean = AppearanceDefaults.DYNAMIC_COLOR,
    amoledDark: Boolean = AppearanceDefaults.AMOLED_DARK,
    staticPalette: StaticPalette = AppearanceDefaults.PALETTE,
    fontScale: Float = 1f,
    content: @Composable () -> Unit,
) {
    val isDark = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> if (!isDark) dynamicLightColorScheme(context)
            // 壁纸取色的容器层已带壁纸色相，纯黑只替换底色。
            else dynamicDarkColorScheme(context).let { if (!amoledDark) it else it.copy(
                background = Color.Black, surface = Color.Black, surfaceDim = Color.Black, surfaceContainerLowest = Color.Black,
            ) }
        !isDark -> staticLightScheme(staticPalette)
        amoledDark -> staticAmoledScheme(staticPalette)
        else -> staticDarkScheme(staticPalette)
    }

    val currentDensity = LocalDensity.current
    val themedDensity = if (fontScale == 1f) currentDensity else Density(
        density = currentDensity.density,
        fontScale = currentDensity.fontScale * fontScale,
    )
    CompositionLocalProvider(LocalDensity provides themedDensity, LocalCodeColors provides if (isDark) DarkCodeColors else LightCodeColors) {
        MaterialExpressiveTheme(
            colorScheme = colorScheme,
            motionScheme = MotionScheme.expressive(),
            content = content,
        )
    }
}
