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
        val text = extractReadableTextFromHtml(html)
        assertTrue(text.contains("Hello"))
        assertTrue(text.contains("a &lt; b & c"))
        assertFalse(text.contains("alert"))
    }

    @Test
    fun htmlExtractionRetainsDocumentStructureAndSkipsExplicitChrome() {
        val html = """
            <nav>Global navigation</nav>
            <main>
              <h1>HTTP client reference</h1>
              <div class="ad-slot">Sponsored banner</div>
              <h2>Timeouts</h2>
              <ol start="3">
                <li><p>Configure the client</p></li>
                <li>Send a request<ul><li>Keep the call handle</li></ul></li>
              </ol>
              <table>
                <tr><th>Parameter</th><th>Default</th></tr>
                <tr><td><p>Read timeout</p></td><td>30 seconds</td></tr>
              </table>
              <pre><code>if (a &lt; b) {
                configure(&quot;&amp;lt;&quot;)
              }</code></pre>
            </main>
            <footer>Global copyright</footer>
        """.trimIndent()
        val text = extractReadableTextFromHtml(html)
        assertTrue(text.lines().contains("# HTTP client reference"))
        assertTrue(text.lines().contains("## Timeouts"))
        assertTrue(text.lines().contains("3. Configure the client"))
        assertTrue(text.lines().contains("4. Send a request"))
        assertTrue(text.lines().contains("  - Keep the call handle"))
        assertTrue(text.contains("Parameter | Default\nRead timeout | 30 seconds"))
        assertTrue(text.contains("if (a < b) {\n    configure(\"&lt;\")\n  }"))
        for (chrome in listOf("Global navigation", "Sponsored banner", "Global copyright")) {
            assertFalse(text.contains(chrome))
        }
    }

    @Test
    fun htmlExtractionPreservesSeparateArticlesAndUnclassifiedDiscussion() {
        val text = extractReadableTextFromHtml("""
            <header><h1>Original question</h1></header>
            <main><article><p>First post</p><footer>Time of first post</footer></article></main>
            <article><p>Another answer</p></article>
            <div class="reply">A useful reply without a landmark</div>
            <aside>Related clarification</aside>
        """.trimIndent())
        val expected = listOf("Original question", "First post", "Time of first post", "Another answer",
            "A useful reply without a landmark", "Related clarification")
        var previous = -1
        for (line in expected) {
            val index = text.indexOf(line)
            assertTrue(line, index > previous)
            previous = index
        }
    }

    @Test
    fun htmlExtractionCanRetainLinksOnNavigationOnlyPages() {
        val text = extractReadableTextFromHtml("<nav><a href=\"/guide\">Developer guide</a></nav>")
        assertTrue(text.contains("Developer guide"))
    }

    @Test
    fun htmlExtractionHandlesExcessivelyNestedMarkup() {
        val html = "<div>".repeat(4_096) + "Deep content &amp; evidence" + "</div>".repeat(4_096)
        val text = extractReadableTextFromHtml(html)
        assertTrue(text.contains("Deep content & evidence"))
    }
}
