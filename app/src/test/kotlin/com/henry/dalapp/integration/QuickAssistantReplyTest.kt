package com.henry.dalapp.integration

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ThoughtBlock
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class QuickAssistantReplyTest {
    private val question = AgentMessage(id = "panel-question", role = MessageRole.USER, content = "same question")
    private val oldQuestion = question.copy(id = "old-question")
    private val oldAnswer = AgentMessage(role = MessageRole.ASSISTANT, content = "old answer")
    private val panelAnswer = AgentMessage(role = MessageRole.ASSISTANT, content = "panel answer")

    @Test fun onlyTheExactSentQuestionCanRevealItsReply() {
        assertEquals(QuickAssistantReply.Waiting,
            quickAssistantReply(listOf(oldQuestion, oldAnswer), question.id))
        assertEquals(QuickAssistantReply.Waiting,
            quickAssistantReply(listOf(oldQuestion, oldAnswer, question), question.id))
        assertEquals(QuickAssistantReply.Text(panelAnswer.content),
            quickAssistantReply(listOf(oldQuestion, oldAnswer, question, panelAnswer,
                question.copy(id = "later-question"), oldAnswer.copy(id = "later-answer")), question.id))
        assertEquals(QuickAssistantReply.Unavailable,
            quickAssistantReply(listOf(question, question.copy(id = "later-question"), oldAnswer), question.id))
    }

    @Test fun toolPayloadsThoughtsAndStreamingPartialsAreNotAnswers() {
        val intermediate = AgentMessage(role = MessageRole.ASSISTANT, content = "before approval",
            thoughts = listOf(ThoughtBlock(text = "private thought")),
            toolCalls = listOf(ToolCall("call", "some_tool", "{}")))
        val receipt = AgentMessage(role = MessageRole.TOOL, content = "private tool result", toolCallId = "call")
        val partial = panelAnswer.copy(isStreaming = true)
        assertEquals(QuickAssistantReply.Waiting,
            quickAssistantReply(listOf(question, intermediate, receipt, partial), question.id))
        val failure = AgentMessage(role = MessageRole.NOTICE, content = "provider detail", isError = true)
        assertEquals(QuickAssistantReply.Unavailable,
            quickAssistantReply(listOf(question, intermediate, receipt, partial, failure), question.id))
    }

    @Test fun successfullyDeliveredBodyIsReadableButUnapprovedBodyIsNot() {
        val call = ToolCall("call", DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, """{"body":"approved answer"}""")
        val message = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call))
        val receipt = AgentMessage(role = MessageRole.TOOL, toolCallId = call.id,
            toolName = call.name, toolStatus = ToolOutcomeStatus.SUCCEEDED)
        assertEquals(QuickAssistantReply.Waiting,
            quickAssistantReply(listOf(question, message), question.id))
        assertEquals(QuickAssistantReply.Waiting,
            quickAssistantReply(listOf(question, message, receipt.copy(toolStatus = ToolOutcomeStatus.FAILED)), question.id))
        assertEquals(QuickAssistantReply.Text("approved answer"),
            quickAssistantReply(listOf(question, message, receipt), question.id))
    }
}
