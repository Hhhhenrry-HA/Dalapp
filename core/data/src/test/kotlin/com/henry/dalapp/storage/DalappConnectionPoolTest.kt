package com.henry.dalapp.storage

import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.host.HostWire
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class DalappConnectionPoolTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Transport(sibling: Transport? = null) : Closeable {
        val session: Any = sibling?.session ?: Any()
        var closed = false
        override fun close() { closed = true }
    }

    private val device = DalappConnectionPool.Binding("ssh", "endpoint", "fingerprint", "server", "token")
    private val rpc = DalappConnectionPool.Lane.RPC
    private val chat = DalappConnectionPool.Lane.CHAT

    @Test fun sharesOnlyMatchingPairingAndReapsIdleTransports() = runTest {
        val pool = DalappConnectionPool<Transport>(backgroundScope, idleMillis = 50)
        suspend fun read(binding: DalappConnectionPool.Binding = device, lane: DalappConnectionPool.Lane = rpc) =
            pool.use(binding, lane, ::Transport) { transport, _ -> transport }
        val first = read()
        val chatTransport = read(lane = chat)
        val otherDevice = read(device.copy(sshId = "other-device"))
        assertSame(first, read())
        assertNotSame(first, chatTransport)
        assertSame(first.session, chatTransport.session)
        assertSame(first.session, read(lane = DalappConnectionPool.Lane.DOWNLOAD).session)
        assertNotSame(first.session, otherDevice.session)
        assertNotSame(first, otherDevice)
        var current = first
        for (binding in listOf(device.copy(serverId = "other-server"), device.copy(key = "other-pin"),
            device.copy(endpoint = "new-credentials"), device.copy(token = "new-pairing"))) {
            val replacement = read(binding)
            assertTrue(current.closed)
            assertNotSame(current, replacement)
            assertNotSame(current.session, replacement.session)
            current = replacement
        }
        assertTrue(chatTransport.closed)
        assertFalse(otherDevice.closed)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(51)
        assertTrue(current.closed)
        assertTrue(otherDevice.closed)
    }

    @Test fun discoverySpansAnIdleIntervalWithoutBlockingCommands() = runTest {
        val pool = DalappConnectionPool<Transport>(backgroundScope)
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Transport>()
        val reader = async {
            pool.use(device, DalappConnectionPool.Lane.DISCOVERY, ::Transport) { transport, _ ->
                started.complete(transport)
                release.await()
            }
        }
        val first = started.await()
        val command = pool.use(device, rpc, ::Transport) { transport, _ -> transport }
        assertNotSame(first, command)
        assertSame(first.session, command.session)
        release.complete(Unit)
        reader.await()
        testScheduler.advanceTimeBy(DISCOVERY_IDLE_MS)
        assertTrue(command.closed)
        assertSame(first, pool.use(device, DalappConnectionPool.Lane.DISCOVERY, ::Transport) { transport, _ -> transport })
        testScheduler.advanceTimeBy(2 * DISCOVERY_IDLE_MS)
        assertTrue(first.closed)
    }

    @Test fun controlReusesIdleRpcTransportInsteadOfColdStarting() = runTest {
        val pool = DalappConnectionPool<Transport>(backgroundScope)
        val rpcTransport = pool.use(device, rpc, ::Transport) { transport, _ -> transport }
        val control = pool.use(device, DalappConnectionPool.Lane.CONTROL, ::Transport) { transport, _ -> transport }
        assertSame(rpcTransport, control)
    }

    @Test fun controlGetsIndependentLaneWhileRpcIsBusyButKeepsWarmSession() = runTest {
        val pool = DalappConnectionPool<Transport>(backgroundScope)
        val started = CompletableDeferred<Transport>()
        val release = CompletableDeferred<Unit>()
        val active = async {
            pool.use(device, rpc, ::Transport) { transport, _ ->
                started.complete(transport)
                release.await()
            }
        }
        val rpcTransport = started.await()
        val control = pool.use(device, DalappConnectionPool.Lane.CONTROL, ::Transport) { transport, _ -> transport }
        assertNotSame(rpcTransport, control)
        assertSame(rpcTransport.session, control.session)
        release.complete(Unit)
        active.await()
    }

    @Test fun aFailedWriteIsNotReplayedAndNextRequestUsesFreshTransport() = runTest {
        val pool = DalappConnectionPool<Transport>(backgroundScope)
        var calls = 0
        val lostReply = IOException("lost reply")
        val first = Transport()
        val result = runCatching {
            pool.use(device, rpc, { first }) { _, _ ->
                calls++
                throw lostReply
            }
        }
        assertSame(lostReply, result.exceptionOrNull())
        assertEquals(1, calls)
        assertTrue(first.closed)
        val next = pool.use(device, rpc, ::Transport) { transport, _ -> transport }
        assertNotSame(first, next)
    }

    @Test fun cancellingAQueuedDownloadLeavesTheActiveExchangeAndTransportIntact() = runTest {
        val pool = DalappConnectionPool<Transport>(backgroundScope)
        val download = DalappConnectionPool.Lane.DOWNLOAD
        val started = CompletableDeferred<Transport>()
        val release = CompletableDeferred<Unit>()
        val active = async {
            pool.use(device, download, ::Transport) { transport, _ ->
                started.complete(transport)
                release.await()
                transport
            }
        }
        val first = started.await()
        var dispatched = false
        val waiter = async {
            pool.use(device, download, ::Transport) { transport, _ ->
                dispatched = true
                transport
            }
        }
        testScheduler.runCurrent()
        assertFalse(waiter.isCompleted)
        waiter.cancelAndJoin()
        assertFalse(dispatched)
        assertFalse(first.closed)
        release.complete(Unit)
        assertSame(first, active.await())
        assertSame(first, pool.use(device, download, ::Transport) { transport, _ -> transport })
    }

    @Test fun cancellingTheActiveExchangeRebindsAQueuedRequestBeforeDispatch() = runTest {
        val pool = DalappConnectionPool<Transport>(backgroundScope)
        val started = CompletableDeferred<Transport>()
        val active = async {
            pool.use(device, chat, ::Transport) { transport, _ ->
                started.complete(transport)
                awaitCancellation()
            }
        }
        val first = started.await()
        var dispatched = 0
        val waiter = async {
            pool.use(device, chat, ::Transport) { transport, _ ->
                dispatched++
                transport
            }
        }
        testScheduler.runCurrent()
        active.cancelAndJoin()
        val rebound = waiter.await()
        assertTrue(first.closed)
        assertEquals(1, dispatched)
        assertNotSame(first, rebound)
        assertSame(rebound, pool.use(device, chat, ::Transport) { transport, _ -> transport })
    }

    @Test fun explicitInvalidationRejectsAQueuedRequestInsteadOfRebindingIt() = runTest {
        val pool = DalappConnectionPool<Transport>(backgroundScope)
        val started = CompletableDeferred<Transport>()
        val release = CompletableDeferred<Unit>()
        val active = async {
            runCatching {
                pool.use(device, chat, ::Transport) { transport, _ ->
                    started.complete(transport)
                    release.await()
                }
            }
        }
        started.await()
        val waiter = async {
            runCatching { pool.use(device, chat, ::Transport) { _, _ -> error("must not dispatch") } }
        }
        testScheduler.runCurrent()
        pool.invalidate { it.sshId == device.sshId }
        release.complete(Unit)
        val activeResult = active.await()
        assertTrue(activeResult.exceptionOrNull() is IOException)
        assertTrue(waiter.await().exceptionOrNull() is IOException)
    }

    @Test fun longChatDoesNotQueueWritesAndOldChatCannotEscapeRetirement() = runTest {
        val pool = DalappConnectionPool<Transport>(backgroundScope)
        val started = CompletableDeferred<Transport>()
        val release = CompletableDeferred<Unit>()
        val poll = async {
            runCatching {
                pool.use(device, chat, ::Transport) { transport, _ ->
                    started.complete(transport)
                    release.await()
                    "old snapshot"
                }
            }
        }
        val chatTransport = started.await()
        val writer = pool.use(device, rpc, ::Transport) { transport, _ -> transport }
        assertNotSame(chatTransport, writer)
        assertSame(chatTransport.session, writer.session)
        val deployed = CompletableDeferred<Unit>()
        val upgrade = async {
            pool.exclusive(device.sshId) {
                assertTrue(chatTransport.closed)
                assertTrue(writer.closed)
                deployed.complete(Unit)
            }
        }
        testScheduler.runCurrent()
        assertFalse(deployed.isCompleted)
        assertTrue(runCatching { pool.use(device, chat, ::Transport) { _, _ -> Unit } }.isFailure)
        release.complete(Unit)
        assertTrue(poll.await().isFailure)
        upgrade.await()
        assertTrue(deployed.isCompleted)
        assertNotSame(chatTransport, pool.use(device, chat, ::Transport) { transport, _ -> transport })
    }

    @Test fun dalappBindingDoesNotUseAssistantConsentOrWorkspaceMetadata() {
        val config = SshEnvironmentConfig(id = "ssh", name = "VPS", host = "vps.example", username = "user", password = "old")
        val allowed = config.copy(assistantHostKey = "SHA256:${"A".repeat(43)}", assistantIds = setOf("assistant"),
            updatedAt = 23L, name = "renamed", remoteRootDir = "/workspace")
        assertEquals(config.dalappBinding(), allowed.dalappBinding())
        assertNotEquals(config.dalappBinding(), allowed.copy(password = "new").dalappBinding())
        assertNotEquals(config.dalappBinding(), allowed.copy(port = 2222).dalappBinding())
    }

    @Test fun protocolRequiresAnExplicitNumericCurrentVersionEvenForRejections() {
        fun reply(version: JsonPrimitive?) = buildJsonObject {
            put("ok", JsonPrimitive(false))
            put("error", JsonPrimitive("AUTH"))
            if (version != null) put("version", version)
        }
        for (wrong in listOf(null, JsonPrimitive(1), JsonPrimitive(HostWire.VERSION.toString()), JsonPrimitive(true))) {
            assertThrows(IOException::class.java) { decodeDalappReply(reply(wrong)) }
        }
        assertEquals("AUTH", decodeDalappReply(reply(JsonPrimitive(HostWire.VERSION))).error)
    }

    @Test fun pendingOrUnreadablePairingStoreIsNotTreatedAsFirstUse() {
        val directory = tmp.newFolder()
        val file = File(directory, "pairings.json")
        assertTrue(pairingFileAbsent(file))
        assertFalse(pairingFileAbsent(tmp.newFolder("directory-at-file-path")))
        File(directory, "pairings.json.new").writeText("truncated")
        assertFalse(pairingFileAbsent(file))
        assertThrows(IOException::class.java) { pairingFileAbsent(File(directory, "missing/pairings.json")) }
    }

    @Test fun protocolSixPairingRosterStillOpens() {
        // Frozen protocol-6 pairing: the cached roster carried a command grant that no longer exists.
        val saved = """[{"sshId":"ssh","endpoint":"e","key":"k","serverId":"s","token":"t","name":"VPS","paired":true,
            "grants":{},"user":null,"roster":[{"id":"a","name":"A","modelId":"m","mode":"ASK","active":null,
            "identity":"","soul":"","commands":{"scope":"OFF","approval":"ASK","revision":0},"revision":0,
            "pendingContinuations":0}],"extensions":{},"memory":null}]"""
        val pairing = decodePairings(saved).single()
        assertTrue(pairing.paired)
        assertEquals(listOf("a"), pairing.roster.map { it.id })
    }
}
