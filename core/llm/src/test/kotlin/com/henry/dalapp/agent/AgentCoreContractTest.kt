package com.henry.dalapp.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader

class AgentCoreContractTest {

    @Test
    fun interruptedToolBatchIsClosedAsReplayOnlyUnconfirmedWithoutCrossBatchCollision() {
        val history = listOf(
            AgentMessage(role = MessageRole.USER, content = "Read file"),
            AgentMessage(
                role = MessageRole.ASSISTANT,
                content = "",
                toolCalls = listOf(ToolCall(id = "call_1", name = "read", argumentsJson = """{"path":"a.txt"}""",
                    workspace = ToolWorkspace("home", "Home"))),
            ),
            // No tool receipt for batch 1 -> user interrupts with next turn
            AgentMessage(role = MessageRole.USER, content = "Try again"),
            AgentMessage(
                role = MessageRole.ASSISTANT,
                content = "",
                toolCalls = listOf(ToolCall(id = "call_1", name = "read", argumentsJson = """{"path":"b.txt"}""")),
            ),
            AgentMessage(
                role = MessageRole.TOOL,
                toolCallId = "call_1",
                toolName = "read",
                toolStatus = ToolOutcomeStatus.SUCCEEDED,
                content = """{"ok":true,"content":"1: hello"}""",
            ),
            AgentMessage(role = MessageRole.NOTICE, content = "Local notice must be skipped"),
        )

        val projected = HistoryProjector.projectForModel(history)
        assertEquals(6, projected.size)
        assertEquals(MessageRole.TOOL, projected[2].role)
        assertEquals("call_1", projected[2].toolCallId)
        assertEquals(ToolOutcomeStatus.UNCONFIRMED, projected[2].toolStatus)
        val unconfirmed = AgentJson.parseToJsonElement(projected[2].content).jsonObject
        assertEquals(JsonPrimitive("unconfirmed"), unconfirmed["status"])
        assertEquals(JsonPrimitive("home"), unconfirmed["workspace"])
        assertEquals(JsonPrimitive("Home"), unconfirmed["workspaceName"])
        assertEquals(MessageRole.TOOL, projected[5].role)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, projected[5].toolStatus)
        // Persisted history untouched
        assertEquals(6, history.size)
    }

    @Test
    fun checkpointSlicesOlderHistoryOutOfModelProjection() {
        val history = listOf(
            AgentMessage(role = MessageRole.USER, content = "Old turn 1"),
            AgentMessage(role = MessageRole.ASSISTANT, content = "Old reply 1"),
            AgentMessage(role = MessageRole.CHECKPOINT, content = "- Decided to build Dalapp", compaction = CompactionRecord(100, 40, 2)),
            AgentMessage(role = MessageRole.USER, content = "Continue"),
        )
        val projected = HistoryProjector.projectForModel(history)
        assertEquals(2, projected.size)
        assertEquals(MessageRole.USER, projected[0].role)
        assertTrue(projected[0].content.contains("Decided to build Dalapp"))
        assertEquals("Continue", projected[1].content)
    }

    @Test
    fun geminiReplayUsesTheMatchingBatchEvenWhenLocalCallIdsRepeat() {
        val preset = ModelPreset(name = "test", model = "gemini-3-pro", provider = ProviderType.GOOGLE)
        fun batch(wire: String, receipt: String) = listOf(
            AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(ToolCall("same", "read", "{}", wire))),
            AgentMessage(role = MessageRole.TOOL, toolCallId = receipt, content = "{}", toolStatus = ToolOutcomeStatus.SUCCEEDED),
        )
        val history = batch("first", "same") + batch("second", "second")
        val body = GoogleGeminiAdapter.buildBody(LlmChatRequest(preset, "", history))
        val responses = body.getValue("contents").jsonArray.flatMap { it.jsonObject.getValue("parts").jsonArray }
            .mapNotNull { it.jsonObject["functionResponse"]?.jsonObject }
        assertEquals(listOf("first", "second"), responses.map { it.getValue("id").jsonPrimitive.content })
        assertTrue(responses.all { it.getValue("name").jsonPrimitive.content == "read" })
        assertTrue(HistoryProjector.projectForModel(history).filter { it.role == MessageRole.TOOL }
            .all { it.toolStatus == ToolOutcomeStatus.SUCCEEDED })
    }

    @Test
    fun prefixChangeRemovesOnlyInvalidatedClaudeThinkingAndKeepsDeepSeekTurn() {
        val claude = ModelPreset(name = "test", model = "claude", provider = ProviderType.ANTHROPIC)
        val payload = """{"anthropicContent":[{"type":"thinking","signature":"sig"},{"type":"redacted_thinking","data":"hidden"},{"type":"text","text":"ok"}]}"""
        val before = AgentMessage(role = MessageRole.ASSISTANT, content = "ok", providerPayloadJson = payload)
        val checkpoint = AgentMessage(role = MessageRole.CHECKPOINT, content = "context", compaction = CompactionRecord(100, 40, 1))
        val history = listOf(AgentMessage(role = MessageRole.USER, content = "prior"), before, checkpoint, before.copy(id = "new"))
        val replay = HistoryProjector.projectForModel(history, claude)
        val content = AgentJson.parseToJsonElement(checkNotNull(replay[1].providerPayloadJson)).jsonObject.getValue("anthropicContent").jsonArray
        assertEquals("text", content.single().jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(payload, replay.last().providerPayloadJson)
        assertEquals(payload, HistoryProjector.projectForModel(history, claude.copy(model = "DeepSeek-v4"))[1].providerPayloadJson)
        assertEquals(payload, before.providerPayloadJson)
    }

    @Test
    fun sseParserHandlesMultilineDataAndComments() = runTest {
        val raw = """
            : keep-alive
            event: message_delta
            data: {"a":1}

            data: line1
            data: line2

        """.trimIndent()
        val events = mutableListOf<SseParser.SseEvent>()
        SseParser.parse(StringReader(raw).buffered()) { events.add(it) }
        assertEquals(2, events.size)
        assertEquals("message_delta", events[0].event)
        assertEquals("""{"a":1}""", events[0].data)
        assertEquals("line1\nline2", events[1].data)
    }

    @Test
    fun requestRedactorMasksApiKeysAndQueryTokens() {
        val raw = """{"Authorization":"Bearer sk-1234567890abcdef","x-api-key":"ant-secret-key"}"""
        val redacted = RequestRedactor.redact(raw)
        assertFalse(redacted.contains("sk-1234567890abcdef"))
        assertFalse(redacted.contains("ant-secret-key"))

        val url = RequestRedactor.redactUrl("https://example.com/v1beta/models?key=AIzaSecret123&alt=sse")
        assertFalse(url.contains("AIzaSecret123"))
        assertTrue(url.contains("key=***"))
    }

    @Test
    fun providerBodyBuildersPreserveNativeReplayAndReasoningParameters() {
        val client = DirectLlmClient()
        assertEquals("https://api.deepseek.com/v1", ProviderEndpoints.openAiBase("https://api.deepseek.com"))
        assertEquals("https://api.deepseek.com/v1", ProviderEndpoints.openAiBase("https://api.deepseek.com/v1/"))

        val geminiPreset = ModelPreset(
            name = "Gemini",
            provider = ProviderType.GOOGLE,
            model = "gemini-3-pro",
            reasoningLevel = ReasoningLevel.XHIGH,
        )
        val googlePayload = """{"googleContent":{"role":"model","parts":[{"text":"hi","thoughtSignature":"sig_abc"}]}}"""
        val googleBody = GoogleGeminiAdapter.buildBody(
            LlmChatRequest(
                preset = geminiPreset,
                systemPrompt = "sys",
                messages = listOf(
                    AgentMessage(role = MessageRole.USER, content = "ping"),
                    AgentMessage(role = MessageRole.ASSISTANT, content = "hi", providerPayloadJson = googlePayload),
                ),
            ),
        )
        val thinkingCfg = googleBody["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject
        assertEquals("XHIGH", thinkingCfg["thinkingLevel"]!!.jsonPrimitive.content)
        val replayedPart = googleBody["contents"]!!.jsonArray[1].jsonObject["parts"]!!.jsonArray[0].jsonObject
        assertEquals("sig_abc", replayedPart["thoughtSignature"]!!.jsonPrimitive.content)

        val claudePreset = ModelPreset(
            name = "Claude",
            provider = ProviderType.ANTHROPIC,
            model = "claude-sonnet-4",
            reasoningLevel = ReasoningLevel.HIGH,
        )
        val claudeBody = AnthropicAdapter.buildBody(
            LlmChatRequest(
                preset = claudePreset,
                systemPrompt = "sys",
                messages = listOf(AgentMessage(role = MessageRole.USER, content = "ping")),
            ),
        )
        assertEquals("enabled", claudeBody["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

}
