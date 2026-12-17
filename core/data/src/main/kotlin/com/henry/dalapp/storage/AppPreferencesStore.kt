package com.henry.dalapp.storage

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.henry.dalapp.agent.DEFAULT_COMFLY_NODE_MAP
import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.agent.WebSearchProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import com.henry.dalapp.model.StaticPalette
import com.henry.dalapp.model.ThemeMode
import kotlinx.serialization.Serializable

private val Context.dalappPrefs by preferencesDataStore(name = "dalapp_preferences")

@Serializable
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
    val webSearch: WebSearchConfig = WebSearchConfig(),
    val imageGen: ImageGenConfig = ImageGenConfig(),
    val autoCompactPercent: Int = com.henry.dalapp.agent.ContextBudget.DEFAULT_THRESHOLD,
    val ttsSpeechRate: Float = 1.0f,
    val compactionPresetId: String? = null,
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
        val WEB_SEARCH_PROVIDER = stringPreferencesKey("web_search_provider")
        val WEB_SEARCH_API_KEY = stringPreferencesKey("web_search_api_key_enc")
        val WEB_SEARCH_ENDPOINT = stringPreferencesKey("web_search_endpoint")
        val WEB_SEARCH_MAX_RESULTS = intPreferencesKey("web_search_max_results")
        val IMAGE_GEN_PROVIDER = stringPreferencesKey("image_gen_provider")
        val IMAGE_GEN_BASE_URL = stringPreferencesKey("image_gen_base_url")
        val IMAGE_GEN_API_KEY = stringPreferencesKey("image_gen_api_key_enc")
        val IMAGE_GEN_MODEL = stringPreferencesKey("image_gen_model")
        val IMAGE_GEN_MAIN_MODEL = stringPreferencesKey("image_gen_main_model")
        val IMAGE_GEN_SIZE = stringPreferencesKey("image_gen_size")
        val IMAGE_GEN_QUALITY = stringPreferencesKey("image_gen_quality")
        val IMAGE_GEN_NAI_STEPS = intPreferencesKey("image_gen_nai_steps")
        val IMAGE_GEN_NAI_SCALE = doublePreferencesKey("image_gen_nai_scale")
        val IMAGE_GEN_NAI_SAMPLER = stringPreferencesKey("image_gen_nai_sampler")
        val IMAGE_GEN_NAI_SCHEDULER = stringPreferencesKey("image_gen_nai_scheduler")
        val IMAGE_GEN_COMFLY_WORKFLOW = stringPreferencesKey("image_gen_comfly_workflow")
        val IMAGE_GEN_COMFLY_NODE_MAP = stringPreferencesKey("image_gen_comfly_node_map")
        val COMPACT_PERCENT = intPreferencesKey("auto_compact_percent")
        val COMPACTION_PRESET_ID = stringPreferencesKey("compaction_preset_id")
        val TTS_SPEECH_RATE = floatPreferencesKey("tts_speech_rate")
    }

    private fun decode(p: androidx.datastore.preferences.core.Preferences): AppSettings = AppSettings(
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
        webSearch = WebSearchConfig(
            provider = p[Keys.WEB_SEARCH_PROVIDER]?.let { runCatching { WebSearchProvider.valueOf(it) }.getOrNull() } ?: WebSearchProvider.NONE,
            apiKey = SecretCipher.decrypt(p[Keys.WEB_SEARCH_API_KEY].orEmpty()),
            endpointOverride = p[Keys.WEB_SEARCH_ENDPOINT].orEmpty(),
            maxResults = (p[Keys.WEB_SEARCH_MAX_RESULTS] ?: 5).coerceIn(1, 10),
        ),
        imageGen = ImageGenConfig(
            provider = p[Keys.IMAGE_GEN_PROVIDER]?.let { runCatching { ImageGenProvider.valueOf(it) }.getOrNull() } ?: ImageGenProvider.NONE,
            baseUrl = p[Keys.IMAGE_GEN_BASE_URL].orEmpty(),
            apiKey = SecretCipher.decrypt(p[Keys.IMAGE_GEN_API_KEY].orEmpty()),
            model = p[Keys.IMAGE_GEN_MODEL].orEmpty(),
            mainModel = p[Keys.IMAGE_GEN_MAIN_MODEL]?.takeIf { it.isNotBlank() } ?: "gpt-6-luna",
            size = p[Keys.IMAGE_GEN_SIZE]?.takeIf { it.isNotBlank() } ?: "1024x1024",
            quality = p[Keys.IMAGE_GEN_QUALITY]?.takeIf { it.isNotBlank() } ?: "high",
            novelAiSteps = (p[Keys.IMAGE_GEN_NAI_STEPS] ?: 28).coerceIn(1, 50),
            novelAiScale = (p[Keys.IMAGE_GEN_NAI_SCALE] ?: 6.0).coerceIn(0.0, 20.0),
            novelAiSampler = p[Keys.IMAGE_GEN_NAI_SAMPLER]?.takeIf { it.isNotBlank() } ?: "k_euler_ancestral",
            novelAiScheduler = p[Keys.IMAGE_GEN_NAI_SCHEDULER]?.takeIf { it.isNotBlank() } ?: "karras",
            comflyWorkflowJson = p[Keys.IMAGE_GEN_COMFLY_WORKFLOW].orEmpty(),
            comflyNodeMapJson = p[Keys.IMAGE_GEN_COMFLY_NODE_MAP]?.takeIf { it.isNotBlank() } ?: DEFAULT_COMFLY_NODE_MAP,
        ),
        autoCompactPercent = com.henry.dalapp.agent.ContextBudget.run { validThreshold(p[Keys.COMPACT_PERCENT] ?: DEFAULT_THRESHOLD) },
        ttsSpeechRate = (p[Keys.TTS_SPEECH_RATE] ?: 1.0f).coerceIn(0.6f, 2.0f),
        compactionPresetId = p[Keys.COMPACTION_PRESET_ID],
    )

    val settings: Flow<AppSettings> = context.dalappPrefs.data.map(::decode)

    suspend fun current(): AppSettings = settings.first()

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.dalappPrefs.edit { p ->
            val current = decode(p)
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
            p[Keys.WEB_SEARCH_PROVIDER] = next.webSearch.provider.name
            p[Keys.WEB_SEARCH_API_KEY] = SecretCipher.encrypt(next.webSearch.apiKey)
            p[Keys.WEB_SEARCH_ENDPOINT] = next.webSearch.endpointOverride
            p[Keys.WEB_SEARCH_MAX_RESULTS] = next.webSearch.maxResults.coerceIn(1, 10)
            p[Keys.IMAGE_GEN_PROVIDER] = next.imageGen.provider.name
            p[Keys.IMAGE_GEN_BASE_URL] = next.imageGen.baseUrl
            p[Keys.IMAGE_GEN_API_KEY] = SecretCipher.encrypt(next.imageGen.apiKey)
            p[Keys.IMAGE_GEN_MODEL] = next.imageGen.model
            p[Keys.IMAGE_GEN_MAIN_MODEL] = next.imageGen.mainModel
            p[Keys.IMAGE_GEN_SIZE] = next.imageGen.size
            p[Keys.IMAGE_GEN_QUALITY] = next.imageGen.quality
            p[Keys.IMAGE_GEN_NAI_STEPS] = next.imageGen.novelAiSteps.coerceIn(1, 50)
            p[Keys.IMAGE_GEN_NAI_SCALE] = next.imageGen.novelAiScale.coerceIn(0.0, 20.0)
            p[Keys.IMAGE_GEN_NAI_SAMPLER] = next.imageGen.novelAiSampler
            p[Keys.IMAGE_GEN_NAI_SCHEDULER] = next.imageGen.novelAiScheduler
            p[Keys.IMAGE_GEN_COMFLY_WORKFLOW] = next.imageGen.comflyWorkflowJson
            p[Keys.IMAGE_GEN_COMFLY_NODE_MAP] = next.imageGen.comflyNodeMapJson
            p[Keys.COMPACT_PERCENT] = com.henry.dalapp.agent.ContextBudget.validThreshold(next.autoCompactPercent)
            if (next.compactionPresetId == null) p.remove(Keys.COMPACTION_PRESET_ID)
            else p[Keys.COMPACTION_PRESET_ID] = next.compactionPresetId
            p[Keys.TTS_SPEECH_RATE] = next.ttsSpeechRate.coerceIn(0.6f, 2.0f)
        }
    }
}
