package com.henry.dalapp.storage

import android.content.Context
import androidx.datastore.core.DataMigration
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
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.model.AppearanceDefaults
import com.henry.dalapp.model.StaticPalette
import com.henry.dalapp.model.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json

private val Context.dalappPrefs by preferencesDataStore(
    name = "dalapp_preferences",
    produceMigrations = { listOf(WarmThemeUpgrade) },
)

private val PREFERENCES_VERSION = intPreferencesKey("preferences_version")
private const val WARM_THEME_VERSION = 1

/**
 * 兼容对象：v0.0.25 及更早写入的偏好（无版本号，壁纸取色默认开启）。DataStore 在首次读取前执行一次，
 * 关闭壁纸取色并回到默认色板，写入版本号后不再运行；之后用户可再手动开启。
 * 退出条件：不再支持从 v0.0.25 及更早版本直接升级时，与版本号判断一起删除。
 */
internal object WarmThemeUpgrade : DataMigration<Preferences> {
    private val dynamicColor = booleanPreferencesKey("dynamic_color")
    private val staticPalette = stringPreferencesKey("static_palette")

    override suspend fun shouldMigrate(currentData: Preferences) =
        (currentData[PREFERENCES_VERSION] ?: 0) < WARM_THEME_VERSION

    override suspend fun migrate(currentData: Preferences): Preferences = currentData.toMutablePreferences().apply {
        remove(dynamicColor)
        remove(staticPalette)
        this[PREFERENCES_VERSION] = WARM_THEME_VERSION
    }.toPreferences()

    override suspend fun cleanUp() = Unit
}

@Serializable
data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = AppearanceDefaults.DYNAMIC_COLOR,
    val amoledDark: Boolean = AppearanceDefaults.AMOLED_DARK,
    val staticPalette: StaticPalette = AppearanceDefaults.PALETTE,
    val fontScale: Float = 1.0f,
    val sendOnEnter: Boolean = false,
    val hapticFeedback: Boolean = true,
    val defaultPresetId: String? = null,
    val lastConversationId: String? = null,
    val webSearch: WebSearchConfig = WebSearchConfig(),
    val imageGen: ImageGenConfig = ImageGenConfig(),
    val deliverResponse: DeliverResponseConfig = DeliverResponseConfig(),
    val autoCompactPercent: Int = ContextBudget.DEFAULT_THRESHOLD,
    val ttsSpeechRate: Float = 1.0f,
    val compactionPresetId: String? = null,
    @Transient val webSearchUnavailable: Boolean = false,
    @Transient val imageGenUnavailable: Boolean = false,
    @Transient val assistantSidebarOrder: List<String>? = null,
)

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
        val HAPTIC_FEEDBACK = booleanPreferencesKey("haptic_feedback")
        val DEFAULT_PRESET_ID = stringPreferencesKey("default_preset_id")
        val LAST_CONVERSATION_ID = stringPreferencesKey("last_conversation_id")
        val ASSISTANT_SIDEBAR_ORDER = stringPreferencesKey("assistant_sidebar_order")
        val COMPACT_PERCENT = intPreferencesKey("auto_compact_percent")
        val TTS_SPEECH_RATE = floatPreferencesKey("tts_speech_rate")
        val COMPACTION_PRESET_ID = stringPreferencesKey("compaction_preset_id")
        val DELIVER_RESPONSE_ENABLED = booleanPreferencesKey("deliver_response_enabled")
        val DELIVER_RESPONSE_REQUIREMENTS = stringPreferencesKey("deliver_response_requirements")
    }

    private fun decode(p: Preferences): AppSettings {
        val web = providers.readWeb(p)
        val image = providers.readImage(p)
        return AppSettings(
            themeMode = p[Keys.THEME_MODE]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.SYSTEM,
            dynamicColor = p[Keys.DYNAMIC_COLOR] ?: AppearanceDefaults.DYNAMIC_COLOR,
            amoledDark = p[Keys.AMOLED_DARK] ?: AppearanceDefaults.AMOLED_DARK,
            staticPalette = p[Keys.STATIC_PALETTE]?.let { runCatching { StaticPalette.valueOf(it) }.getOrNull() } ?: AppearanceDefaults.PALETTE,
            fontScale = (p[Keys.FONT_SCALE] ?: 1.0f).coerceIn(0.85f, 1.3f),
            sendOnEnter = p[Keys.SEND_ON_ENTER] ?: false,
            hapticFeedback = p[Keys.HAPTIC_FEEDBACK] ?: true,
            defaultPresetId = p[Keys.DEFAULT_PRESET_ID],
            lastConversationId = p[Keys.LAST_CONVERSATION_ID],
            assistantSidebarOrder = sidebarOrder(p),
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

    private fun sidebarOrder(p: Preferences): List<String>? =
        p[Keys.ASSISTANT_SIDEBAR_ORDER]?.let { Json.decodeFromString<List<String>>(it) }

    private fun MutablePreferences.saveSidebarOrder(order: List<String>?) {
        if (order == null) remove(Keys.ASSISTANT_SIDEBAR_ORDER)
        else this[Keys.ASSISTANT_SIDEBAR_ORDER] = Json.encodeToString(order)
    }

    internal suspend fun updateAssistantSidebarOrder(transform: (List<String>?) -> List<String>) {
        store.edit { p ->
            val previous = sidebarOrder(p)
            val next = transform(previous)
            if (next != previous) p.saveSidebarOrder(next)
        }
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
            p[Keys.HAPTIC_FEEDBACK] = next.hapticFeedback
            if (next.defaultPresetId != null) p[Keys.DEFAULT_PRESET_ID] = next.defaultPresetId else p.remove(Keys.DEFAULT_PRESET_ID)
            if (next.lastConversationId != null) p[Keys.LAST_CONVERSATION_ID] = next.lastConversationId else p.remove(Keys.LAST_CONVERSATION_ID)
            if (next.assistantSidebarOrder != current.assistantSidebarOrder) p.saveSidebarOrder(next.assistantSidebarOrder)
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
