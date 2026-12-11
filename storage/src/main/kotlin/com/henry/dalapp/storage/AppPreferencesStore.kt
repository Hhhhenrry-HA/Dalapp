package com.henry.dalapp.storage

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dalappPrefs by preferencesDataStore(name = "dalapp_preferences")

enum class ThemeMode(val labelZh: String) {
    SYSTEM("跟随系统"),
    LIGHT("浅色"),
    DARK("深色"),
}

enum class StaticPalette(val labelZh: String) {
    SLATE_BLUE("晨雾蓝"),
    WARM_AMBER("暖砂金"),
    FOREST_SAGE("松石绿"),
    ROSE_QUARTZ("暮玫瑰"),
}

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val amoledDark: Boolean = false,
    val staticPalette: StaticPalette = StaticPalette.SLATE_BLUE,
    val fontScale: Float = 1.0f,
    val sendOnEnter: Boolean = false,
    val autoScroll: Boolean = true,
    val hapticFeedback: Boolean = true,
    val defaultPresetId: String? = null,
    val lastConversationId: String? = null,
    val activeEnvironmentId: String? = null,
    val personaPrompt: String = "",
    val assistantName: String = "Dalapp",
)

class AppPreferencesStore(private val context: Context) {

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val AMOLED_DARK = booleanPreferencesKey("amoled_dark")
        val STATIC_PALETTE = stringPreferencesKey("static_palette")
        val FONT_SCALE = floatPreferencesKey("font_scale")
        val SEND_ON_ENTER = booleanPreferencesKey("send_on_enter")
        val AUTO_SCROLL = booleanPreferencesKey("auto_scroll")
        val HAPTIC_FEEDBACK = booleanPreferencesKey("haptic_feedback")
        val DEFAULT_PRESET_ID = stringPreferencesKey("default_preset_id")
        val LAST_CONVERSATION_ID = stringPreferencesKey("last_conversation_id")
        val ACTIVE_ENVIRONMENT_ID = stringPreferencesKey("active_environment_id")
        val PERSONA_PROMPT = stringPreferencesKey("persona_prompt")
        val ASSISTANT_NAME = stringPreferencesKey("assistant_name")
    }

    val settings: Flow<AppSettings> = context.dalappPrefs.data.map { p ->
        AppSettings(
            themeMode = p[Keys.THEME_MODE]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.SYSTEM,
            dynamicColor = p[Keys.DYNAMIC_COLOR] ?: true,
            amoledDark = p[Keys.AMOLED_DARK] ?: false,
            staticPalette = p[Keys.STATIC_PALETTE]?.let { runCatching { StaticPalette.valueOf(it) }.getOrNull() } ?: StaticPalette.SLATE_BLUE,
            fontScale = (p[Keys.FONT_SCALE] ?: 1.0f).coerceIn(0.85f, 1.3f),
            sendOnEnter = p[Keys.SEND_ON_ENTER] ?: false,
            autoScroll = p[Keys.AUTO_SCROLL] ?: true,
            hapticFeedback = p[Keys.HAPTIC_FEEDBACK] ?: true,
            defaultPresetId = p[Keys.DEFAULT_PRESET_ID],
            lastConversationId = p[Keys.LAST_CONVERSATION_ID],
            activeEnvironmentId = p[Keys.ACTIVE_ENVIRONMENT_ID],
            personaPrompt = p[Keys.PERSONA_PROMPT] ?: "",
            assistantName = p[Keys.ASSISTANT_NAME]?.takeIf { it.isNotBlank() } ?: "Dalapp",
        )
    }

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.dalappPrefs.edit { p ->
            val current = AppSettings(
                themeMode = p[Keys.THEME_MODE]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.SYSTEM,
                dynamicColor = p[Keys.DYNAMIC_COLOR] ?: true,
                amoledDark = p[Keys.AMOLED_DARK] ?: false,
                staticPalette = p[Keys.STATIC_PALETTE]?.let { runCatching { StaticPalette.valueOf(it) }.getOrNull() } ?: StaticPalette.SLATE_BLUE,
                fontScale = (p[Keys.FONT_SCALE] ?: 1.0f).coerceIn(0.85f, 1.3f),
                sendOnEnter = p[Keys.SEND_ON_ENTER] ?: false,
                autoScroll = p[Keys.AUTO_SCROLL] ?: true,
                hapticFeedback = p[Keys.HAPTIC_FEEDBACK] ?: true,
                defaultPresetId = p[Keys.DEFAULT_PRESET_ID],
                lastConversationId = p[Keys.LAST_CONVERSATION_ID],
                activeEnvironmentId = p[Keys.ACTIVE_ENVIRONMENT_ID],
                personaPrompt = p[Keys.PERSONA_PROMPT] ?: "",
                assistantName = p[Keys.ASSISTANT_NAME]?.takeIf { it.isNotBlank() } ?: "Dalapp",
            )
            val next = transform(current)
            p[Keys.THEME_MODE] = next.themeMode.name
            p[Keys.DYNAMIC_COLOR] = next.dynamicColor
            p[Keys.AMOLED_DARK] = next.amoledDark
            p[Keys.STATIC_PALETTE] = next.staticPalette.name
            p[Keys.FONT_SCALE] = next.fontScale.coerceIn(0.85f, 1.3f)
            p[Keys.SEND_ON_ENTER] = next.sendOnEnter
            p[Keys.AUTO_SCROLL] = next.autoScroll
            p[Keys.HAPTIC_FEEDBACK] = next.hapticFeedback
            if (next.defaultPresetId != null) p[Keys.DEFAULT_PRESET_ID] = next.defaultPresetId else p.remove(Keys.DEFAULT_PRESET_ID)
            if (next.lastConversationId != null) p[Keys.LAST_CONVERSATION_ID] = next.lastConversationId else p.remove(Keys.LAST_CONVERSATION_ID)
            if (next.activeEnvironmentId != null) p[Keys.ACTIVE_ENVIRONMENT_ID] = next.activeEnvironmentId else p.remove(Keys.ACTIVE_ENVIRONMENT_ID)
            p[Keys.PERSONA_PROMPT] = next.personaPrompt
            p[Keys.ASSISTANT_NAME] = next.assistantName
        }
    }
}
