package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.host.ToolTimeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phone-only reading rules on top of the shared pairing in core/host ToolTimelineTest. */
class ToolTimelineTest {
    private val call = ToolCall("id", ToolNames.READ, """{"path":"notes/persona.md"}""", "external")
    private val batch = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call), createdAt = 1000)
    private val result = AgentMessage(role = MessageRole.TOOL, toolCallId = "external",
        toolStatus = ToolOutcomeStatus.SUCCEEDED, createdAt = 1100)

    @Test fun visibleToolGroupReportsLatestPublicReceiptRatherThanTheGroupAnchor() {
        val read = batch.copy(toolCalls = listOf(call))
        val name = com.henry.dalapp.agent.IMAGE_GENERATE_TOOL_NAME
        val generated = batch.copy(id = "generate", toolCalls = listOf(ToolCall("draw", name, "{}"), ToolCall("hidden", name, "{}")))
        val image = MessageAttachment(kind = com.henry.dalapp.agent.AttachmentKind.IMAGE,
            name = "generated.png", mimeType = "image/png", localPath = "", sizeBytes = 123)
        val published = result.copy(id = "public-result", toolName = name, toolCallId = "draw", attachments = listOf(image))
        val hidden = published.copy(id = "hidden-result", toolCallId = "hidden", privateToTurn = true)
        val pending = published.copy(attachments = listOf(image.copy(awaitingReview = true)))
        val reviewing = listOf(generated, pending)
        val preview = ToolTimeline(reviewing)
        assertTrue(preview.activity(generated, false)!!.steps.first().receipt!!.attachments.isEmpty())
        assertNull(preview.formalTail(reviewing))
        val history = listOf(read, result, generated, published, hidden)
        val timeline = ToolTimeline(history)
        assertEquals(listOf(read), timeline.rows)
        assertEquals(FormalTail(read.id, published.id), timeline.formalTail(history))
        assertEquals(FormalTail(read.id, published.id), timeline.formalTail(history, emptySet()))
    }

    @Test fun toolProgressDoesNotReplaceTheLatestFormalMessageEvenWithVisibleProse() {
        val question = AgentMessage(role = MessageRole.USER, content = "Question")
        val history = listOf(question, batch.copy(content = "Checking"), result)
        val timeline = ToolTimeline(history)
        val tail = FormalTail(question.id, question.id)
        assertEquals(tail, timeline.formalTail(history))
        assertEquals(tail, timeline.formalTail(history, emptySet()))
    }

    @Test fun privateChatNeverPromotesPartialProseAfterAStop() {
        val partial = AgentMessage(role = MessageRole.ASSISTANT, content = "partial")
        val stop = AgentMessage(role = MessageRole.NOTICE)
        val issue = stop.copy(id = "error", isError = true, recovery = com.henry.dalapp.agent.ReplyRecovery(0, true))
        assertNull(ToolTimeline(listOf(stop, partial, issue), privateChat = true).completedReply(turnFinished = true))
    }

    @Test fun committedReadNamesItsFileButProvisionalArgumentsAndCommandTextStayOutOfTargets() {
        val step = ToolTimeline(listOf(batch, result)).activity(batch, false, null, null)!!.steps.single()
        assertEquals("persona.md", step.target())
        for (arg in listOf(call.copy(argumentsJson = "{\"path\":"), call.copy(name = ToolNames.SHELL))) {
            val draft = batch.copy(toolCalls = listOf(arg), isStreaming = true)
            val pending = ToolTimeline(listOf(draft)).activity(draft, true, null, null)!!.steps.single()
            assertEquals(ToolOutcomeStatus.PENDING, pending.status)
            assertNull(pending.target())
        }
    }
}
