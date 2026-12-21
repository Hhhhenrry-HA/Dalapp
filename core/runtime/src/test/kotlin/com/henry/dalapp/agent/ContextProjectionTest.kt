package com.henry.dalapp.agent

import org.junit.Assert.assertEquals
import kotlinx.serialization.encodeToString
import org.junit.Test

class ContextProjectionTest {
    private val model = ModelPreset(name = "test", model = "fixture", contextLength = 32_000, maxOutputTokens = 4_000)
    private val question = AgentMessage(role = MessageRole.USER, content = "history ".repeat(400))

    @Test fun measuredInputAnchorsProjectionToTheCommittedPrefix() {
        val sent = LlmChatRequest(model, "system", listOf(question), conversationId = "chat")
        val measurement = ContextProjection.measure(sent)
        val answer = AgentMessage(
            role = MessageRole.ASSISTANT,
            content = "new answer",
            usage = TokenUsage(promptTokens = 1_234, measurement = measurement),
        )
        val now = sent.copy(messages = listOf(question, answer))
        val expected = 1_234 + ContextTokens.estimate(now) - measurement.estimatedAtSend
        val projection = ContextProjection.project(now)
        assertEquals(expected, projection.tokens)
        assertEquals(1_234, conversationUsage(now.messages).lastInput)
        assertEquals(InputSource.PROJECTED, projection.source)
    }

    @Test fun changedRequestIdentityRejectsAnOldMeasurement() {
        val sent = LlmChatRequest(model, "system", listOf(question), conversationId = "chat")
        val answer = AgentMessage(
            role = MessageRole.ASSISTANT,
            content = "answer",
            usage = TokenUsage(promptTokens = 1_234, measurement = ContextProjection.measure(sent)),
        )
        val restored = AgentJson.decodeFromString<AgentMessage>(AgentJson.encodeToString(answer))
        val current = sent.copy(messages = listOf(question, restored))
        assertEquals(1_234, conversationUsage(current.messages).lastInput)
        val changes = listOf(
            current.copy(preset = model.copy(model = "other")),
            current.copy(conversationId = "other"),
            current.copy(reasoningLevel = ReasoningLevel.HIGH),
            current.copy(systemPrompt = "changed"),
            current.copy(workspaceRevisions = mapOf("server" to 1L)),
            current.copy(tools = listOf(ToolDefinition("new", "", kotlinx.serialization.json.buildJsonObject {}))),
            current.copy(messages = listOf(question.copy(content = "edited"), restored)),
            current.copy(messages = listOf(question, restored.copy(usage = TokenUsage(promptTokens = 1_234)))),
        )
        for (changed in changes) {
            val projection = ContextProjection.project(changed)
            assertEquals(ContextTokens.estimate(changed), projection.tokens)
            assertEquals(InputSource.ESTIMATED, projection.source)
            assertEquals(1_234, conversationUsage(changed.messages).lastInput)
        }
    }

    @Test fun attachmentToolCanExpireWithoutDiscardingTheMeasuredPrefix() {
        val attachment = MessageAttachment(name = "notes.txt", mimeType = "text/plain", localPath = "/notes.txt", sizeBytes = 100)
        val sent = LlmChatRequest(model.copy(supportsTools = true), "system",
            listOf(question.copy(attachments = listOf(attachment))), listOf(TurnAttachmentTool.schema), conversationId = "chat")
        val measurement = ContextProjection.measure(sent)
        val answer = AgentMessage(role = MessageRole.ASSISTANT, content = "answer",
            usage = TokenUsage(promptTokens = 1_234, measurement = measurement))
        val preview = sent.copy(messages = sent.messages + answer, tools = emptyList())
        val projection = ContextProjection.project(preview)
        assertEquals(InputSource.PROJECTED, projection.source)
        assertEquals(1_234 + ContextTokens.estimate(preview) - measurement.estimatedAtSend, projection.tokens)
        assertEquals(1_234, conversationUsage(preview.messages).lastInput)
    }

    @Test fun appliedCompactionDoesNotEraseLatestHistoricalReceipt() {
        val history = listOf(question, AgentMessage(role = MessageRole.ASSISTANT, content = "answer", usage = TokenUsage(99)),
            AgentMessage(role = MessageRole.CHECKPOINT, usage = TokenUsage(50_000), compaction = CompactionRecord(900, 50, 1)))
        assertEquals(InputSource.ESTIMATED, ContextProjection.project(LlmChatRequest(model, "system", history)).source)
        assertEquals(99, conversationUsage(history).lastInput)
    }

    @Test fun cacheTotalsIgnoreMissingCountsButKeepReportedZero() {
        val base = AgentMessage(role = MessageRole.ASSISTANT, content = "answer")
        val history = listOf(
            base.copy(id = "missing", usage = TokenUsage(promptTokens = 100)),
            base.copy(id = "zero", usage = TokenUsage(promptTokens = 200, cachedPromptTokens = 0)),
            base.copy(id = "hit", usage = TokenUsage(promptTokens = 300, cachedPromptTokens = 150)),
        )
        val cache = checkNotNull(conversationUsage(history).cache)
        assertEquals(CacheHits(150, 500), cache.total)
        assertEquals(CacheHits(150, 300), cache.last)
    }
}
