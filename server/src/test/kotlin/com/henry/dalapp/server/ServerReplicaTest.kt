package com.henry.dalapp.server

import com.henry.dalapp.host.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServerReplicaTest {
    @get:Rule val tmp = TemporaryFolder()
    private val pull = HostRequest("memoryPull", approved = true, revision = 1)
    private val path = "项目/一起.md"
    private fun push(token: String, body: String): HostRequest {
        val text = encodeSharedMemory(mapOf(path to body))
        return pull.copy(action = "memoryPush", changeToken = token, memory = MemoryPage.slice(text, 0, contentDigest(text)))
    }

    @Test fun offlineEditsSurviveRestartAndRevocationClosesOldToolsBeforeAcknowledgment() = runBlocking {
        val root = tmp.newFolder().toPath()
        ServerStore(root).use { store ->
            val replica = ServerReplica(store) { fail() }
            assertNull(replica.access())
            val base = replica.request(pull)
            val granted = replica.request(push(base.changeToken, "A"))
            assertTrue(granted.ok)
            val files = checkNotNull(replica.access()).files
            assertTrue(files.editDocument(path, "B") { it == "A" })
            assertEquals("STALE", replica.request(push(granted.changeToken, "C")).error)
            assertEquals("B", files.readDocument(path))
        }
        ServerStore(root).use { store ->
            var revoked = false
            val replica = ServerReplica(store) { revoked = true }
            val access = checkNotNull(replica.access())
            assertTrue(access.pending)
            assertEquals("B", access.files.readDocument(path))
            val remove = pull.copy(revision = 2, approved = false)
            val frozen = replica.request(remove)
            assertTrue(revoked)
            assertNull(replica.access())
            assertTrue(runCatching { access.files.readDocument(path) }.isFailure)
            val delta = HostWire.json.decodeFromString<MemoryDelta>(checkNotNull(frozen.memory).data)
            assertEquals(mapOf(path to "A"), delta.base)
            assertEquals(mapOf(path to "B"), delta.incoming)
            assertEquals(frozen.memory, replica.request(remove).memory)
            assertEquals("STALE", replica.request(push(frozen.changeToken, "C")).error)
            assertTrue(replica.request(remove.copy(action = "memoryAck", changeToken = frozen.changeToken)).ok)
            assertTrue(store.replica().item!!.current().isEmpty())
            assertNull(ServerReplica(store) {}.access())
        }
    }

    @Test fun partialOrInvalidUploadNeverReplacesLiveFiles() = runBlocking {
        ServerStore(tmp.newFolder().toPath()).use { store ->
            val replica = ServerReplica(store) {}
            val granted = replica.request(push(replica.request(pull).changeToken, "before"))
            val stale = push(granted.changeToken, "after")
            val part = checkNotNull(stale.memory)
            assertTrue(replica.request(stale.copy(memory = part.copy(more = true))).ok)
            assertEquals("before", replica.access()!!.files.readDocument(path))
            val text = encodeSharedMemory(mapOf("../escape.md" to "no"))
            assertEquals("INVALID", replica.request(stale.copy(memory = MemoryPage.slice(text, 0, contentDigest(text)))).error)
            assertEquals("before", replica.access()!!.files.readDocument(path))
        }
    }
}
