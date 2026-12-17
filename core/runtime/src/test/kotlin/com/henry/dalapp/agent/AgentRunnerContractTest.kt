package com.henry.dalapp.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentRunnerContractTest {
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
                } else if (round == 2) {
                    assertEquals(true, request.messages.last().content.contains("整批均未执行"))
                    LlmChatResult("", toolCalls = listOf(ToolCall("corrected", "write", "{}")), requestLog = log)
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
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean {
                    assertEquals("corrected", call.id)
                    return false
                }
            },
        )
        assertEquals(0, executedCount)
        val toolMsgs = produced.filter { it.role == MessageRole.TOOL }
        assertEquals(1, toolMsgs.size)
        assertEquals(ToolOutcomeStatus.SKIPPED, toolMsgs[0].toolStatus)
        assertEquals("Done", produced.last().content)
    }

    @Test fun partialStreamsCannotCommitOrStartTools() = runTest {
        for (state in listOf(CompletionState.INCOMPLETE, CompletionState.TRUNCATED)) {
            val adapter = object : LlmAdapter {
                override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit) = LlmChatResult(
                    text = "partial", completionState = state, toolCalls = listOf(ToolCall("1", "tool", "{}")),
                    requestLog = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock"),
                )
                override suspend fun fetchModels(preset: ModelPreset): List<String> = emptyList()
            }
            val events = mutableListOf<AgentRunEvent>()
            val failure = runCatching {
                AgentRunner(adapter).run(ModelPreset(name = "Test", model = "mock"), "", emptyList(),
                    ToolRegistry(emptyList()), ApprovalMode.AUTO, object : ApprovalRequester {
                        override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = error("Unexpected approval")
                    }, onEvent = { events += it })
            }.exceptionOrNull()
            assertEquals(state, (failure as InterruptedReply).state)
            assertEquals(2, events.count { it is AgentRunEvent.RequestLogged })
            assertEquals(1, events.count { it is AgentRunEvent.ModelRetry })
            assertEquals(false, events.any { it is AgentRunEvent.AssistantCommitted || it is AgentRunEvent.ToolStarted })
        }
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
