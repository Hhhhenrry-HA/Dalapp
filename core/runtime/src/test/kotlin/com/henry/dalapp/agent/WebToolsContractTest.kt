package com.henry.dalapp.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebToolsContractTest {
    @Test
    fun htmlExtractionDropsScriptsAndDecodesEntitiesOnce() {
        val html = """
            <html><head><style>.x{}</style><script>alert(1)</script></head>
            <body><h1>Hello</h1><p>a &amp;lt; b &amp; c</p></body></html>
        """.trimIndent()
        val text = WebToolsClient.extractReadableTextFromHtml(html)
        assertTrue(text.contains("Hello"))
        assertTrue(text.contains("a &lt; b & c"))
        assertFalse(text.contains("alert"))
    }
}
