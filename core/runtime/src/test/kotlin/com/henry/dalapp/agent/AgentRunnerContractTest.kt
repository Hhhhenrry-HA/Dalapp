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

    @Test fun failedPreparationSkipsApprovalAndConfirmedPlanIsNotRebuilt() = runTest {
        val effects = mutableListOf<String>()
        val tool = object : AgentTool {
            override val definition = ToolDefinition("mutation", "", JsonObject(emptyMap()), readOnly = false)
            override fun workspaceFor(arguments: JsonObject) = ToolWorkspace("home", "Home")
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult = error("Must execute the prepared operation")
            override suspend fun prepare(arguments: JsonObject): PreparedTool {
                val id = (arguments.getValue("id") as JsonPrimitive).content
                effects += "prepare:$id"
                if (id == "invalid") return PreparedTool(ToolExecutionResult(ToolOutcomeStatus.FAILED, """{"ok":false}"""))
                return PreparedTool(arguments) {
                    effects += "execute:$id"
                    ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
                }
            }
        }
        val adapter = object : LlmAdapter {
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                val log = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock")
                val calls = listOf("invalid", "deny", "allow").map { ToolCall(it, "mutation", """{"id":"$it"}""") }
                return if (effects.isEmpty()) LlmChatResult("", toolCalls = calls, requestLog = log)
                    else LlmChatResult("Done", requestLog = log)
            }
            override suspend fun fetchModels(preset: ModelPreset): List<String> = emptyList()
        }
        val results = AgentRunner(adapter).run(ModelPreset(name = "Test", model = "mock"), "", emptyList(),
            ToolRegistry(listOf(tool)), ApprovalMode.ASK, object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = error("Missing preview")
                override suspend fun requestPreparedApproval(call: ToolCall, tool: ToolDefinition, preview: JsonObject): Boolean {
                    assertEquals(JsonPrimitive(call.id), preview["id"])
                    effects += "approve:${call.id}"
                    return call.id == "allow"
                }
            })
        val committed = results.first().toolCalls
        assertEquals(listOf("home", "home", "home"), committed.map { it.workspace?.id })
        assertEquals(false, committed.any { "workspace" in (AgentJson.parseToJsonElement(it.argumentsJson) as JsonObject) })
        val refusal = AgentJson.parseToJsonElement(results.single { it.toolStatus == ToolOutcomeStatus.SKIPPED }.content) as JsonObject
        assertEquals(JsonPrimitive("home"), refusal["workspace"])
        assertEquals(false, "id" in refusal) // The approval-only preview is not part of the receipt.
        assertEquals(listOf("prepare:invalid", "prepare:deny", "approve:deny", "prepare:allow", "approve:allow", "execute:allow"), effects)
        assertEquals(listOf(ToolOutcomeStatus.FAILED, ToolOutcomeStatus.SKIPPED, ToolOutcomeStatus.SUCCEEDED),
            results.mapNotNull { it.toolStatus })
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

    @Test fun workspaceImageAttachmentSurvivesTheWholeToolBatch() = runTest {
        val image = MessageAttachment(name = "shot.png", mimeType = "image/png", localPath = "/attachment/shot.png", kind = AttachmentKind.IMAGE)
        val calls = listOf(ToolCall("read-image", READ_IMAGE_TOOL_NAME, "{}"), ToolCall("sibling", "list_dir", "{}"))
        val requests = mutableListOf<LlmChatRequest>()
        val model = ModelPreset(name = "Test", model = "test")
        val adapter = object : LlmAdapter {
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                requests += request.copy(messages = request.messages.toList())
                val log = RequestLogEntry(provider = model.provider, model = model.model, url = "mock")
                return if (requests.size == 1) LlmChatResult(text = "", toolCalls = calls, requestLog = log)
                else LlmChatResult(text = "Done", requestLog = log)
            }

            override suspend fun fetchModels(preset: ModelPreset): List<String> = emptyList()
        }
        val tools = calls.map { call ->
            object : AgentTool {
                override val definition = ToolDefinition(call.name, "", JsonObject(emptyMap()))
                override suspend fun execute(arguments: JsonObject) = ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}",
                    attachments = if (call.name == READ_IMAGE_TOOL_NAME) listOf(image) else emptyList())
            }
        }
        val produced = AgentRunner(adapter).run(model, "", listOf(AgentMessage(role = MessageRole.USER, content = "Inspect")),
            ToolRegistry(tools), ApprovalMode.AUTO, object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = error("Unexpected approval")
            })
        assertEquals(2, requests.size)
        val receipts = requests.last().messages.takeLast(2)
        assertEquals(calls.map { it.id }, receipts.map { it.toolCallId })
        assertEquals(listOf(listOf(image), emptyList<MessageAttachment>()), receipts.map { it.attachments })
        assertEquals(receipts, produced.filter { it.role == MessageRole.TOOL })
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
