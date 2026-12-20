package com.henry.dalapp.storage

import com.henry.dalapp.host.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class SharedMemorySyncTest {
    private val allow = ServiceGrant(1, "granted")
    private val remove = allow.change(null)
    private val edited = MemoryDelta(mapOf("a.md" to "A"), mapOf("a.md" to "B"))
    private val encoded = HostWire.json.encodeToString(edited)

    @Test fun revocationReturnsPendingDocumentsBeforeErasureAndNeverSendsPhoneDocuments() = runTest {
        var merged = false
        var acked = false
        synchronizeMemory(remove, { error("No outgoing snapshot") }, { base, incoming ->
            assertEquals(edited, MemoryDelta(base, incoming))
            merged = true
            mapOf("local.md" to "not sent")
        }) { req ->
            assertFalse(req.approved)
            assertNull(req.memory)
            when (req.action) {
                "memoryPull" -> HostReply(true, changeToken = "9", revision = 2,
                    memory = MemoryPage.slice(encoded, 0, contentDigest(encoded)))
                "memoryAck" -> {
                    assertTrue(merged)
                    assertEquals("9", req.changeToken)
                    acked = true
                    HostReply(true, changeToken = "10", revision = 2)
                }
                else -> error("Unexpected transfer")
            }
        }
        assertTrue(acked)
    }

    @Test fun interruptedLocalSaveDoesNotAcknowledgeTheRemoteDelta() = runTest {
        var calls = 0
        val result = runCatching {
            synchronizeMemory(remove, { error("No snapshot") }, { _, _ -> throw java.io.IOException() }) { req ->
                assertEquals("memoryPull", req.action)
                calls++
                HostReply(true, changeToken = "9", revision = 2, memory = MemoryPage.slice(encoded, 0, contentDigest(encoded)))
            }
        }
        assertTrue(result.exceptionOrNull() is java.io.IOException)
        assertEquals(1, calls)
    }

    @Test fun largeSnapshotSpansFramesWithoutSplittingUnicodeAndUnchangedContentIsNotSent() = runTest {
        val prefix = encodeSharedMemory(mapOf("a.md" to "")).indexOf(":\"") + 2
        val docs = mapOf("a.md" to "a".repeat(MemoryPage.PAGE - prefix - 1) + "🚀项目")
        val expected = encodeSharedMemory(docs)
        val digest = contentDigest(expected)
        val transfer = MemoryTransfer(digest, MemoryPage.MAX)
        var received: String? = null
        var parts = 0
        repeat(2) {
            synchronizeMemory(allow, { docs }, { _, _ -> error("No remote changes") }) { request ->
                when (request.action) {
                    "memoryPull" -> HostReply(true, revision = 1, changeToken = "1",
                        memory = MemoryPage(digest = if (received == null) "" else digest))
                    "memoryPush" -> {
                        parts++
                        val page = checkNotNull(request.memory)
                        assertEquals(page.data, page.data.encodeToByteArray().decodeToString())
                        received = transfer.accept(page)
                        HostReply(true, revision = 1, changeToken = if (page.more) "1" else "2")
                    }
                    else -> error("Unexpected transfer")
                }
            }
        }
        assertEquals(2, parts)
        assertEquals(expected, received)
    }
}
