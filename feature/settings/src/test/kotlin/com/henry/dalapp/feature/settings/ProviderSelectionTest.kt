package com.henry.dalapp.feature.settings

import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.agent.WebSearchProvider
import com.henry.dalapp.speech.AsrProvider
import com.henry.dalapp.speech.SpeechConfig
import com.henry.dalapp.speech.TtsProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ProviderSelectionTest {
    private val image = ImageGenConfig(
        provider = ImageGenProvider.GEMINI,
        model = "my-model",
        baseUrl = "https://proxy.invalid/",
        apiKey = "gemini-fixture",
        size = "2K",
        comflyWorkflowJson = "{}",
    )
    private val web = WebSearchConfig(WebSearchProvider.EXA, "exa-fixture", "https://proxy.invalid/search", 8)

    @Test
    fun sameProviderDoesNotResetCustomFields() {
        assertSame(image, image.selectProvider(image.provider))
        assertSame(web, web.selectProvider(web.provider))
    }

    @Test
    fun switchingImageServiceUsesItsOwnDefaultsWithoutLeakingSecretsAndRestoresPreviousProvider() {
        val novelAi = image.selectProvider(ImageGenProvider.NOVELAI)
        assertEquals(ImageGenProvider.NOVELAI, novelAi.provider)
        assertEquals(ImageGenProvider.NOVELAI.defaultBaseUrl, novelAi.baseUrl)
        assertEquals(ImageGenProvider.NOVELAI.defaultModel, novelAi.model)
        assertEquals(ImageGenProvider.NOVELAI.defaultSize, novelAi.size)
        assertEquals("", novelAi.apiKey)
        assertEquals(image.comflyWorkflowJson, novelAi.comflyWorkflowJson)

        val editedNovelAi = novelAi.updateProfile(novelAi.provider) { it.copy(apiKey = "nai-fixture", size = "832x1216") }
        val disabled = editedNovelAi.selectProvider(ImageGenProvider.NONE)
        assertEquals("", disabled.apiKey)

        val restoredGemini = disabled.selectProvider(ImageGenProvider.GEMINI)
        assertEquals("gemini-fixture", restoredGemini.apiKey)
        assertEquals("https://proxy.invalid/", restoredGemini.baseUrl)
        assertEquals("my-model", restoredGemini.model)
        assertEquals("2K", restoredGemini.size)

        val restoredNovelAi = restoredGemini.selectProvider(ImageGenProvider.NOVELAI)
        assertEquals("nai-fixture", restoredNovelAi.apiKey)
        assertEquals("832x1216", restoredNovelAi.size)
        assertEquals(ImageGenProvider.NOVELAI.defaultModel, restoredNovelAi.model)
    }

    @Test
    fun changingSearchServiceKeepsEachProvidersKeyAndEndpointSeparately() {
        val tavily = web.selectProvider(WebSearchProvider.TAVILY)
        assertEquals(WebSearchProvider.TAVILY, tavily.provider)
        assertEquals("", tavily.apiKey)
        assertEquals("", tavily.endpointOverride)
        assertEquals(WebSearchConfig().maxResults, tavily.maxResults)

        val configuredTavily = tavily.updateProfile(tavily.provider) {
            it.copy(apiKey = "tavily-fixture", endpointOverride = "https://tavily.invalid/", maxResults = 2)
        }
        val disabled = configuredTavily.selectProvider(WebSearchProvider.NONE)
        assertEquals("", disabled.apiKey)

        val restoredExa = disabled.selectProvider(WebSearchProvider.EXA)
        assertEquals("exa-fixture", restoredExa.apiKey)
        assertEquals("https://proxy.invalid/search", restoredExa.endpointOverride)
        assertEquals(8, restoredExa.maxResults)

        val restoredTavily = restoredExa.selectProvider(WebSearchProvider.TAVILY)
        assertEquals("tavily-fixture", restoredTavily.apiKey)
        assertEquals("https://tavily.invalid/", restoredTavily.endpointOverride)
        assertEquals(2, restoredTavily.maxResults)
    }

    @Test
    fun delayedFieldInputEditsItsOriginalProviderWithoutChangingTheSelection() {
        val switchedWeb = web.selectProvider(WebSearchProvider.TAVILY)
            .updateProfile(WebSearchProvider.TAVILY) { it.copy(apiKey = "tavily", maxResults = 2) }
            .updateProfile(web.provider) { it.copy(apiKey = "edited-exa", maxResults = 6) }
        assertEquals(WebSearchProvider.TAVILY, switchedWeb.provider)
        assertEquals("tavily", switchedWeb.apiKey)
        assertEquals(2, switchedWeb.maxResults)
        assertEquals("edited-exa", switchedWeb.selectProvider(web.provider).apiKey)
        assertEquals(6, switchedWeb.selectProvider(web.provider).maxResults)

        val switchedImage = image.selectProvider(ImageGenProvider.OPENAI)
            .updateProfile(ImageGenProvider.OPENAI) { it.copy(apiKey = "openai") }
            .updateProfile(image.provider) { it.copy(apiKey = "edited-gemini", baseUrl = "https://new.invalid") }
        assertEquals(ImageGenProvider.OPENAI, switchedImage.provider)
        assertEquals("openai", switchedImage.apiKey)
        assertEquals(ImageGenProvider.OPENAI.defaultBaseUrl, switchedImage.baseUrl)
        val restored = switchedImage.selectProvider(image.provider)
        assertEquals("edited-gemini", restored.apiKey)
        assertEquals("https://new.invalid", restored.baseUrl)
        assertEquals(image.model, restored.model)
    }

    @Test
    fun switchingSpeechProvidersPreservesAsrAndTtsProfilesIndependently() {
        val initial = SpeechConfig()
            .selectAsrProvider(AsrProvider.OPENAI)
            .updateAsr(AsrProvider.OPENAI) { it.copy(baseUrl = "https://oai.invalid", apiKey = "asr-oai", model = "whisper-1", language = "zh") }
            .selectAsrProvider(AsrProvider.DEEPSEEK)
            .updateAsr(AsrProvider.DEEPSEEK) { it.copy(apiKey = "asr-ds", model = "ds-asr") }
            .selectTtsProvider(TtsProvider.FISH_AUDIO)
            .updateTts(TtsProvider.FISH_AUDIO) { it.copy(apiKey = "tts-fish", voiceId = "voice-1") }
            .selectTtsProvider(TtsProvider.OPENAI)
            .updateTts(TtsProvider.OPENAI) { it.copy(apiKey = "tts-oai", model = "gpt-4o-mini-tts", voiceId = "alloy") }

        val backToFirst = initial
            .selectAsrProvider(AsrProvider.DISABLED)
            .selectAsrProvider(AsrProvider.OPENAI)
            .selectTtsProvider(TtsProvider.SYSTEM)
            .selectTtsProvider(TtsProvider.FISH_AUDIO)

        assertEquals("asr-oai", backToFirst.asr.apiKey)
        assertEquals("https://oai.invalid", backToFirst.asr.baseUrl)
        assertEquals("zh", backToFirst.asr.language)
        assertEquals("tts-fish", backToFirst.tts.apiKey)
        assertEquals("voice-1", backToFirst.tts.voiceId)

        val backToSecond = backToFirst
            .selectAsrProvider(AsrProvider.DEEPSEEK)
            .selectTtsProvider(TtsProvider.OPENAI)
        assertEquals("asr-ds", backToSecond.asr.apiKey)
        assertEquals("tts-oai", backToSecond.tts.apiKey)
        assertEquals("alloy", backToSecond.tts.voiceId)

        val lateInput = backToSecond
            .updateAsr(AsrProvider.OPENAI) { it.copy(apiKey = "edited-asr") }
            .updateTts(TtsProvider.FISH_AUDIO) { it.copy(voiceId = "voice-2") }
        assertEquals(backToSecond.asr, lateInput.asr)
        assertEquals(backToSecond.tts, lateInput.tts)
        assertEquals("edited-asr", lateInput.selectAsrProvider(AsrProvider.OPENAI).asr.apiKey)
        assertEquals("voice-2", lateInput.selectTtsProvider(TtsProvider.FISH_AUDIO).tts.voiceId)
    }
}
