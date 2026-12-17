package com.henry.dalapp.feature.settings

import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.agent.WebSearchProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ProviderSelectionTest {
    private val image = ImageGenConfig(provider = ImageGenProvider.GEMINI, model = "my-model",
        baseUrl = "https://proxy.invalid/", apiKey = "fixture", size = "2K", comflyWorkflowJson = "{}")
    private val web = WebSearchConfig(WebSearchProvider.EXA, "fixture", "https://proxy.invalid/search", 8)

    @Test
    fun sameProviderDoesNotResetCustomFields() {
        assertSame(image, image.withProvider(image.provider))
        assertSame(web, web.withProvider(web.provider))
    }

    @Test
    fun newImageServiceUsesItsOwnDefaultsWithoutForwardingSecrets() {
        val target = ImageGenProvider.NOVELAI
        val next = image.withProvider(target)
        assertEquals(target, next.provider)
        assertEquals(target.defaultBaseUrl, next.baseUrl)
        assertEquals(target.defaultModel, next.model)
        assertEquals(target.defaultSize, next.size)
        assertEquals("", next.apiKey)
        assertEquals(image.comflyWorkflowJson, next.comflyWorkflowJson)
        assertEquals("", image.withProvider(ImageGenProvider.NONE).withProvider(target).apiKey)
    }

    @Test
    fun changingSearchServiceKeepsResultLimitAndClearsOldDestination() {
        val expected = WebSearchConfig(WebSearchProvider.TAVILY, maxResults = 8)
        assertEquals(expected, web.withProvider(WebSearchProvider.TAVILY))
        assertEquals(expected, web.withProvider(WebSearchProvider.NONE).withProvider(WebSearchProvider.TAVILY))
    }
}
