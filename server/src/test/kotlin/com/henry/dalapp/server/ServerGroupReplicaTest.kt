package com.henry.dalapp.server

import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.GroupProfile
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.host.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

class ServerGroupReplicaTest {
    @get:Rule val folder = TemporaryFolder()
    private fun id() = UUID.randomUUID().toString()

    @Test fun `interleaved pages stay private until commit and either member can finish first`() = runTest {
        val root = folder.newFolder().toPath()
        val a = id()
        val b = id()
        val now = 1_000L
        val store = ServerStore(root)
        val server = store.config().serverId
        assertTrue(store.create(HostAssistant(a, "A", "model")))
        assertTrue(store.create(HostAssistant(b, "B", "model")))
        val members = listOf(GroupMember(HostedId(server, a).key, "A", "VPS"), GroupMember(HostedId(server, b).key, "B", "VPS"))
        val events = listOf(GroupEvent(profile = GroupProfile("Group", members))) +
            List(MAX_GROUP_REPLICA_PAGE_EVENTS + 1) { GroupEvent(text = "Message $it") }
        val thread = GroupThread(id(), events)
        val prepared = prepareGroupReplica(thread)
        var pages = 0
        var peer: HostGroupRef? = null
        val ref = prepared.sync(server, a) { req ->
            val reply = store.syncGroupReplica(a, req, now)
            if (req.action == HOST_GROUP_REPLICA_PAGE) {
                assertTrue(reply.ok)
                assertEquals(reply, store.syncGroupReplica(a, req, now)) // Lost page acknowledgement.
                assertTrue(store.authorizedGroups(a, now).isEmpty())
                assertNull(store.groupReplicaConfirmedAt(a, thread.id, now))
                assertNull(store.authorizedGroup(a, checkNotNull(req.groupRef), now))
                if (pages++ == 0) {
                    peer = prepared.sync(server, b) { store.syncGroupReplica(b, it, now) }
                    assertNull(store.authorizedGroup(a, checkNotNull(peer), now))
                    assertEquals(thread, store.authorizedGroup(b, checkNotNull(peer), now))
                }
            }
            reply
        }
        assertTrue(pages > 1)
        assertEquals(ref, peer)
        assertEquals(listOf(thread), store.authorizedGroups(a, now))
        assertEquals(listOf(thread), store.authorizedGroups(b, now))
        store.close()
        ServerStore(root).use { reopened ->
            val next = thread.copy(events = thread.events + GroupEvent(text = "Only delta"))
            val sent = mutableListOf<GroupEvent>()
            val nextRef = syncGroupReplica(next, server, b) { req ->
                sent += req.groupReplicaPage?.events.orEmpty()
                assertEquals(listOf(thread), reopened.authorizedGroups(b, now))
                val reply = reopened.syncGroupReplica(b, req, now + 1)
                if (req.action == HOST_GROUP_REPLICA_COMMIT) assertEquals(reply, reopened.syncGroupReplica(b, req, now + 1))
                reply
            }
            assertEquals(next.events.takeLast(1), sent)
            assertNull(reopened.authorizedGroup(a, nextRef, now))
            assertEquals(listOf(next), reopened.authorizedGroups(b, now))
            assertEquals(now, reopened.groupReplicaConfirmedAt(a, thread.id, now + 1))
            assertEquals(now + 1, reopened.groupReplicaConfirmedAt(b, thread.id, now + 1))
            assertNull(reopened.groupReplicaConfirmedAt(b, thread.id, now + 8L * 24 * 60 * 60 * 1000))
            assertTrue(reopened.authorizedGroups(b, now + 8L * 24 * 60 * 60 * 1000).isEmpty())
        }
    }

    @Test fun `a transcript larger than the frame resumes after a lost page acknowledgement and restart`() = runTest {
        val root = folder.newFolder().toPath()
        val owner = id()
        val store = ServerStore(root)
        val server = store.config().serverId
        assertTrue(store.create(HostAssistant(owner, "A", "model")))
        val member = GroupMember(HostedId(server, owner).key, "A", "VPS")
        val text = "群".repeat(160_000)
        val events = listOf(GroupEvent(profile = GroupProfile("Room", listOf(member)))) + List(8) { GroupEvent(text = text) }
        val thread = GroupThread(id(), events)
        var acknowledged = 0
        store.use {
            val interrupted = runCatching {
                syncGroupReplica(thread, server, owner) { req ->
                    val reply = store.syncGroupReplica(owner, req)
                    if (req.action == HOST_GROUP_REPLICA_PAGE) {
                        acknowledged = checkNotNull(reply.groupReplicaCursor).through
                        throw java.io.IOException()
                    }
                    reply
                }
            }
            assertTrue(interrupted.exceptionOrNull() is java.io.IOException)
            assertTrue(acknowledged in 1 until events.size)
            assertTrue(store.authorizedGroups(owner).isEmpty())
        }
        ServerStore(root).use { reopened ->
            val remaining = mutableListOf<String>()
            syncGroupReplica(thread, server, owner) { req ->
                req.groupReplicaPage?.events?.mapTo(remaining) { it.id }
                reopened.syncGroupReplica(owner, req)
            }
            assertEquals(events.drop(acknowledged).map { it.id }, remaining)
            assertEquals(thread, reopened.authorizedGroups(owner).single())
        }
    }

    @Test fun `revoke is idempotent and fenced until a rejoin or a new generation`() = runTest {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val server = store.config().serverId
            val a = id()
            val b = id()
            assertTrue(store.create(HostAssistant(a, "A", "model")))
            assertTrue(store.create(HostAssistant(b, "B", "model")))
            val ma = GroupMember(HostedId(server, a).key, "A", "VPS")
            val mb = GroupMember(HostedId(server, b).key, "B", "VPS")
            val profile = GroupProfile("Group", listOf(ma, mb))
            val thread = GroupThread(id(), listOf(GroupEvent(profile = profile), GroupEvent(text = "Original")))
            suspend fun sync(owner: String, value: GroupThread) = syncGroupReplica(value, server, owner) {
                store.syncGroupReplica(owner, it)
            }
            store.deleteGroup(a, thread.id) // No grant or in-flight handshake: future legitimate join is unaffected.
            val old = sync(a, thread)
            sync(b, thread)
            store.deleteGroup(a, thread.id)
            store.deleteGroup(a, thread.id)
            assertNull(store.authorizedGroup(a, old))
            assertEquals(listOf(thread), store.authorizedGroups(b))
            assertEquals("NOT_FOUND", runCatching { sync(a, thread) }.exceptionOrNull().let { (it as HostGroupSyncFailure).code })
            val rejoined = thread.copy(events = thread.events + GroupEvent(profile = profile.copy(members = listOf(mb))) + GroupEvent(profile = profile))
            sync(a, rejoined)
            store.deleteGroup(a, thread.id)
            store.deleteGroup(b, thread.id)
            assertTrue(store.authorizedGroups(b).isEmpty())
            val reset = thread.copy(events = listOf(GroupEvent(profile = profile)))
            sync(a, reset)
            assertEquals(listOf(reset), store.authorizedGroups(a))
            assertEquals("STALE_GROUP_HISTORY", runCatching { sync(b, thread) }.exceptionOrNull().let { (it as HostGroupSyncFailure).code })
        }
    }
}
