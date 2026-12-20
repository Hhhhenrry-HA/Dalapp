package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostWire
import org.junit.Assert.*
import org.junit.Test

class HostedChatPagesTest {
    private val request = HostRequest("chat", assistantId = "assistant")
    private val assistant = HostAssistant(request.assistantId, "Assistant", "model")
    private fun message(sequence: Long) = AgentMessage("m$sequence", MessageRole.ASSISTANT)
    private fun page(first: Long, last: Long, later: Boolean = false, token: String = "token") = HostReply(
        true, assistants = listOf(assistant), messages = (first..last).map { message(it) },
        firstSequence = first, lastSequence = last, hasEarlier = first > 1, hasLater = later, changeToken = token,
    )
    private fun latest(reply: HostReply) = HostedChatPages().acceptTail(reply, assistant.id, latest = true)
    private fun HostedChatPages.ids() = history.map { it.row.id }

    @Test fun emptyChatSubscribesFromZeroWithoutCountingItsDraft() {
        val draft = message(1).copy(isStreaming = true)
        val empty = latest(HostReply(true, assistants = listOf(assistant), changeToken = "empty", draft = draft))
        assertTrue(empty.history.isEmpty())
        assertEquals(draft, empty.head?.draft?.row)
        assertEquals(request.copy(after = 0, changeToken = "empty", waitMillis = HostWire.MAX_WAIT_MILLIS),
            empty.tailRequest(request, latest = false, subscribe = true))
    }

    @Test fun reconnectContinuesTheConfirmedPrefixWithoutApplyingIntermediateActionState() {
        val original = latest(page(3, 4, token = "original").copy(draft = message(6)))
        val waiting = assistant.copy(active = HostRun("run", "APPROVAL", approvalId = "approval"))
        val partial = original.acceptTail(
            page(5, 6, later = true, token = "ignore").copy(assistants = listOf(waiting), draft = message(8)),
            assistant.id, latest = false,
        )
        assertEquals(listOf("m3", "m4", "m5", "m6"), partial.ids())
        assertEquals(original.head, partial.head)
        assertEquals(request.copy(after = 6), partial.tailRequest(request, latest = false, subscribe = false))
        val caughtUp = partial.acceptTail(
            page(7, 7, token = "final").copy(assistants = listOf(waiting), draft = message(8)), assistant.id, latest = false,
        )
        assertFalse(caughtUp.hasLater)
        assertEquals(7L, caughtUp.last)
        assertEquals(waiting, caughtUp.head?.assistant)
        assertEquals("m8", caughtUp.head?.draft?.row?.id)
        assertEquals("final", caughtUp.tailRequest(request, latest = false, subscribe = true).changeToken)
    }

    @Test fun olderHistoryMustBeAdjacentAndMustNotReplaceTheHead() {
        val loaded = latest(page(5, 7).copy(draft = message(8)))
        val older = loaded.prepend(page(1, 4).copy(draft = message(100), changeToken = "older"))
        assertEquals((1..7).map { "m$it" }, older.ids())
        assertFalse(older.hasEarlier)
        assertEquals(loaded.head, older.head)
        assertEquals(loaded.last, older.last)
        assertThrows(IllegalStateException::class.java) { loaded.prepend(page(1, 3)) }
        assertThrows(IllegalStateException::class.java) { loaded.prepend(page(1, 4).copy(lastSequence = 5)) }
        assertThrows(IllegalStateException::class.java) { loaded.prepend(page(1, 4).copy(assistants = listOf(assistant.copy(id = "other")))) }
    }

    @Test fun repeatedOrGappedDeltaCannotAdvanceTheCursorAndLatestCanReplaceTheWindow() {
        val loaded = latest(page(5, 7))
        assertThrows(IllegalStateException::class.java) { loaded.acceptTail(page(7, 8), assistant.id, latest = false) }
        assertThrows(IllegalStateException::class.java) { loaded.acceptTail(page(9, 10), assistant.id, latest = false) }
        assertEquals(7L, loaded.last)
        val reset = loaded.acceptTail(page(1, 2), assistant.id, latest = true)
        assertEquals(listOf("m1", "m2"), reset.ids())
        assertEquals(2L, reset.last)
    }
}
