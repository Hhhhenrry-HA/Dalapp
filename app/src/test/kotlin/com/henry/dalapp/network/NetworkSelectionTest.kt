package com.henry.dalapp.network

import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.io.IOException
import java.util.Base64
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class NetworkSelectionTest {
    @Test fun refreshKeepsRenamesButNotAReplacementWithTheSameLabel() {
        val initial = parseNodes("source", "trojan://old@edge.example:443#Tokyo\nhttp://example.test:8080#Other").nodes
        val saved = NetworkState(enabled = true, nodes = initial, selectedId = initial.first().id)
        assertEquals(saved.selected, saved.replace("source", initial.reversed()).selected)
        val renamed = saved.replace("source", parseNodes("source", "trojan://old@edge.example:443#Osaka").nodes)
        assertEquals(saved.selectedId, renamed.selectedId)
        assertEquals("Osaka", renamed.selected?.name)
        val disabled = saved.copy(enabled = false)
        assertEquals(saved.selected, disabled.copy(enabled = true).selected)
        val changed = saved.replace("source", parseNodes("source", "trojan://new@edge.example:443#Tokyo").nodes)
        assertTrue(changed.enabled)
        assertNull(changed.selectedId)
        assertNull(saved.replace("source", emptyList()).selected)
    }

    @Test fun mixedSubscriptionSkipsInvalidEntriesButAnEmptyReplacementIsRejected() {
        val result = parseNodes("feed", "unsupported://x\nhttp://example.test:8080\nvless://broken")
        assertEquals(2, result.skipped)
        assertEquals(1, result.nodes.size)
        val yaml = """
            proxies:
              - {name: bad, type: test, server: bad.example, port: 80}
              - {name: good, type: http, server: edge.example, port: 80}
              - {name: incomplete, type: trojan}
        """.trimIndent()
        val parsed = parseNodes("feed", yaml)
        assertEquals(2, parsed.skipped)
        assertEquals("good", parsed.nodes.single().name)
        assertTrue(runCatching { parseNodes("feed", "unsupported://one\nunsupported://two") }.isFailure)
    }

    @Test fun onlyOneRouteIsOfferedEvenAfterFailureAndSystemChoiceReturnsOnDisable() {
        val target = URI("https://example.test/")
        val previous = ProxySelector.getDefault()
        val system = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 9010))
        val gateway = InetSocketAddress("127.0.0.1", 9020)
        var enableDuringLookup = true
        try {
            ProxySelector.setDefault(object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> {
                    if (enableDuringLookup) NetworkRoute.install(gateway)
                    return listOf(system, Proxy.NO_PROXY)
                }
                override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
            })
            val selector = NetworkRoute.httpBuilder().build().proxySelector
            assertEquals(gateway, selector.select(target).single().address())
            enableDuringLookup = false
            selector.connectFailed(target, gateway, IOException())
            assertEquals(listOf(Proxy(Proxy.Type.HTTP, gateway)), selector.select(target))
            assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("http://127.0.0.1:8111/")))
            assertEquals(gateway, selector.select(URI("https://127.example.test/")).single().address())
            NetworkRoute.install(null)
            assertEquals(listOf(system, Proxy.NO_PROXY), selector.select(target))
        } finally {
            NetworkRoute.install(null)
            ProxySelector.setDefault(previous)
        }
    }

    @Test fun distinguishesCredentialsAndSubscriptionsAndKeepsTransportFields() {
        val proxy = "https://name:secret@edge.example:443#Test"
        assertNull(subscriptionUrl(proxy))
        assertEquals("https://example.test/sub?id=1", subscriptionUrl("https://example.test/sub?id=1"))
        assertEquals("true", parseNodes("a", proxy).nodes.single().config["tls"]?.jsonPrimitive?.content)
        val reality = parseNodes("a", "vless://id@edge.example:443?security=reality&pbk=pk&sid=01&fp=chrome").nodes.single()
        assertEquals("pk", reality.config.getValue("reality-opts").jsonObject.getValue("public-key").jsonPrimitive.content)
        val auth = Base64.getUrlEncoder().withoutPadding().encodeToString("aes-256-gcm:a:b".toByteArray())
        val ss = parseNodes("a", "ss://$auth@edge.example:443#Office").nodes.single()
        assertEquals("a:b", ss.config.getValue("password").jsonPrimitive.content)
    }

    @Test fun cannotImportASecondHopOrAFileReference() {
        for (field in listOf("dialer-proxy: other", "private-key: /data/secret")) {
            val yaml = "proxies:\n  - {name: x, type: http, server: proxy.example, port: 443, $field}"
            assertTrue(runCatching { parseNodes("feed", yaml) }.isFailure)
        }
    }
}
