package com.henry.dalapp.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.henry.dalapp.agent.ContextBudget
import com.henry.dalapp.agent.DeliverResponseConfig
import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.model.StaticPalette
import com.henry.dalapp.model.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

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
    val assistantName: String = ResidentProfile.DEFAULT_NAME,
    val webSearch: WebSearchConfig = WebSearchConfig(),
    val imageGen: ImageGenConfig = ImageGenConfig(),
    val deliverResponse: DeliverResponseConfig = DeliverResponseConfig(),
    val autoCompactPercent: Int = ContextBudget.DEFAULT_THRESHOLD,
    val ttsSpeechRate: Float = 1.0f,
    val compactionPresetId: String? = null,
    @Transient val webSearchUnavailable: Boolean = false,
    @Transient val imageGenUnavailable: Boolean = false,
    val userProfile: String = "",
    val assistantIdentity: String = "",
)

val AppSettings.residentProfile: ResidentProfile
    get() = ResidentProfile(name = assistantName, identity = assistantIdentity, soul = personaPrompt, user = userProfile)

class AppPreferencesStore internal constructor(
    private val store: DataStore<Preferences>,
    private val providers: ProviderPreferences,
) {
    constructor(context: Context) : this(context.dalappPrefs, ProviderPreferences())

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
        val USER_PROFILE = stringPreferencesKey("user_profile")
        val ASSISTANT_IDENTITY = stringPreferencesKey("assistant_identity")
        val COMPACT_PERCENT = intPreferencesKey("auto_compact_percent")
        val TTS_SPEECH_RATE = floatPreferencesKey("tts_speech_rate")
        val COMPACTION_PRESET_ID = stringPreferencesKey("compaction_preset_id")
        val DELIVER_RESPONSE_ENABLED = booleanPreferencesKey("deliver_response_enabled")
        val DELIVER_RESPONSE_REQUIREMENTS = stringPreferencesKey("deliver_response_requirements")
    }

    private fun readResidentProfile(p: Preferences): ResidentProfile = ResidentProfile(
        name = p[Keys.ASSISTANT_NAME]?.takeIf { it.isNotBlank() } ?: ResidentProfile.DEFAULT_NAME,
        identity = p[Keys.ASSISTANT_IDENTITY].orEmpty(),
        soul = p[Keys.PERSONA_PROMPT].orEmpty(),
        user = p[Keys.USER_PROFILE].orEmpty(),
    )

    private fun writeResidentProfile(p: MutablePreferences, profile: ResidentProfile) {
        p[Keys.ASSISTANT_NAME] = profile.name
        p[Keys.ASSISTANT_IDENTITY] = profile.identity
        p[Keys.PERSONA_PROMPT] = profile.soul
        p[Keys.USER_PROFILE] = profile.user
    }

    val residentProfiles: Flow<ResidentProfile> = store.data.map(::readResidentProfile).distinctUntilChanged()

    suspend fun replaceResidentProfile(expected: ResidentProfile, replacement: ResidentProfile): Boolean {
        var replaced = false
        store.edit { p ->
            if (readResidentProfile(p) == expected) {
                writeResidentProfile(p, replacement.normalized())
                replaced = true
            }
        }
        return replaced
    }

    private fun decode(p: Preferences): AppSettings {
        val web = providers.readWeb(p)
        val image = providers.readImage(p)
        val profile = readResidentProfile(p)
        return AppSettings(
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
            personaPrompt = profile.soul,
            assistantName = profile.name,
            userProfile = profile.user,
            assistantIdentity = profile.identity,
            webSearch = web ?: WebSearchConfig(),
            imageGen = image ?: ImageGenConfig(),
            webSearchUnavailable = web == null,
            imageGenUnavailable = image == null,
            deliverResponse = DeliverResponseConfig(
                enabled = p[Keys.DELIVER_RESPONSE_ENABLED] ?: false,
                workRequirements = p[Keys.DELIVER_RESPONSE_REQUIREMENTS],
            ),
            autoCompactPercent = ContextBudget.validThreshold(p[Keys.COMPACT_PERCENT] ?: ContextBudget.DEFAULT_THRESHOLD),
            ttsSpeechRate = (p[Keys.TTS_SPEECH_RATE] ?: 1.0f).coerceIn(0.6f, 2.0f),
            compactionPresetId = p[Keys.COMPACTION_PRESET_ID],
        )
    }

    private val reload = MutableStateFlow(0)
    val settings: Flow<AppSettings> = store.data.combine(reload) { p, _ -> decode(p) }.flowOn(Dispatchers.IO)

    fun retryProviderSettings() = reload.update { it + 1 }

    /** Backups and rollback require a complete snapshot, never a placeholder for unreadable credentials. */
    suspend fun current(): AppSettings = settings.first().also {
        if (it.webSearchUnavailable || it.imageGenUnavailable) throw ProviderSettingsUnavailable()
    }

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        store.edit { p ->
            val current = decode(p)
            val next = transform(current)
            providers.writeChanges(p, current, next)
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
            writeResidentProfile(p, next.residentProfile)
            p[Keys.COMPACT_PERCENT] = ContextBudget.validThreshold(next.autoCompactPercent)
            if (next.compactionPresetId == null) p.remove(Keys.COMPACTION_PRESET_ID)
            else p[Keys.COMPACTION_PRESET_ID] = next.compactionPresetId
            p[Keys.TTS_SPEECH_RATE] = next.ttsSpeechRate.coerceIn(0.6f, 2.0f)
            p[Keys.DELIVER_RESPONSE_ENABLED] = next.deliverResponse.enabled
            val requirements = next.deliverResponse.workRequirements
            if (requirements == null) p.remove(Keys.DELIVER_RESPONSE_REQUIREMENTS)
            else p[Keys.DELIVER_RESPONSE_REQUIREMENTS] = requirements
        }
    }
}
