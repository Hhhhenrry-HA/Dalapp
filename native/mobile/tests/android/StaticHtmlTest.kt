package com.henry.dalapp.mobile

import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

class StaticHtmlTest {
    @Test fun onlyStaticLayoutAndEscapedTextCanReachTheRenderer() {
        val source = """
            <base href="https://example.invalid/"><meta http-equiv="refresh" content="0;url=file:///x">
            <link rel="stylesheet" href="content://other/site"><style>@import 'remote.css';</style>
            <h1 onclick="go()" style="display:none">进展 &amp; 计划</h1>
            <p><a href="intent:other">内容</a><img src="file:///x" onerror="go()"></p>
            <p hidden>不展示</p><pre>&lt;script&gt;go()&lt;/script&gt;\n &amp; #</pre>
            <table background="url"><tr><td colspan="10">原表</td></tr></table>
            <script>go()</script><svg><foreignObject><h2>外来</h2></foreignObject></svg>
            <iframe srcdoc="other"></iframe><form action="file:///x"><button>按钮</button></form>
        """.trimIndent()
        val page = Jsoup.parse(requireNotNull(StaticHtml.document(source)))
        val body = page.body()
        assertEquals("进展 & 计划", body.select("h1").text())
        assertEquals("内容", body.select("p").text())
        assertEquals("原表", body.select("table td").text())
        assertEquals("<script>go()</script>\\n & #", body.select("pre").single().wholeText())
        assertTrue(body.getAllElements().all { it.attributes().size() == 0 })
        assertTrue(body.select("h2,script,svg,iframe,form,button,img,a,style").isEmpty())
        assertTrue(page.select("base,link,meta[http-equiv=refresh]").isEmpty())
        // CSP is an external browser contract, not user-facing copy. Only the bundled stylesheet is trusted.
        val style = page.select("style").single().data()
        val digest = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(style.toByteArray()))
        val policy = page.select("meta[http-equiv=Content-Security-Policy]").single().attr("content")
        assertTrue(policy.split(';').map(String::trim).containsAll(listOf("default-src 'none'", "base-uri 'none'",
            "form-action 'none'", "style-src 'sha256-$digest'")))
    }

    @Test fun emptyExcessiveOrOverexpandedDocumentsNeverGetAPartialPreview() {
        assertNotNull(StaticHtml.document("a".repeat(65536)))
        for (source in listOf("", "<script>only()</script>", "<img src='content://other/file'>",
            "界".repeat(22000), "<div>".repeat(64) + "deep", "<p>x</p>".repeat(1800), "&".repeat(36000))) {
            assertNull(StaticHtml.document(source))
        }
    }
}
