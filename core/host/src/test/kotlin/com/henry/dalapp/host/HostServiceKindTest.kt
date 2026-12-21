package com.henry.dalapp.host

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

    @Test fun `configured speech is shareable without an extra opt-in`() {
        val tts = TtsConfig(provider = TtsProvider.OPENAI, apiKey = "active")
        assertNull(HostServiceKind.SPEECH.project(HostService(speech = tts.copy(apiKey = ""))))
        assertNull(HostServiceKind.SPEECH.project(HostService(speech = tts.copy(provider = TtsProvider.SYSTEM))))
        assertNotNull(HostServiceKind.SPEECH.project(HostService(speech = tts)))
    }
}
