package com.henry.dalapp.host

import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.WebSearchProvider
import kotlinx.serialization.Serializable

/** Separately revocable grants. Wire IDs are also the persisted sharing item IDs. */
@Serializable
enum class HostServiceKind(val wireId: String) {
    SPEECH("speech"), IMAGE("image"), SEARCH("search"), WEB("web");

    /** Select only the current backend without exposing saved fallback profiles. */
    fun project(source: HostService): HostService? = when (this) {
        SPEECH -> source.speech?.takeIf {
            it.canGenerateVoice
        }?.let { HostService(speech = it) }
        IMAGE -> source.image?.activeHostBackend()?.let { HostService(image = it) }
        SEARCH -> source.search?.takeIf { it.provider != WebSearchProvider.NONE && it.apiKey.isNotBlank() }
            ?.let { HostService(search = it.copy(profiles = emptyMap())) }
        WEB -> HostService(web = true).takeIf { source.web }
    }

    companion object {
        fun fromWireId(id: String) = entries.firstOrNull { it.wireId == id }
    }
}

private fun ImageGenConfig.activeHostBackend(): ImageGenConfig? {
    if (provider == ImageGenProvider.NONE ||
        (provider == ImageGenProvider.COMFLY && (baseUrl.isBlank() || comflyWorkflowJson.isBlank())) ||
        (provider in setOf(ImageGenProvider.GPT_RESPONSES, ImageGenProvider.GEMINI, ImageGenProvider.NOVELAI) && apiKey.isBlank())
    ) return null
    val defaults = ImageGenConfig()
    return copy(
        profiles = emptyMap(),
        mainModel = if (provider == ImageGenProvider.GPT_RESPONSES) mainModel else defaults.mainModel,
        novelAiSteps = if (provider == ImageGenProvider.NOVELAI) novelAiSteps else defaults.novelAiSteps,
        novelAiScale = if (provider == ImageGenProvider.NOVELAI) novelAiScale else defaults.novelAiScale,
        novelAiSampler = if (provider == ImageGenProvider.NOVELAI) novelAiSampler else defaults.novelAiSampler,
        novelAiScheduler = if (provider == ImageGenProvider.NOVELAI) novelAiScheduler else defaults.novelAiScheduler,
        comflyWorkflowJson = if (provider == ImageGenProvider.COMFLY) comflyWorkflowJson else defaults.comflyWorkflowJson,
        comflyNodeMapJson = if (provider == ImageGenProvider.COMFLY) comflyNodeMapJson else defaults.comflyNodeMapJson,
    )
}
