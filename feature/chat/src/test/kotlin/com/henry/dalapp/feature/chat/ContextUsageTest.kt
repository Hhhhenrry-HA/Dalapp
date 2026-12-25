package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.CacheHits
import com.henry.dalapp.agent.ConversationCache
import com.henry.dalapp.agent.InputProjection
import com.henry.dalapp.agent.InputSource
import com.henry.dalapp.agent.conversationUsage
import com.henry.dalapp.agent.ContextTokens
import com.henry.dalapp.agent.LlmChatRequest
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.TurnAttachmentTool
import com.henry.dalapp.storage.RegenerationDraft
import com.henry.dalapp.agent.DeliverResponseConfig
import com.henry.dalapp.agent.DeliverResponseProtocol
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
    private val workspace = EnvironmentStatus("local", "local", EnvironmentKind.LOCAL_WORKSPACE, "/root", true)
    private val conversation = com.henry.dalapp.storage.ConversationSummary(
        "chat", "title", preset.id, preset.reasoningLevel, ApprovalMode.ASK, 1L, 2L, isAssistant = true,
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
        val cache = checkNotNull(conversationUsage(history).cache)
        assertEquals(CacheHits(0, 100), cache.last)
        assertEquals(CacheHits(810, 1_000), cache.total)
        assertEquals(0.81, cache.total.fraction, 0.000001)
    }

    @Test fun missingOrInvalidCacheDoesNotCountAsZeroOrExposeAnOlderLastHit() {
        val measured = reply.copy(id = "measured", usage = TokenUsage(100, 10, 80))
        val invalid = listOf(null, TokenUsage(100), TokenUsage(0, 5, 0), TokenUsage(100, 0, -1), TokenUsage(100, 0, 101))
        for (usage in invalid) {
            val latest = reply.copy(usage = usage)
            assertNull(conversationUsage(listOf(question, latest)).cache)
            assertEquals(ConversationCache(null, CacheHits(80, 100)), conversationUsage(listOf(measured, latest)).cache)
        }
    }

    @Test fun cacheTotalsDoNotOverflowIntOrStopAtTheDiagnosticLogLimit() {
        val history = List(3_000) { reply.copy(id = it.toString(), usage = TokenUsage(1_000_000, 12, 800_000)) }
        assertEquals(CacheHits(2_400_000_000L, 3_000_000_000L), conversationUsage(history).cache?.total)
    }

    @Test fun previewAndSubmissionUseOneCompletePreludeOnlyWhenEnabledAndSupported() {
        val next = NextTurnPrelude()
        val enabled = DeliverResponseConfig(enabled = true)
        val tail = next.forRequest(enabled, preset)
        assertNotNull(DeliverResponseProtocol.matchPreludeAt(tail, 0))
        assertEquals(tail, next.forRequest(enabled, preset))
        assertTrue(next.forRequest(enabled.copy(enabled = false), preset).isEmpty())
        assertTrue(next.forRequest(enabled, preset.copy(supportsTools = false)).isEmpty())
    }

    @Test fun oldNumbersAreHiddenAsSoonAsTheSelectionOrCalculationChanges() {
        val input = newInput()
        val reading = ContextDisplay(input, InputProjection(130, InputSource.PROJECTED))
        assertEquals(ContextUsage.Ready(130), reading.forState(state, input))
        val changes = listOf(
            state.copy(currentConversation = conversation.copy(id = "other-chat")),
            state.copy(activePreset = preset.copy(model = "other", contextLength = 500)),
            state.copy(activeReasoningLevel = ReasoningLevel.HIGH),
            state.copy(settings = state.settings.copy(deliverResponse = DeliverResponseConfig(enabled = true))),
            state.copy(messages = listOf(question)),
            state.copy(workspaceStatus = workspace.copy(rootPath = "/other")),
            state.copy(isGenerating = true),
        )
        changes.forEach { assertEquals(ContextUsage.Pending, reading.forState(it, input)) }
        // An SSH credential, memory or tool change can leave all visible fields intact.
        assertEquals(ContextUsage.Pending, reading.forState(state, newInput()))
        assertEquals(ContextUsage.Unavailable, ContextDisplay(input, null).forState(state, input))
    }

    @Test fun draftAddsOnlyItsCostAndIsNotAReportedTotal() {
        val ready = ContextUsage.Ready(90, reported = true)
        assertEquals(ready, ready.withDraft(0, emptyHistory = false))
        assertEquals(ContextUsage.Ready(115), ready.withDraft(25, emptyHistory = false))
        assertEquals(ContextUsage.Pending, ContextUsage.Pending.withDraft(25, emptyHistory = false))
        assertEquals(ContextUsage.Unavailable, ContextUsage.Unavailable.withDraft(25, emptyHistory = false))
    }

    @Test fun attachmentDraftPricesTheSameReaderAsTheActualSend() {
        val stored = MessageAttachment(name = "notes.txt", mimeType = "text/plain", localPath = "/notes.txt", sizeBytes = 123)
        val opaque = stored.copy(localPath = "")
        fun actual(model: ModelPreset, file: MessageAttachment, reader: Boolean) = ContextTokens.estimate(LlmChatRequest(
            model, "", listOf(question.copy(attachments = listOf(file))),
            if (reader) listOf(TurnAttachmentTool.schema, com.henry.dalapp.env.importAttachmentDefinition) else emptyList(),
        ))
        assertEquals(actual(preset, stored, true), draftInputCost(preset, question.content, listOf(stored), hosted = false))
        assertEquals(actual(preset, opaque, true), draftInputCost(preset, question.content, listOf(opaque), hosted = true))
        assertEquals(actual(preset, opaque, false), draftInputCost(preset, question.content, listOf(opaque), hosted = false))
        val noTools = preset.copy(supportsTools = false)
        assertEquals(actual(noTools, stored, false), draftInputCost(noTools, question.content, listOf(stored), hosted = true))
        assertTrue(actual(preset, opaque, true) > actual(preset, opaque, false))
    }

    @Test fun regenerationPreviewDoesNotReplaceOfficialReceiptsUntilPromotion() {
        val original = reply.copy(usage = TokenUsage(100, 50, 80))
        val provisional = reply.copy(id = "regenerating", usage = TokenUsage(900, 30, 0))
        val committed = PrivateChatTranscript(listOf(question, original))
        val preview = committed.showing(RegenerationDraft(question.id, listOf(provisional)))
        assertEquals(listOf(question, provisional), preview.visible)
        val edit = question.copy(id = "candidate", content = "corrected")
        val edited = committed.showing(RegenerationDraft(question.id, listOf(edit, provisional)))
        assertEquals(listOf(question.copy(content = edit.content), provisional), edited.visible)
        assertEquals(listOf(question, original), edited.committed)
        assertEquals(100, preview.usage.lastInput)
        assertEquals(CacheHits(80, 100), preview.usage.cache?.total)
        assertEquals(committed, committed.showing(null))
        val promoted = PrivateChatTranscript(listOf(question, provisional))
        assertEquals(900, promoted.usage.lastInput)
        assertEquals(CacheHits(0, 900), promoted.usage.cache?.total)
    }

    @Test fun emptyChatResetsUsageButNewDraftIncludesTheFixedPrompt() {
        val base = ContextUsage.Ready(130)
        assertEquals(ContextUsage.Ready(0), base.withDraft(0, emptyHistory = true))
        assertEquals(ContextUsage.Ready(155), base.withDraft(25, emptyHistory = true))
    }
}
