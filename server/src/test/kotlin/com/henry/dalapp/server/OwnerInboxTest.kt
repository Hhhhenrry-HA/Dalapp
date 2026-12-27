package com.henry.dalapp.server

import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class OwnerInboxTest {
    private fun id() = UUID.randomUUID().toString()
    private var now = 0L
    private val inbox = OwnerInbox { now }
    private val target = OwnerHome(id(), "phone", id(), phone = true)
    private val poll = HostRequest(OwnerActions.POLL, id(), id(), ownerFrame = OwnerFrame(homes = listOf(target)))
    private val send = HostRequest("send", assistantId = id(), runId = id(), text = "question", history = HostHistoryRequest(epoch = id()))
    private val call = HostRequest(OwnerActions.CALL, ownerFrame = OwnerFrame.call(target, send))
    private fun answer(frame: OwnerFrame) = poll.copy(action = OwnerActions.RESULT,
        ownerFrame = frame.answer(HostReply(true, serverId = target.server, run = HostRun(send.runId, "RUNNING"))))

    @Test(timeout = 5000) fun onlyOnePollTakesAWriteAndOnlyItsMatchingReceiptReturns() = runBlocking {
        val first = async(start = CoroutineStart.UNDISPATCHED) { inbox.phone(poll) { true } }
        val pending = async(start = CoroutineStart.UNDISPATCHED) { inbox.local(call) }
        val taken = checkNotNull(first.await().ownerFrame)
        assertEquals(send, taken.operation())
        val second = async(start = CoroutineStart.UNDISPATCHED) { inbox.phone(poll) { true } }
        assertFalse(second.isCompleted)
        assertEquals("AUTH", inbox.phone(answer(taken)) { false }.error)
        assertEquals("STALE", inbox.phone(answer(taken.copy(access = id()))) { true }.error)
        assertTrue(inbox.phone(answer(taken)) { true }.ok)
        assertEquals(send.runId, pending.await().ownerFrame!!.response().run?.id)
        assertEquals("STALE", inbox.phone(answer(taken)) { true }.error)
        inbox.retire()
        assertNull(second.await().ownerFrame)
        assertEquals("AUTH", inbox.local(call).error)
    }

    @Test(timeout = 5000) fun expiryDoesNotReplayAQueuedWriteOrAcceptARetiredReceipt() = runBlocking {
        val first = async(start = CoroutineStart.UNDISPATCHED) { inbox.phone(poll) { true } }
        val one = async(start = CoroutineStart.UNDISPATCHED) { inbox.local(call) }
        val taken = checkNotNull(first.await().ownerFrame)
        val two = async(start = CoroutineStart.UNDISPATCHED) { inbox.local(call) }
        now += 31_000_000_000L
        assertEquals("OFFLINE", inbox.local(HostRequest(OwnerActions.HOMES)).error)
        val resumed = async(start = CoroutineStart.UNDISPATCHED) { inbox.phone(poll) { true } }
        assertFalse(resumed.isCompleted)
        assertEquals(OwnerActions.UNKNOWN, one.await().error)
        assertEquals(OwnerActions.UNKNOWN, two.await().error)
        assertEquals("STALE", inbox.phone(answer(taken)) { true }.error)
        inbox.retire()
        resumed.await()
        Unit
    }

    @Test fun privateChatCannotCarryASecondIdentityOrManagementPayload() = runBlocking {
        val select = HostRequest(HOST_SELECT_MODEL, assistantId = id(), modelId = id(), modelGrant = HostModelGrant(id(), 1), revision = 1)
        assertTrue(select.ownerChatAllowed())
        val guest = ClientGrant(id(), "guest", id(), mapOf(select.assistantId to ClientRights(send = true)))
        assertFalse(guest.permits(select))
        for (invalid in listOf(select.copy(assistantId = ""), send.copy(serverId = id()), send.copy(token = id()),
                send.copy(ownerFrame = OwnerFrame()), send.copy(groupId = id()), send.copy(defaultModel = HostDefaultModel()),
                HostRequest(HOST_UNPAIR), HostRequest("sync"), HostRequest(OwnerActions.HOMES))) {
            val frame = OwnerFrame(access = target.access, payload = HostWire.json.encodeToJsonElement(invalid).jsonObject)
            assertEquals("FORBIDDEN", inbox.local(call.copy(ownerFrame = frame)).error)
        }
    }
}
