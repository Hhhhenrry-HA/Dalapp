package com.henry.dalapp.network

import java.util.Base64
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeImportTest {
    @Test fun parsesClashYamlWithoutImportingGroupsOrRules() {
        val result = parseNodes("feed", """
            proxies:
              - name: office
                type: trojan
                server: edge.example
                port: 443
                password: secret
                sni: edge.example
        """.trimIndent()).nodes
        assertEquals(1, result.size)
        assertEquals("trojan", result.single().config["type"]?.jsonPrimitive?.content)
        assertEquals("secret", result.single().config["password"]?.jsonPrimitive?.content)
        assertTrue(result.single().id.startsWith("feed:"))
    }

    @Test fun parsesBase64V2raySubscriptionAndShareLinks() {
        val link = "vless://user@example.test:443?type=ws&path=%2Fchat#Example"
        val encoded = Base64.getEncoder().encodeToString(link.toByteArray())
        val node = parseNodes("feed", encoded).nodes.single()
        assertEquals("vless", node.config["type"]?.jsonPrimitive?.content)
        assertEquals("user", node.config["uuid"]?.jsonPrimitive?.content)
        assertEquals("Example", node.name)
    }

    @Test fun stableIdChangesWithSourceAndCompleteConfiguration() {
        val link = "trojan://one@example.test:443#same"
        val first = parseNodes("a", link).nodes.single()
        val second = parseNodes("a", link).nodes.single()
        val otherSource = parseNodes("b", link).nodes.single()
        assertEquals(first.id, second.id)
        assertTrue(first.id != otherSource.id)
    }

    @Test fun ignoresClashRulesAndGroupsInsteadOfImportingThem() {
        val result = parseNodes("feed", """
            proxies:
              - name: x
                type: http
                server: proxy.example
                port: 8443
            proxy-groups:
              - name: AUTO
                type: select
                proxies: [x]
            rules:
              - MATCH,DIRECT
            proxy-providers:
              remote:
                url: https://example.invalid/sub
        """.trimIndent()).nodes
        assertEquals(1, result.size)
        assertEquals("8443", result.single().config["port"]?.jsonPrimitive?.content)
    }

    @Test fun parsesExplicitHttpPortAndUnicodeFragmentWithoutReadingAnything() {
        val node = parseNodes("feed", "http://proxy.example:8443#中文标签").nodes.single()
        assertEquals("http", node.config["type"]?.jsonPrimitive?.content)
        assertEquals("8443", node.config["port"]?.jsonPrimitive?.content)
        assertEquals("中文标签", node.name)
    }

    @Test fun rejectsOversizedInputAndNodeCount() {
        assertTrue(runCatching { parseNodes("feed", "x".repeat(1_048_577)) }.isFailure)
        val links = (1..257).joinToString("\n") { "http://example.test:80#n$it" }
        assertTrue(runCatching { parseNodes("feed", links) }.isFailure)
    }
}
