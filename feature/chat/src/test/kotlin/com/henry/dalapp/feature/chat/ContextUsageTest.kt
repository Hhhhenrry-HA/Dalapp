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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextUsageTest {
    private val preset = ModelPreset(name = "test", model = "test", supportsTools = true)
    private val question = AgentMessage(role = MessageRole.USER, content = "question")
    private val reply = AgentMessage(role = MessageRole.ASSISTANT, content = "answer", usage = TokenUsage(promptTokens = 90))
    private val request = LlmChatRequest(preset, "system", listOf(question), conversationId = "chat")
    private val workspace = EnvironmentStatus("local", "local", EnvironmentKind.LOCAL_WORKSPACE, "/root", true)
    private val conversation = com.henry.dalapp.storage.ConversationSummary(
        "chat", "title", preset.id, preset.reasoningLevel, ApprovalMode.ASK, false, 1L, 2L, isAssistant = true,
    )
    private val state = ChatUiState(currentConversation = conversation, messages = listOf(question, reply),
        activePreset = preset, workspaceStatus = workspace)
    private fun newInput() = ContextInput(conversation.id, state.messages, preset, state.settings, workspace, NextTurnPrelude())

    @Test fun cacheCountsEachMainRequestOnceAndWeightsByInputEvenAcrossCompaction() {
        val toolStep = reply.copy(id = "step", content = "", usage = TokenUsage(900, 50, 810),
            toolCalls = listOf(com.henry.dalapp.agent.ToolCall("call", "shell", "{}")))
        val receipt = AgentMessage(role = MessageRole.TOOL, toolCallId = "call", toolName = "shell")
        val summary = AgentMessage(role = MessageRole.CHECKPOINT, usage = TokenUsage(800, 40, 600),
            compaction = com.henry.dalapp.agent.CompactionRecord(900, 50, 3))
        val answer = reply.copy(usage = TokenUsage(100, 20, 0))
        val history = listOf(question, toolStep, receipt, summary, answer) +
            DeliverResponseProtocol.buildPreludeMessages() +
            listOf(toolStep.copy(isStreaming = true), toolStep.copy(isError = true))
        val cache = checkNotNull(conversationCache(history))
        assertEquals(CacheHits(0, 100), cache.last)
        assertEquals(CacheHits(810, 1_000), cache.total)
        assertEquals(0.81, cache.total.fraction, 0.000001)
    }

    @Test fun missingOrInvalidCacheDoesNotCountAsZeroOrExposeAnOlderLastHit() {
        val measured = reply.copy(id = "measured", usage = TokenUsage(100, 10, 80))
        val invalid = listOf(null, TokenUsage(100), TokenUsage(0, 5, 0), TokenUsage(100, 0, -1), TokenUsage(100, 0, 101))
        for (usage in invalid) {
            val latest = reply.copy(usage = usage)
            assertNull(conversationCache(listOf(question, latest)))
            assertEquals(ConversationCache(null, CacheHits(80, 100)), conversationCache(listOf(measured, latest)))
        }
    }

    @Test fun cacheTotalsDoNotOverflowIntOrStopAtTheDiagnosticLogLimit() {
        val history = List(3_000) { reply.copy(id = it.toString(), usage = TokenUsage(1_000_000, 12, 800_000)) }
        assertEquals(CacheHits(2_400_000_000L, 3_000_000_000L), conversationCache(history)?.total)
    }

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
            state.copy(settings = state.settings.copy(deliverResponse = DeliverResponseConfig(enabled = true))),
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
