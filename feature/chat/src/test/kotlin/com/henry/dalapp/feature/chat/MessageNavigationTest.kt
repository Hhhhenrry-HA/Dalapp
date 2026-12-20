package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessageNavigationTest {
    private val saved = ReadingPosition("old", 0, 0, false, ReplyMarker("old", 42))

    @Test fun onlyTheCompletedTurnCanAnnounceAReplyEvenWhenItsLastRowDoesNotChange() {
        val answer = AgentMessage(role = MessageRole.ASSISTANT, content = "result")
        assertNull(ToolTimeline(listOf(answer.copy(isStreaming = true))).completedReply(turnFinished = true))
        val committed = ToolTimeline(listOf(answer))
        assertNull(committed.completedReply(turnFinished = false))
        assertEquals(ReplyMarker(answer.id, answer.content.length), committed.completedReply(turnFinished = true))
        val draft = AgentMessage(role = MessageRole.ASSISTANT, content = "next", isStreaming = true)
        assertNull(committed.withDraft(draft).completedReply(turnFinished = true))
    }

    @Test fun progressAndInterruptedTextNeverExposeAnOlderAnswerAsNew() {
        val previous = AgentMessage(role = MessageRole.ASSISTANT, content = "previous")
        val question = AgentMessage(role = MessageRole.USER, content = "question")
        val progress = AgentMessage(role = MessageRole.ASSISTANT, content = "progress",
            toolCalls = listOf(ToolCall(id = "call", name = "read", argumentsJson = "{}")))
        val partial = AgentMessage(role = MessageRole.ASSISTANT, content = "partial")
        val turn = listOf(previous, question)
        assertNull(ToolTimeline(turn).completedReply(turnFinished = true))
        assertNull(ToolTimeline(turn + progress).completedReply(turnFinished = false))
        assertNull(ToolTimeline(turn + progress).completedReply(turnFinished = true))
        for (failed in listOf(false, true)) {
            val notice = AgentMessage(role = MessageRole.NOTICE, isError = failed)
            assertNull(ToolTimeline(turn + partial + notice).completedReply(turnFinished = true))
        }
    }

    @Test fun openingFromDrawerOverridesEvenAnOldFirstMessageMark() {
        assertNull(readingAnchor(saved, true, 0))
        assertNull(readingAnchor(saved.copy(index = 5000), true, 5000))
    }

    @Test fun previouslyAtBottomStaysAtBottomWhenNewMessagesArrive() {
        assertNull(readingAnchor(saved.copy(atEnd = true), false, 0))
    }

    @Test fun missingAnchorDoesNotFallBackToAnUnrelatedIndex() {
        assertNull(readingAnchor(saved, false, -1))
        assertNull(readingAnchor(null, false, -1))
    }

    @Test fun returningFromSettingsPreservesDeliberateReadingPosition() {
        assertEquals(37, readingAnchor(saved, false, 37))
    }
}
