package com.henry.dalapp.storage

import com.henry.dalapp.model.AppearanceDefaults
import com.henry.dalapp.model.StaticPalette
import com.henry.dalapp.model.ThemeMode
import kotlinx.serialization.Serializable

/** Display-only values consumed by the original Android appearance page. */
@Serializable
data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = AppearanceDefaults.DYNAMIC_COLOR,
    val amoledDark: Boolean = AppearanceDefaults.AMOLED_DARK,
    val staticPalette: StaticPalette = AppearanceDefaults.PALETTE,
    val fontScale: Float = 1f,
    val hapticFeedback: Boolean = true,
)
