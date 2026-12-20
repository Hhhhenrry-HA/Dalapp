package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.ToolNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

class DeliverResponseTimelineTest {

    @Test
    fun preludeFoldsToSingleRowAndSucceededDeliverySeparatesFromToolSteps() {
        val user = AgentMessage(role = MessageRole.USER, content = "Explain")
        val prelude = DeliverResponseProtocol.buildPreludeMessages(random = Random(1), callPrefix = "tl123456", now = 1000L)
        val deliverCall = ToolCall(
            id = "del_1",
            name = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            argumentsJson = """{"body":"## Result\n\nSeparated main reply."}""",
        )
        val assistant = AgentMessage(role = MessageRole.ASSISTANT, content = "", toolCalls = listOf(deliverCall))
        val receipt = AgentMessage(
            role = MessageRole.TOOL,
            toolCallId = "del_1",
            toolName = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            toolStatus = ToolOutcomeStatus.SUCCEEDED,
            content = DeliverResponseProtocol.DELIVERY_RECEIPT,
        )

        val timeline = ToolTimeline(listOf(user) + prelude + listOf(assistant, receipt))
        assertEquals(listOf(user, prelude[0], assistant), timeline.rows)
        assertNotNull(timeline.prelude(prelude[0]))
        for (id in prelude.map { it.id }) {
            assertEquals(prelude[0].id, timeline.anchor(id))
        }
        assertEquals("## Result\n\nSeparated main reply.", timeline.deliveredBody(assistant))
        assertNull(timeline.completedReply(turnFinished = false))
        assertEquals(ReplyMarker(assistant.id, checkNotNull(timeline.deliveredBody(assistant)).length),
            timeline.completedReply(turnFinished = true))
        assertNull(timeline.activity(assistant, generating = false, runningId = null, waitingId = null))
    }

    @Test
    fun siblingToolsRemainVisibleWhileSucceededDeliveryMovesToMainBody() {
        val readCall = ToolCall(id = "r1", name = ToolNames.READ, argumentsJson = """{"path":"README.md"}""")
        val deliverCall = ToolCall(
            id = "d1",
            name = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            argumentsJson = """{"body":"Read complete."}""",
        )
        val assistant = AgentMessage(role = MessageRole.ASSISTANT, content = "", toolCalls = listOf(readCall, deliverCall))
        val readReceipt = AgentMessage(
            role = MessageRole.TOOL,
            toolCallId = "r1",
            toolName = ToolNames.READ,
            toolStatus = ToolOutcomeStatus.SUCCEEDED,
            content = "ok",
        )
        val deliverReceipt = AgentMessage(
            role = MessageRole.TOOL,
            toolCallId = "d1",
            toolName = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            toolStatus = ToolOutcomeStatus.SUCCEEDED,
            content = DeliverResponseProtocol.DELIVERY_RECEIPT,
        )

        val timeline = ToolTimeline(listOf(assistant, readReceipt, deliverReceipt))
        assertEquals("Read complete.", timeline.deliveredBody(assistant))
        val activity = timeline.activity(assistant, generating = false, runningId = null, waitingId = null)
        assertNotNull(activity)
        assertEquals(listOf(ToolNames.READ), activity!!.steps.map { it.name })
    }

    @Test
    fun nonSucceededDeliveryStaysInToolActivityWithAccurateStatus() {
        val deliverCall = ToolCall(
            id = "d_fail",
            name = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            argumentsJson = """{"body":"Should not be shown as delivered"}""",
        )
        val assistant = AgentMessage(role = MessageRole.ASSISTANT, content = "", toolCalls = listOf(deliverCall))
        val failedReceipt = AgentMessage(
            role = MessageRole.TOOL,
            toolCallId = "d_fail",
            toolName = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            toolStatus = ToolOutcomeStatus.FAILED,
            content = """{"ok":false,"error":"failed"}""",
        )

        val failedTimeline = ToolTimeline(listOf(assistant, failedReceipt))
        assertNull(failedTimeline.deliveredBody(assistant))
        assertNull(failedTimeline.completedReply(turnFinished = true))
        val failedActivity = failedTimeline.activity(assistant, generating = false, runningId = null, waitingId = null)
        assertNotNull(failedActivity)
        assertEquals(listOf(ToolOutcomeStatus.FAILED), failedActivity!!.steps.map { it.status })

        val runningTimeline = ToolTimeline(listOf(assistant))
        assertNull(runningTimeline.deliveredBody(assistant))
        val runningActivity = runningTimeline.activity(assistant, generating = true, runningId = "d_fail", waitingId = null)
        assertEquals(listOf(ToolOutcomeStatus.RUNNING), runningActivity!!.steps.map { it.status })
        val unconfirmedActivity = runningTimeline.activity(assistant, generating = false, runningId = null, waitingId = null)
        assertEquals(listOf(ToolOutcomeStatus.UNCONFIRMED), unconfirmedActivity!!.steps.map { it.status })
    }
}
