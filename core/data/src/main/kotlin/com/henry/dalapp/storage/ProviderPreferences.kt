package com.henry.dalapp.storage

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.ImageGenProviderProfile
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.agent.WebSearchProvider
import com.henry.dalapp.agent.WebSearchProviderProfile
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.IOException

/** Encrypted profiles own the shared fields of each provider, including the active one. */
internal class ProviderPreferences(
    private val encrypt: (String) -> String = SecretCipher::encrypt,
    private val decrypt: (String) -> String = SecretCipher::decrypt,
) {
    private val webProvider = stringPreferencesKey("web_search_provider")
    private val webProfiles = stringPreferencesKey("web_search_profiles")
    private val imageProvider = stringPreferencesKey("image_gen_provider")
    private val imageProfiles = stringPreferencesKey("image_gen_profiles")
    private val mainModel = stringPreferencesKey("image_gen_main_model")
    private val quality = stringPreferencesKey("image_gen_quality")
    private val steps = intPreferencesKey("image_gen_nai_steps")
    private val scale = doublePreferencesKey("image_gen_nai_scale")
    private val sampler = stringPreferencesKey("image_gen_nai_sampler")
    private val scheduler = stringPreferencesKey("image_gen_nai_scheduler")
    private val workflow = stringPreferencesKey("image_gen_comfly_workflow")
    private val nodeMap = stringPreferencesKey("image_gen_comfly_node_map")

    // Single-provider installs: import the active fields on read and retire them atomically on first edit.
    private val oldWebKey = stringPreferencesKey("web_search_api_key_enc")
    private val oldEndpoint = stringPreferencesKey("web_search_endpoint")
    private val oldCount = intPreferencesKey("web_search_max_results")
    private val oldImageKey = stringPreferencesKey("image_gen_api_key_enc")
    private val oldBaseUrl = stringPreferencesKey("image_gen_base_url")
    private val oldModel = stringPreferencesKey("image_gen_model")
    private val oldSize = stringPreferencesKey("image_gen_size")

    fun readWeb(p: Preferences): WebSearchConfig? = read {
        val active = p[webProvider]?.let(WebSearchProvider::valueOf) ?: WebSearchProvider.NONE
        val saved = p[webProfiles]?.let { decode<Map<WebSearchProvider, WebSearchProviderProfile>>(it) }
            ?: if (active == WebSearchProvider.NONE) emptyMap() else mapOf(active to WebSearchProviderProfile(
                apiKey = legacyKey(p[oldWebKey]), endpointOverride = p[oldEndpoint].orEmpty(),
                maxResults = p[oldCount] ?: WebSearchProviderProfile().maxResults,
            ))
        require(active == WebSearchProvider.NONE || active in saved)
        WebSearchConfig(profiles = saved).selectProvider(active)
    }

    fun readImage(p: Preferences): ImageGenConfig? = read {
        val defaults = ImageGenConfig()
        val active = p[imageProvider]?.let(ImageGenProvider::valueOf) ?: ImageGenProvider.NONE
        val saved = p[imageProfiles]?.let { decode<Map<ImageGenProvider, ImageGenProviderProfile>>(it) }
            ?: if (active == ImageGenProvider.NONE) emptyMap() else mapOf(active to ImageGenProviderProfile(
                baseUrl = p[oldBaseUrl].orEmpty(), apiKey = legacyKey(p[oldImageKey]),
                model = p[oldModel].orEmpty(), size = p[oldSize]?.takeIf(String::isNotBlank) ?: defaults.size,
            ))
        require(active == ImageGenProvider.NONE || active in saved)
        defaults.copy(
            profiles = saved,
            mainModel = p[mainModel]?.takeIf(String::isNotBlank) ?: defaults.mainModel,
            quality = p[quality]?.takeIf(String::isNotBlank) ?: defaults.quality,
            novelAiSteps = (p[steps] ?: defaults.novelAiSteps).coerceIn(1, 50),
            novelAiScale = (p[scale] ?: defaults.novelAiScale).coerceIn(0.0, 20.0),
            novelAiSampler = p[sampler]?.takeIf(String::isNotBlank) ?: defaults.novelAiSampler,
            novelAiScheduler = p[scheduler]?.takeIf(String::isNotBlank) ?: defaults.novelAiScheduler,
            comflyWorkflowJson = p[workflow].orEmpty(),
            comflyNodeMapJson = p[nodeMap]?.takeIf(String::isNotBlank) ?: defaults.comflyNodeMapJson,
        ).selectProvider(active)
    }

    fun writeChanges(p: MutablePreferences, current: AppSettings, next: AppSettings) {
        if (current.webSearch != next.webSearch) {
            if (current.webSearchUnavailable) throw ProviderSettingsUnavailable()
            val web = next.webSearch
            p[webProvider] = web.provider.name
            store(p, webProfiles, web.syncedProfiles())
            p.remove(oldWebKey)
            p.remove(oldEndpoint)
            p.remove(oldCount)
        }
        if (current.imageGen != next.imageGen) {
            if (current.imageGenUnavailable) throw ProviderSettingsUnavailable()
            val image = next.imageGen
            p[imageProvider] = image.provider.name
            store(p, imageProfiles, image.syncedProfiles())
            p.remove(oldImageKey)
            p.remove(oldBaseUrl)
            p.remove(oldModel)
            p.remove(oldSize)
            p[mainModel] = image.mainModel
            p[quality] = image.quality
            p[steps] = image.novelAiSteps.coerceIn(1, 50)
            p[scale] = image.novelAiScale.coerceIn(0.0, 20.0)
            p[sampler] = image.novelAiSampler
            p[scheduler] = image.novelAiScheduler
            p[workflow] = image.comflyWorkflowJson
            p[nodeMap] = image.comflyNodeMapJson
        }
    }

    private inline fun <reified K, reified V> store(p: MutablePreferences, key: Preferences.Key<String>, values: Map<K, V>) {
        if (values.isEmpty()) {
            p.remove(key)
            return
        }
        val json = AgentJson.encodeToString(values)
        val ciphertext = encrypt(json)
        if (ciphertext.isBlank() || ciphertext == json) throw IOException("未能加密渠道设置。")
        p[key] = ciphertext
    }

    private inline fun <reified T> decode(ciphertext: String): T {
        val json = decrypt(ciphertext)
        require(json.isNotBlank() && json != ciphertext)
        return AgentJson.decodeFromString<T>(json)
    }

    private fun legacyKey(raw: String?): String =
        if (raw.isNullOrEmpty()) "" else decrypt(raw).also { require(it.isNotEmpty()) }

    // null means unavailable, not an empty profile. Keep unrelated settings usable without rewriting this group.
    private inline fun <T> read(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

internal class ProviderSettingsUnavailable : IOException("未能读取已保存的渠道设置，原数据已保留。")
