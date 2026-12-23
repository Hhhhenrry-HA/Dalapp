package com.henry.dalapp.model

import kotlinx.serialization.Serializable

/** 外观偏好。放在 core:model，设计系统和数据层都能用，二者互不依赖。 */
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

/** 外观偏好的默认值，设置存储、一次性升级和主题入口共用这一处。 */
object AppearanceDefaults {
    const val DYNAMIC_COLOR = false
    const val AMOLED_DARK = false
    val PALETTE = StaticPalette.SLATE_BLUE
}
