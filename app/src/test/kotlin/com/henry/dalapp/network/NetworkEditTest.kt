package com.henry.dalapp.network

import java.util.Base64
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class NetworkEditTest {
    private val publicKey = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 1 })
    private val link = "vless://id@edge.example:443?security=reality&pbk=$publicKey&sid=ab&type=ws&host=ws.example&path=%2Ffirst#Office"
    private val manual = NetworkSource("manual", "Office", null)
    private val node = parseNodes(manual.id, link).nodes.single()
    private val active = NetworkState(enabled = true, selectedId = node.id, nodes = listOf(node), sources = listOf(manual))

    @Test fun nameOnlyEditKeepsIdentityAndModeLearnedWhileTheFormWasOpen() {
        val learned = checkNotNull(active.learnRealityPq(node, false))
        val saved = learned.editNode(node, node.edited(manual.id, "Work", emptyMap()))
        assertEquals(node.id, saved.selectedId)
        assertEquals(false, saved.selected?.realityPq)
        assertEquals("Work", saved.sources.single().name)
        assertEquals("Work", saved.selected?.name)
        assertEquals(node.config, saved.selected?.config)
    }

    @Test fun changingTheActiveConnectionKeepsItSelectedButDoesNotReuseItsHandshake() {
        val learned = checkNotNull(active.learnRealityPq(node, true))
        val edited = node.edited(manual.id, node.name, mapOf(
            NodeField.SERVER to "[2001:db8::123]", NodeField.PORT to "8443", NodeField.SHORT_ID to "ef",
        ))
        val saved = learned.editNode(node, edited)
        assertTrue(saved.enabled)
        assertNotEquals(node.id, saved.selectedId)
        assertEquals(edited, saved.selected)
        assertNull(edited.realityPq)
        assertEquals(JsonPrimitive("2001:db8::123"), edited.config["server"])
        assertEquals(JsonPrimitive(8443), edited.config["port"])
        assertEquals(node.config["ws-opts"], edited.config["ws-opts"])
        val reality = edited.config.getValue("reality-opts").jsonObject
        assertEquals(JsonPrimitive("ef"), reality["short-id"])
        assertEquals(JsonPrimitive(publicKey), reality["public-key"])
        assertNull(saved.learnRealityPq(node, true))
    }

    @Test fun aBatchEditLeavesSiblingsAndSelectionAloneAndRejectsDuplicates() {
        val other = parseNodes(manual.id, "http://old.example:8080").nodes.single()
        val batch = active.copy(nodes = listOf(node, other))
        val edited = other.edited(manual.id, other.name, mapOf(NodeField.SERVER to "new.example"))
        val saved = batch.editNode(other, edited)
        assertEquals("new.example:8080", edited.name)
        assertEquals(listOf(node, edited), saved.nodes)
        assertEquals(node, saved.selected)
        assertEquals(manual, saved.sources.single())
        assertTrue(runCatching { batch.editNode(other, other.edited(manual.id, "Another", emptyMap(), link)) }.isFailure)
    }

    @Test fun invalidOrMultipleReplacementsCannotReplaceOneNode() {
        for (bad in listOf("0", "65536", "abc")) {
            assertTrue(runCatching { node.edited(manual.id, node.name, mapOf(NodeField.PORT to bad)) }.isFailure)
        }
        for (bad in listOf("https://feed.example/sub", "$link\n$link", "$link\nunsupported://no")) {
            assertTrue(runCatching { node.edited(manual.id, node.name, emptyMap(), bad) }.isFailure)
        }
        val changed = node.edited(manual.id, node.name, emptyMap(), "http://new.example:80")
        assertEquals("Office", changed.name)
        assertEquals(JsonPrimitive("http"), changed.config["type"])
        assertNull(changed.config["reality-opts"])
    }

    @Test fun shadowsocksReplacementsAndChangedCiphersMustUseARegisteredMethod() {
        fun ss(cipher: String) = "ss://$cipher:pass@edge.example:443"
        val old = parseNodes(manual.id, ss("aes-256-gcm")).nodes.single()
        val unknown = "definitely-not-a-cipher"
        assertThrows(IllegalArgumentException::class.java) {
            old.edited(manual.id, old.name, mapOf(NodeField.CIPHER to unknown))
        }
        assertThrows(IllegalArgumentException::class.java) {
            old.edited(manual.id, old.name, emptyMap(), ss(unknown))
        }
        val legacy = parseNodes(manual.id, ss(unknown)).nodes.single()
        val renamed = legacy.edited(manual.id, "New name", mapOf(NodeField.CIPHER to unknown))
        assertEquals(legacy.id, renamed.id)
        assertEquals(legacy.config, renamed.config)
        assertEquals("New name", renamed.name)
        val changed = old.edited(manual.id, old.name, mapOf(NodeField.CIPHER to "aes-192-ccm"))
        assertEquals("aes-192-ccm", NodeField.CIPHER.value(changed.config))
    }

    @Test fun shadowsocks2022ChecksPasswordWhenItOrTheCipherChanges() {
        val ordinary = parseNodes(manual.id, "ss://aes-256-gcm:pass@edge.example:443").nodes.single()
        val cipher = "2022-blake3-aes-128-gcm"
        val key = Base64.getEncoder().encodeToString(ByteArray(16) { 1 })
        assertThrows(IllegalArgumentException::class.java) {
            ordinary.edited(manual.id, ordinary.name, mapOf(NodeField.CIPHER to cipher))
        }
        val edited = ordinary.edited(manual.id, ordinary.name, mapOf(NodeField.CIPHER to cipher, NodeField.PASSWORD to "$key:$key"))
        assertEquals("$key:$key", NodeField.PASSWORD.value(edited.config))
        assertThrows(IllegalArgumentException::class.java) {
            edited.edited(manual.id, edited.name, mapOf(NodeField.PASSWORD to key.trimEnd('=')))
        }
    }

    @Test fun realityValidatesNewValuesWithoutRevalidatingUntouchedLegacyFields() {
        for ((field, bad) in listOf(NodeField.PUBLIC_KEY to "pk", NodeField.PUBLIC_KEY to "$publicKey=",
            NodeField.PUBLIC_KEY to "", NodeField.SHORT_ID to "abc", NodeField.SHORT_ID to "zz",
            NodeField.SHORT_ID to "001122334455667788")) {
            assertThrows(IllegalArgumentException::class.java) { node.edited(manual.id, node.name, mapOf(field to bad)) }
        }
        for (bad in listOf(link.replace(publicKey, "pk"), link.replace("sid=ab", "sid=abc"))) {
            assertThrows(IllegalArgumentException::class.java) { node.edited(manual.id, node.name, emptyMap(), bad) }
        }
        val legacy = parseNodes(manual.id, link.replace(publicKey, "pk")).nodes.single()
        val edited = legacy.edited(manual.id, legacy.name, mapOf(NodeField.SHORT_ID to ""))
        assertEquals("pk", NodeField.PUBLIC_KEY.value(edited.config))
        assertEquals(JsonPrimitive(""), edited.config.getValue("reality-opts").jsonObject["short-id"])
        val valid = node.edited(manual.id, node.name, mapOf(NodeField.SHORT_ID to "0123456789aBcDeF"))
        assertEquals("0123456789aBcDeF", NodeField.SHORT_ID.value(valid.config))
    }

    @Test fun missingVmessServerNameAndWebsocketPathCanBeSetWithoutUnrelatedChanges() {
        val old = parseNodes(manual.id, """
            proxies:
              - {name: Office, type: vmess, server: edge.example, port: 443, uuid: id, tls: true, network: ws}
        """.trimIndent()).nodes.single()
        assertTrue(NodeField.SERVER_NAME.applies(old.config))
        assertFalse(NodeField.SNI.applies(old.config))
        assertTrue(NodeField.WS_PATH.applies(old.config))
        assertTrue(NodeField.WS_PATH.secret)
        val path = "/join?token=private"
        val edited = old.edited(manual.id, old.name, mapOf(NodeField.SERVER_NAME to "tls.example", NodeField.WS_PATH to path))
        assertEquals(JsonPrimitive("tls.example"), edited.config["servername"])
        assertEquals(JsonPrimitive(path), edited.config.getValue("ws-opts").jsonObject["path"])
        assertEquals(old.config.toMap(), edited.config - setOf("servername", "ws-opts"))
        val withHeaders = parseNodes(manual.id, link.substringBefore("&path=")).nodes.single()
        val withPath = withHeaders.edited(manual.id, withHeaders.name, mapOf(NodeField.WS_PATH to path))
        assertEquals(withHeaders.config.getValue("ws-opts").jsonObject["headers"],
            withPath.config.getValue("ws-opts").jsonObject["headers"])
    }

    @Test fun explicitSubscriptionAndMixedImportHaveDifferentAuthorityRules() {
        for (address in listOf("https://feed.example:8443/", "https://feed.example:443", "https://[2001:db8::1]:8443/")) {
            assertEquals(address, httpsSubscriptionAddress(address))
            assertNull(subscriptionUrl(address))
        }
        val proxy = "https://user:secret@edge.example:443/"
        assertNull(subscriptionUrl(proxy))
        val replacement = node.edited(manual.id, node.name, emptyMap(), proxy)
        assertEquals("user", NodeField.USERNAME.value(replacement.config))
        assertEquals("secret", NodeField.PASSWORD.value(replacement.config))
        val signed = "https://feed.example:8443/?token=a%2Bb"
        assertEquals(signed, httpsSubscriptionAddress(signed))
        assertEquals(signed, subscriptionUrl(signed))
        for (bad in listOf(proxy, "https://@feed.example/", "https://user%40example@feed.example/sub",
            "http://feed.example:8443/", "https://feed.example:65536/")) {
            assertThrows(IllegalArgumentException::class.java) { httpsSubscriptionAddress(bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { subscriptionUrl("https://user:secret@feed.example/sub") }
    }

    @Test fun subscriptionChangesCommitTogetherAndCopiesSurviveRefreshWithoutBecomingActive() {
        val feed = manual.copy(url = "https://feed.example/a")
        val initial = active.copy(sources = listOf(feed))
        val renamed = feed.copy(name = "Renamed")
        val state = initial.editSource(feed, renamed, null)
        assertEquals(node, state.selected)
        val copy = node.edited("local", "Backup", mapOf(NodeField.PORT to "8443"))
        val copied = state.editNode(node, copy)
        assertEquals(node, copied.selected)
        assertFalse(copied.sources.single { it.id == copy.sourceId }.subscription)
        val changed = renamed.copy(url = "https://feed.example/b")
        assertTrue(runCatching { copied.editSource(renamed, changed, null) }.isFailure)
        val refreshed = copied.editSource(renamed, changed, parseNodes(feed.id, "http://another.example:80"))
        assertTrue(refreshed.enabled)
        assertNull(refreshed.selectedId)
        assertTrue(copy in refreshed.nodes)
        assertTrue(changed in refreshed.sources)
        assertTrue(runCatching { refreshed.editSource(renamed, renamed, parseNodes(feed.id, link)) }.isFailure)
    }
}
