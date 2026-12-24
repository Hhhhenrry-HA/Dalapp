package com.henry.dalapp.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class RealityProbeTest {
    private val link = "vless://id@edge.example:443?security=reality&flow=xtls-rprx-vision&pbk=pk&sid=01"
    private val pq = "support-x25519mlkem768"
    private fun node(extra: String = "") = parseNodes("feed", link + extra).nodes.single()
    private fun yaml(extra: String) = parseNodes("feed", """
        proxies:
          - name: edge
            type: vless
            uuid: id
            tls: true
            server: edge.example
            port: 443
            reality-opts: {public-key: pk, short-id: '01'$extra}
    """.trimIndent()).nodes.single()

    @Test fun shareLinksPreserveTheImportedOutboundAndDoNotGuessTheServerVersion() {
        for (original in listOf(node(), node("&pqv=provided"), node("&fp=Chrome"), yaml(""))) {
            val options = original.config.getValue("reality-opts").jsonObject
            assertFalse(pq in options)
            assertNull(original.realityPq)
            assertTrue(needsRealityProbe(original))
            for (mode in listOf(false, true)) {
                val learned = original.copy(realityPq = mode)
                assertFalse(needsRealityProbe(learned))
                assertTrue(canLearnRealityPq(learned))
                val runtime = learned.coreOutbound()
                assertEquals(JsonPrimitive(mode), runtime.getValue("reality-opts").jsonObject[pq])
                assertEquals(JsonPrimitive("chrome"), runtime["client-fingerprint"])
                assertEquals(options, runtime.getValue("reality-opts").jsonObject - pq)
                assertEquals(original.id, learned.id)
                assertFalse(pq in learned.config.getValue("reality-opts").jsonObject)
            }
        }
        assertEquals(node().id, node("&pqv=provided").id)
    }

    @Test fun explicitFlagsAndNonChromeFingerprintsAreNeverOverridden() {
        for (mode in listOf(false, true)) {
            val original = yaml(", $pq: $mode")
            assertFalse(canLearnRealityPq(original))
            assertEquals(JsonPrimitive(mode), original.config.getValue("reality-opts").jsonObject[pq])
            assertEquals(original.config["reality-opts"], original.copy(realityPq = !mode).coreOutbound()["reality-opts"])
            assertNull(NetworkState(enabled = true, nodes = listOf(original), selectedId = original.id).learnRealityPq(original, !mode))
        }
        for (fp in listOf("random", "randomized", "firefox", "safari", "ios", "edge")) {
            val original = node("&fp=$fp")
            assertTrue(hasNonChromeRealityFingerprint(original))
            assertFalse(canLearnRealityPq(original))
            assertEquals(original.config["reality-opts"], original.copy(realityPq = true).coreOutbound()["reality-opts"])
        }
        assertFalse(canLearnRealityPq(parseNodes("feed", "http://edge.example:8080").nodes.single()))
    }

    @Test fun aRenamedSubscriptionPreservesEitherModeButRejectsLateOrStaleProbes() {
        val original = node()
        val state = NetworkState(enabled = true, nodes = listOf(original), selectedId = original.id)
        for (mode in listOf(false, true)) {
            val learned = checkNotNull(state.learnRealityPq(original, mode))
            val refreshed = learned.replace("feed", listOf(node("#Renamed")))
            assertEquals(original.id, refreshed.selectedId)
            assertEquals(mode, refreshed.selected?.realityPq)
            assertEquals("Renamed", refreshed.selected?.name)
            assertNull(refreshed.learnRealityPq(original, !mode))
            val now = checkNotNull(refreshed.selected)
            assertEquals(!mode, refreshed.learnRealityPq(now, !mode)?.selected?.realityPq)
            assertNull(refreshed.copy(enabled = false).learnRealityPq(now, !mode))
            assertNull(refreshed.replace("feed", emptyList()).learnRealityPq(now, !mode))
            val replaced = refreshed.replace("feed", listOf(node("&sni=other.example#Renamed")))
            assertNull(replaced.selectedId)
            assertNull(replaced.nodes.single().realityPq)
        }
    }

    @Test fun existingEncryptedStorePayloadDecodesWithoutALearnedMode() {
        val text = """{"enabled":true,"selectedId":"feed:old","nodes":[{"id":"feed:old","name":"Edge","sourceId":"feed","config":{"type":"vless","reality-opts":{"public-key":"pk"}}}]}"""
        val state = networkJson.decodeFromString<NetworkState>(text)
        assertTrue(needsRealityProbe(checkNotNull(state.selected)))
        val updated = checkNotNull(state.learnRealityPq(checkNotNull(state.selected), false))
        val encoded = networkJson.encodeToString(updated).dropLast(1) + ",\"extra\":true}"
        assertEquals(updated, networkJson.decodeFromString<NetworkState>(encoded))
    }

    @Test fun only204CanChooseAModeAndTheFirstSuccessStopsTheProbe() = runTest {
        val tried = mutableListOf<Boolean>()
        assertNull(RealityProbe.choose { tried += it; if (it) 302 else 200 })
        assertEquals(listOf(false, true), tried)
        assertNull(RealityProbe.choose { null })
        assertEquals(true, RealityProbe.choose { if (it) 204 else null })
        assertEquals(false, RealityProbe.choose { 204 })
        for (previous in listOf(false, true)) {
            tried.clear()
            assertNull(RealityProbe.choose(failedMode = previous) { tried += it; 502 })
            assertEquals(listOf(!previous), tried)
            assertEquals(!previous, RealityProbe.choose(failedMode = previous) { 204 })
        }
    }

    @Test fun concurrentFirstClientsShareOneDecisionAndFailuresAreNotCached() = runTest {
        val flight = RealityFlight(this)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Boolean?>()
        var attempts = 0
        val clients = List(8) {
            async(start = CoroutineStart.UNDISPATCHED) {
                flight.join { attempts++; started.complete(Unit); finish.await() }
            }
        }
        started.await()
        clients.first().cancelAndJoin()
        finish.complete(null)
        clients.drop(1).forEach { assertNull(it.await()) }
        assertEquals(1, attempts)
        assertEquals(false, flight.join { attempts++; false })
        assertEquals(2, attempts)
    }

    @Test fun cancellingTheOnlyWaiterCancelsTheProbeWithoutChoosingAMode() = runTest {
        val flight = RealityFlight(this)
        val entered = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val waiter = async {
            flight.join {
                try { entered.complete(Unit); awaitCancellation() }
                finally { closed.complete(Unit) }
            }
        }
        entered.await()
        waiter.cancelAndJoin()
        closed.await()
        assertEquals(true, flight.join { true })
    }
}
