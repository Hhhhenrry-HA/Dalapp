package com.henry.dalapp.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/** 代码块词法着色与改动对照底色，深浅各一套，由 [DalappTheme] 按当前明暗提供。 */
@Immutable
data class CodeColors(
    val keyword: Color,
    val string: Color,
    val comment: Color,
    val number: Color,
    val removedLine: Color,
    val addedLine: Color,
)

internal val LightCodeColors = CodeColors(
    keyword = Color(0xFF6A3FD6),
    string = Color(0xFF2E6B32),
    comment = Color(0xFF6E665C),
    number = Color(0xFFB23A12),
    removedLine = Color(0xFFFBE3DE),
    addedLine = Color(0xFFDDF0DA),
)

internal val DarkCodeColors = CodeColors(
    keyword = Color(0xFFB9A6F0),
    string = Color(0xFF9CCB98),
    comment = Color(0xFFA39B90),
    number = Color(0xFFE7A98A),
    removedLine = Color(0xFF4A2620),
    addedLine = Color(0xFF233B24),
)

val LocalCodeColors = staticCompositionLocalOf<CodeColors> { error("CodeColors are provided by DalappTheme") }
