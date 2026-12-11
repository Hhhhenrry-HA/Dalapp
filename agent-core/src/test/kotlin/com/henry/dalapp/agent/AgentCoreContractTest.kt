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
                toolCalls = listOf(ToolCall(id = "call_1", name = "read", argumentsJson = """{"path":"a.txt"}""")),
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
        assertTrue(projected[2].content.contains("unconfirmed"))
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
            AgentMessage(role = MessageRole.CHECKPOINT, content = "- Decided to build Dalapp"),
            AgentMessage(role = MessageRole.USER, content = "Continue"),
        )
        val projected = HistoryProjector.projectForModel(history)
        assertEquals(2, projected.size)
        assertEquals(MessageRole.USER, projected[0].role)
        assertTrue(projected[0].content.contains("Decided to build Dalapp"))
        assertEquals("Continue", projected[1].content)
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
        assertEquals("https://api.deepseek.com/v1", DirectLlmClient.normalizeOpenAiBaseUrl("https://api.deepseek.com"))
        assertEquals("https://api.deepseek.com/v1", DirectLlmClient.normalizeOpenAiBaseUrl("https://api.deepseek.com/v1/"))

        val geminiPreset = ModelPreset(
            name = "Gemini",
            provider = ProviderType.GOOGLE,
            model = "gemini-3-pro",
            reasoningLevel = ReasoningLevel.XHIGH,
        )
        val googlePayload = """{"googleContent":{"role":"model","parts":[{"text":"hi","thoughtSignature":"sig_abc"}]}}"""
        val googleBody = client.buildGoogleBody(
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
        val claudeBody = client.buildAnthropicBody(
            LlmChatRequest(
                preset = claudePreset,
                systemPrompt = "sys",
                messages = listOf(AgentMessage(role = MessageRole.USER, content = "ping")),
            ),
        )
        assertEquals("enabled", claudeBody["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun runnerEnforcesApprovalAndRejectsMalformedJsonArguments() = runTest {
        var executedCount = 0
        val writeTool = object : AgentTool {
            override val definition = ToolDefinition(
                name = "write",
                description = "write",
                parametersSchema = buildJsonObject { put("type", JsonPrimitive("object")) },
                readOnly = false,
            )

            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                executedCount++
                return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, """{"ok":true}""")
            }
        }
        var round = 0
        val fakeAdapter = object : LlmAdapter {
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                round++
                val log = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock", statusCode = 200)
                return if (round == 1) {
                    LlmChatResult(
                        text = "",
                        toolCalls = listOf(
                            ToolCall(id = "c1", name = "write", argumentsJson = """{"path":"a.txt"}"""),
                            ToolCall(id = "c2", name = "write", argumentsJson = "{broken json"),
                        ),
                        requestLog = log,
                    )
                } else {
                    LlmChatResult(text = "Done", requestLog = log)
                }
            }

            override suspend fun fetchModels(preset: ModelPreset): List<String> = emptyList()
        }

        val runner = AgentRunner(fakeAdapter)
        val produced = runner.run(
            preset = ModelPreset(name = "Test", model = "test-model"),
            systemPrompt = "sys",
            initialHistory = listOf(AgentMessage(role = MessageRole.USER, content = "go")),
            toolRegistry = ToolRegistry(listOf(writeTool)),
            approvalMode = ApprovalMode.ASK,
            approvalRequester = object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean = false
            },
        )
        assertEquals(0, executedCount)
        val toolMsgs = produced.filter { it.role == MessageRole.TOOL }
        assertEquals(2, toolMsgs.size)
        assertEquals(ToolOutcomeStatus.SKIPPED, toolMsgs[0].toolStatus)
        assertEquals(ToolOutcomeStatus.FAILED, toolMsgs[1].toolStatus)
        assertEquals("Done", produced.last().content)
    }

    @Test(expected = CancellationException::class)
    fun runnerPropagatesCancellationInsteadOfFakingToolSuccess() = runTest {
        val cancellingTool = object : AgentTool {
            override val definition = ToolDefinition(
                name = "read",
                description = "read",
                parametersSchema = buildJsonObject { put("type", JsonPrimitive("object")) },
                readOnly = true,
            )

            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                throw CancellationException("user stopped")
            }
        }
        val fakeAdapter = object : LlmAdapter {
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult =
                LlmChatResult(
                    text = "",
                    toolCalls = listOf(ToolCall(id = "c1", name = "read", argumentsJson = "{}")),
                    requestLog = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock", statusCode = 200),
                )

            override suspend fun fetchModels(preset: ModelPreset): List<String> = emptyList()
        }
        AgentRunner(fakeAdapter).run(
            preset = ModelPreset(name = "Test", model = "test"),
            systemPrompt = "sys",
            initialHistory = listOf(AgentMessage(role = MessageRole.USER, content = "go")),
            toolRegistry = ToolRegistry(listOf(cancellingTool)),
            approvalMode = ApprovalMode.AUTO,
            approvalRequester = object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean = true
            },
        )
    }
}
