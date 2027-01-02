package com.henry.dalapp.model

import kotlinx.serialization.Serializable

/** Android themes and the appearance picker use the same choices. */
@Serializable
enum class ThemeMode(val labelZh: String) {
    SYSTEM("跟随系统"),
    LIGHT("浅色"),
    DARK("深色"),
}

@Serializable
enum class StaticPalette(val labelZh: String) {
    SLATE_BLUE("晨雾蓝"),
    WARM_AMBER("暖砂金"),
    FOREST_SAGE("松石绿"),
    ROSE_QUARTZ("暮玫瑰"),
}

/** Defaults displayed before the user selects a theme. */
object AppearanceDefaults {
    const val DYNAMIC_COLOR = false
    const val AMOLED_DARK = false
    val PALETTE = StaticPalette.SLATE_BLUE
}
