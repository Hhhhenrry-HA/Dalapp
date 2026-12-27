package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.UpdateProfileTool
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.session.TaskAlerts
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalPhoneTurnsTest {
    private val alerts = object : TaskAlerts {
        override fun localApprovalRequested(sessionId: String, requestId: String) = Unit
        override fun localApprovalResolved(sessionId: String, requestId: String) = Unit
        override fun localCompleted(sessionId: String, runId: String) = error("Not expected")
        override fun localFailed(sessionId: String, runId: String) = error("Not expected")
    }

    @Test fun phoneAndDesktopCanOnlyResolveTheExactCurrentCardOnce() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val chat = ChatRun("owner", "note", ordinary = true)
            val runs = MutableStateFlow(mapOf(chat.id to chat))
            val transport = LocalPhoneTurns(runs) { error("Unexpected send") }
            fun ask(tool: String) = async(start = CoroutineStart.UNDISPATCHED) {
                chat.awaitApproval(ToolCall("reused", tool, "{}", providerId = "hidden"), null, alerts)
            }
            val waiting = ask(ToolNames.WRITE)
            val first = chat.pending.value!!
            val private = transport.live(chat.id, "desk", false).first()!!.run
            assertEquals("APPROVAL", private.status)
            assertNull(private.approvalCall)
            assertTrue(private.approvalId.isEmpty())
            val card = transport.live(chat.id, "desk", true).first()!!.run
            assertNotNull(card.approvalCall)
            assertNull(card.approvalCall?.providerId)
            val approve = HostRequest("approve", assistantId = chat.id, runId = card.id, approvalId = card.approvalId, approved = true)
            assertTrue(transport.control("desk", approve).ok)
            assertFalse(chat.resolveApproval(first, false))
            assertTrue(waiting.await().approved)
            val second = ask(ToolNames.WRITE)
            assertFalse(transport.control("desk", approve).ok)
            assertFalse(transport.control("desk", approve.copy(approved = false, text = "x".repeat(501))).ok)
            assertTrue(transport.control("desk", approve.copy(approvalId = transport.live(chat.id, "desk", true).first()!!.run.approvalId,
                approved = false, text = "用 b.txt")).ok)
            assertEquals("用 b.txt", second.await().note)
            val third = ask(ToolNames.WRITE)
            assertTrue(chat.resolveApproval(chat.pending.value!!, false))
            assertFalse(third.await().approved)
            val sensitive = ask(UpdateProfileTool.TOOL_NAME)
            val shown = transport.live(chat.id, "desk", true).first()!!.run
            assertNull(shown.approvalCall)
            assertTrue(shown.approvalId.isBlank())
            assertFalse(transport.control("desk", approve.copy(approvalId = chat.pending.value!!.id)).ok)
            sensitive.cancelAndJoin()
            val job = Job()
            val later = ChatRun(chat.id, "next", ordinary = true).apply { this.job = job }
            runs.value = mapOf(chat.id to later)
            val stop = HostRequest("stop", assistantId = chat.id, runId = chat.runId)
            assertFalse(transport.control("desk", stop).ok)
            assertTrue(job.isActive)
            assertTrue(transport.control("desk", stop.copy(runId = later.runId)).ok)
            assertTrue(job.isCancelled)
            val other = ChatRun(chat.id, "not a private reply")
            runs.value = mapOf(chat.id to other)
            assertEquals("", transport.live(chat.id, "desk", true).first()?.run?.id)
            assertFalse(transport.control("desk", stop.copy(runId = other.runId)).ok)
        } finally { Dispatchers.resetMain() }
    }
}
