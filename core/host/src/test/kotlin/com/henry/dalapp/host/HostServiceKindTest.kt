package com.henry.dalapp.host

import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.VoiceBinding
import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.ImageGenProviderProfile
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.agent.WebSearchProvider
import com.henry.dalapp.agent.WebSearchProviderProfile
import com.henry.dalapp.speech.TtsConfig
import com.henry.dalapp.speech.TtsProvider
import org.junit.Assert.*
import org.junit.Test

class HostServiceKindTest {
    @Test fun `projection includes only the authorized current service and no inactive profiles`() {
        val source = HostService(
            speech = TtsConfig(provider = TtsProvider.OPENAI, apiKey = "current-speech"),
            image = ImageGenConfig(provider = ImageGenProvider.OPENAI, apiKey = "current-image",
                comflyWorkflowJson = "inactive-workflow", profiles = mapOf(ImageGenProvider.GEMINI to ImageGenProviderProfile(apiKey = "inactive-image"))),
            search = WebSearchConfig(provider = WebSearchProvider.EXA, apiKey = "current-search", profiles =
                mapOf(WebSearchProvider.TAVILY to WebSearchProviderProfile(apiKey = "inactive-search"))),
            web = true,
        )
        assertEquals(HostService(speech = source.speech), HostServiceKind.SPEECH.project(source))
        val image = HostServiceKind.IMAGE.project(source)!!
        assertEquals("current-image", image.image?.apiKey)
        assertEquals(emptyMap<ImageGenProvider, ImageGenProviderProfile>(), image.image?.profiles)
        assertEquals("", image.image?.comflyWorkflowJson)
        assertNull(image.speech)
        assertNull(image.search)
        assertFalse(image.web)
        val search = HostServiceKind.SEARCH.project(source)!!
        assertEquals("current-search", search.search?.apiKey)
        assertEquals(emptyMap<WebSearchProvider, WebSearchProviderProfile>(), search.search?.profiles)
        assertNull(search.image)
        assertNull(search.speech)
        assertFalse(search.web)
        assertEquals(HostService(web = true), HostServiceKind.WEB.project(source))
    }

    @Test fun `search sharing rejects unusable active channels without falling back to saved credentials`() {
        val valid = WebSearchConfig(WebSearchProvider.EXA, "fixture", profiles =
            mapOf(WebSearchProvider.TAVILY to WebSearchProviderProfile(apiKey = "other")))
        for (invalid in listOf(valid.copy(apiKey = " "), valid.copy(apiKey = "x\ny"),
            valid.copy(provider = WebSearchProvider.NONE), valid.copy(endpointOverride = "not a URL"))) {
            assertNull(HostServiceKind.SEARCH.project(HostService(search = invalid)))
        }
    }

    @Test fun `image sharing rejects invalid endpoints and an unauthenticated official endpoint`() {
        val openAi = ImageGenConfig(ImageGenProvider.OPENAI)
        fun project(image: ImageGenConfig) = HostServiceKind.IMAGE.project(HostService(image = image))
        assertNull(project(openAi))
        assertNull(project(openAi.copy(baseUrl = "https://API.OPENAI.COM./v1")))
        assertNull(project(openAi.copy(baseUrl = "not a URL", apiKey = "key")))
        assertNotNull(project(openAi.copy(baseUrl = "https://images.example/v1")))
    }

    @Test fun `configured speech is shareable without an extra opt-in`() {
        val tts = TtsConfig(provider = TtsProvider.OPENAI, apiKey = "active")
        assertNull(HostServiceKind.SPEECH.project(HostService(speech = tts.copy(apiKey = ""))))
        assertNull(HostServiceKind.SPEECH.project(HostService(speech = tts.copy(provider = TtsProvider.SYSTEM))))
        assertNotNull(HostServiceKind.SPEECH.project(HostService(speech = tts)))
    }

    @Test fun `Fish connection without a default voice is shared only for friends with a matching binding`() {
        val connection = TtsConfig(provider = TtsProvider.FISH_AUDIO, apiKey = "fish-connection")
        val projected = checkNotNull(HostServiceKind.SPEECH.project(HostService(speech = connection))?.speech)
        assertEquals(connection, projected)
        assertTrue(projected.hasCloudConnection)
        assertFalse(projected.canGenerateVoice)
        assertNull(FriendExpression().resolveSpeech(projected))
        val binding = VoiceBinding(TtsProvider.FISH_AUDIO, "friend-voice")
        assertEquals(connection.copy(voiceId = binding.voiceId), FriendExpression(voice = binding).resolveSpeech(projected))
        assertNull(VoiceBinding(TtsProvider.OPENAI, "coral").resolve(projected))
        assertNull(HostServiceKind.SPEECH.project(HostService(speech = connection.copy(apiKey = " "))))
    }
}
