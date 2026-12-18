package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ContextTokens
import com.henry.dalapp.agent.DeliverResponseConfig
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.LlmChatRequest
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.TokenUsage
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.EnvironmentStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextUsageTest {
    private val preset = ModelPreset(name = "test", model = "test", supportsTools = true)
    private val question = AgentMessage(role = MessageRole.USER, content = "question")
    private val reply = AgentMessage(role = MessageRole.ASSISTANT, content = "answer", usage = TokenUsage(promptTokens = 90))
    private val request = LlmChatRequest(preset, "system", listOf(question), conversationId = "chat")
    private val workspace = EnvironmentStatus("local", "local", EnvironmentKind.LOCAL_WORKSPACE, "/root", true)
    private val conversation = com.henry.dalapp.storage.ConversationSummary(
        "chat", "title", preset.id, preset.reasoningLevel, ApprovalMode.ASK, workspace.rootPath, false, 1L, 2L,
    )
    private val state = ChatUiState(currentConversation = conversation, messages = listOf(question, reply),
        activePreset = preset, workspaceStatus = workspace)
    private fun newInput() = ContextInput(conversation.id, state.messages, preset, state.settings, workspace, NextTurnPrelude())

    @Test fun previewAndSubmissionUseOneCompletePreludeOnlyWhenEnabledAndSupported() {
        val next = NextTurnPrelude()
        val enabled = DeliverResponseConfig(enabled = true)
        val tail = next.forRequest(enabled, preset)
        assertNotNull(DeliverResponseProtocol.matchPreludeAt(tail, 0))
        assertEquals(tail, next.forRequest(enabled, preset))
        assertTrue(next.forRequest(enabled.copy(enabled = false), preset).isEmpty())
        assertTrue(next.forRequest(enabled, preset.copy(supportsTools = false)).isEmpty())
        assertEquals(ContextTokens.estimate(request.copy(messages = listOf(question) + tail)), request.estimateWithTail(tail))
        assertTrue(request.estimateWithTail(tail) > request.estimateWithTail(emptyList()))
        assertEquals(listOf(question), request.messages)
    }

    @Test fun oldNumbersAreHiddenAsSoonAsTheSelectionOrCalculationChanges() {
        val input = newInput()
        val sample = checkNotNull(LastMainInput.completed(request, listOf(reply)))
        val reading = ContextDisplay(input, 130, sample, 90)
        assertEquals(ContextUsage.Ready(130, 90), reading.forState(state, input, sample))
        assertEquals(ContextUsage.Ready(130), reading.forState(state, input, null))
        val changes = listOf(
            state.copy(currentConversation = conversation.copy(id = "other-chat")),
            state.copy(activePreset = preset.copy(model = "other", contextLength = 500)),
            state.copy(activeReasoningLevel = ReasoningLevel.HIGH),
            state.copy(settings = state.settings.copy(personaPrompt = "new")),
            state.copy(messages = listOf(question)),
            state.copy(workspaceStatus = workspace.copy(rootPath = "/other")),
            state.copy(isGenerating = true),
        )
        changes.forEach { assertEquals(ContextUsage.Pending, reading.forState(it, input, sample)) }
        // An SSH credential, memory or tool change can leave all visible fields intact.
        assertEquals(ContextUsage.Pending, reading.forState(state, newInput(), sample))
        assertEquals(ContextUsage.Unavailable, ContextDisplay(input, null, null, null).forState(state, input, sample))
    }

    @Test fun editingNeverDisplaysMeasuredUsageOrAPartialDraftOnlyEstimate() {
        val ready = ContextUsage.Ready(130, 90)
        assertEquals(ready, ready.withDraft(0, editing = false))
        assertEquals(ContextUsage.Ready(130), ready.withDraft(0, editing = true))
        assertEquals(ContextUsage.Ready(155), ready.withDraft(25, editing = true))
        assertEquals(ContextUsage.Pending, ContextUsage.Pending.withDraft(25, editing = true))
        assertEquals(ContextUsage.Unavailable, ContextUsage.Unavailable.withDraft(25, editing = true))
    }
}
