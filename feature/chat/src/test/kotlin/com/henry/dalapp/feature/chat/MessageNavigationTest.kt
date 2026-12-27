package com.henry.dalapp.feature.chat

import com.henry.dalapp.host.ToolTimeline
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageNavigationTest {
    @Test fun onlyTheCompletedTurnCanAnnounceAReplyEvenWhenItsLastRowDoesNotChange() {
        val answer = AgentMessage(role = MessageRole.ASSISTANT, content = "result")
        assertNull(ToolTimeline(listOf(answer.copy(isStreaming = true))).completedReply(turnFinished = true))
        val committed = ToolTimeline(listOf(answer))
        assertNull(committed.completedReply(turnFinished = false))
        assertEquals(ReplyMarker(answer.id, answer.content.length), committed.completedReply(turnFinished = true))
        val draft = AgentMessage(role = MessageRole.ASSISTANT, content = "next", isStreaming = true)
        assertNull(committed.withDraft(draft).completedReply(turnFinished = true))
        val waiting = committed.withDraft(draft.copy(content = ""))
        assertEquals(listOf(answer), waiting.rows)
        assertNull(waiting.completedReply(turnFinished = true))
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

    @Test fun onlyUserScrollTowardHistoryOrSearchCanPauseFollowing() {
        for (userInput in listOf(true, false)) for (delta in listOf(-20f, 0f, 20f)) {
            val follow = TranscriptFollow()
            follow.scrolled(userInput, delta, atEnd = false)
            assertEquals(!(userInput && delta > 0f), follow.active)
        }
        val follow = TranscriptFollow()
        follow.search()
        assertNull(follow.target(25, canScrollForward = true, moving = false))
        follow.scrolled(userInput = true, consumedY = -10f, atEnd = false)
        assertFalse(follow.active)
        follow.scrolled(userInput = false, consumedY = -10f, atEnd = true)
        assertEquals(25, follow.target(26, canScrollForward = true, moving = false))
    }

    @Test fun oneReturnToLatestSurvivesToolMergesAndRepeatedGrowthOfTheSameReply() {
        val follow = TranscriptFollow()
        follow.scrolled(userInput = true, consumedY = 40f, atEnd = false)
        assertNull(follow.target(6, canScrollForward = true, moving = false))
        follow.latest()
        for (count in listOf(6, 7, 6, 6, 7, 7, 7, 8)) {
            assertNull(follow.target(count, canScrollForward = true, moving = true))
            assertEquals(count - 1, follow.target(count, canScrollForward = true, moving = false))
            assertNull(follow.target(count, canScrollForward = false, moving = false))
        }
    }

    @Test fun freshEntryAndSendingDoNotInheritAHistoryPause() {
        val previous = TranscriptFollow()
        previous.search()
        val next = TranscriptFollow()
        assertNull(next.target(0, canScrollForward = false, moving = false))
        assertEquals(11, next.target(12, canScrollForward = true, moving = false))
        previous.latest()
        assertEquals(12, previous.target(13, canScrollForward = true, moving = false))
    }
}
