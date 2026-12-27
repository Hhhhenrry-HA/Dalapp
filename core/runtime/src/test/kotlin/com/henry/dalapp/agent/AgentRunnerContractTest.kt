package com.henry.dalapp.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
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

    @Test fun declineNoteReachesTheModelOnlyThroughTheSkippedReceipt() = runTest {
        val tool = object : AgentTool {
            override val definition = ToolDefinition("write", "write", buildJsonObject { put("type", JsonPrimitive("object")) }, readOnly = false)
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult = error("Declined tool ran")
        }
        var round = 0
        val adapter = object : LlmAdapter {
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                val log = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock", statusCode = 200)
                return if (++round == 1) LlmChatResult("", toolCalls = listOf(ToolCall("c1", "write", "{}")), requestLog = log)
                else LlmChatResult("Done", requestLog = log)
            }
            override suspend fun fetchModels(preset: ModelPreset): List<String> = emptyList()
        }
        val produced = AgentRunner(adapter).run(ModelPreset(name = "Test", model = "m"), "sys",
            listOf(AgentMessage(role = MessageRole.USER, content = "go")), ToolRegistry(listOf(tool)), ApprovalMode.ASK,
            object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean = error("Boolean path used")
                override suspend fun requestDecision(call: ToolCall, tool: ToolDefinition, preview: JsonObject?) =
                    ApprovalDecision(false, "写到 b.txt\n别动 a.txt")
            })
        val receipt = produced.single { it.role == MessageRole.TOOL }
        assertEquals(ToolOutcomeStatus.SKIPPED, receipt.toolStatus)
        val body = kotlinx.serialization.json.Json.parseToJsonElement(receipt.content) as JsonObject
        assertEquals(JsonPrimitive("写到 b.txt\n别动 a.txt"), body["userNote"])

        assertEquals("a b", ApprovalDecision.cleanNote("  a\tb \n"))
        assertEquals(null, ApprovalDecision.cleanNote("x".repeat(ApprovalDecision.MAX_NOTE_CHARS + 1)))
        assertEquals(false, ApprovalDecision.validNote("a\u0007b"))
        assertEquals(false, runCatching { ApprovalDecision(true, "note") }.isSuccess)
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

    @Test fun allIndependentCallsRunTogetherButReceiptsAndApprovalKeepInputOrder() = runTest {
        val batchSize = 12
        val entered = mutableListOf<Int>()
        val completed = mutableListOf<Int>()
        val allEntered = CompletableDeferred<Unit>()
        val trace = mutableListOf<String>()
        val read = object : AgentTool {
            override val definition = ToolDefinition("safe_read", "", JsonObject(emptyMap()))
            override fun supportsParallelExecution(arguments: JsonObject): Boolean = "approval" !in arguments
            override suspend fun prepare(arguments: JsonObject): PreparedTool = if ("approval" in arguments) {
                assertEquals(batchSize, completed.size)
                assertEquals((0 until batchSize).map { "finish:r$it" }, trace.filter { it.startsWith("finish:") })
                trace += "prepare:approval"
                PreparedTool(arguments, requiresExplicitApproval = true) { execute(arguments) }
            } else super.prepare(arguments)

            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                if ("approval" in arguments) error("Denied tool ran")
                val index = (arguments.getValue("index") as JsonPrimitive).content.toInt()
                if (index == batchSize) {
                    assertEquals("finish:permission", trace.last { it.startsWith("finish:") })
                } else {
                    entered += index
                    if (entered.size == batchSize) allEntered.complete(Unit)
                    allEntered.await()
                    delay((batchSize - index).toLong())
                    completed += index
                }
                return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
            }
        }
        val calls = (0 until batchSize).map { ToolCall("r$it", "safe_read", """{"index":$it}""") } +
            ToolCall("permission", "safe_read", """{"approval":true}""") +
            ToolCall("after", "safe_read", """{"index":$batchSize}""", providerId = "provider-after")
        val model = ModelPreset(name = "Test", model = "test")
        val adapter = oneToolBatch(calls) { request ->
            assertEquals(calls.map(ToolCall::wireId), request.messages.mapNotNull { it.toolCallId })
        }
        val produced = withTimeout(2_000) {
            AgentRunner(adapter).run(model, "", emptyList(), ToolRegistry(listOf(read)), ApprovalMode.AUTO,
                object : ApprovalRequester {
                    override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = error("Expected approval preview")
                    override suspend fun requestPreparedApproval(call: ToolCall, tool: ToolDefinition, preview: JsonObject): Boolean {
                        trace += "approve:${call.id}"
                        return false
                    }
                }, onEvent = { event ->
                    when (event) {
                        is AgentRunEvent.ToolStarted -> trace += "start:${event.call.wireId()}"
                        is AgentRunEvent.ToolFinished -> trace += "finish:${event.message.toolCallId}"
                        else -> Unit
                    }
                })
        }
        assertEquals((0 until batchSize).reversed().toList(), completed)
        assertEquals((0 until batchSize).map { "start:r$it" } + (0 until batchSize).map { "finish:r$it" } +
            listOf("start:permission", "prepare:approval", "approve:permission", "finish:permission", "start:provider-after",
                "finish:provider-after"), trace)
        assertEquals(calls.map(ToolCall::wireId), produced.mapNotNull { it.toolCallId })
        assertEquals(ToolOutcomeStatus.SKIPPED, produced.single { it.toolCallId == "permission" }.toolStatus)
    }

    @Test fun cancellingLaterParallelCallStopsSiblingAndDoesNotCrossExclusiveBarrier() = runTest {
        val started = CompletableDeferred<Unit>()
        var cleaned = false
        val tool = object : AgentTool {
            override val definition = ToolDefinition("read", "", JsonObject(emptyMap()))
            override fun supportsParallelExecution(arguments: JsonObject): Boolean = "exclusive" !in arguments
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                if ("exclusive" in arguments) error("Crossed exclusive barrier")
                if ("cancel" in arguments) {
                    started.await()
                    throw CancellationException("tool cancelled")
                }
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } finally {
                    cleaned = true
                }
            }
        }
        val adapter = oneToolBatch(listOf(ToolCall("wait", "read", "{}"),
            ToolCall("cancel", "read", """{"cancel":true}"""), ToolCall("after", "read", """{"exclusive":true}""")))
        val events = mutableListOf<AgentRunEvent>()
        val failure = runCatching {
            withTimeout(2_000) {
                AgentRunner(adapter).run(ModelPreset(name = "Test", model = "test"), "", emptyList(), ToolRegistry(listOf(tool)),
                    ApprovalMode.AUTO, object : ApprovalRequester {
                        override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = error("Unexpected approval")
                    }, onEvent = { events += it })
            }
        }.exceptionOrNull()
        assertEquals("tool cancelled", failure?.message)
        assertEquals(true, cleaned)
        assertEquals(listOf("wait", "cancel"), events.filterIsInstance<AgentRunEvent.ToolStarted>().map { it.call.id })
        assertEquals(0, events.filterIsInstance<AgentRunEvent.ToolFinished>().size)
    }

    @Test fun cancellationKeepsOnlyReturnedSiblingsInCallOrder() = runTest {
        val bothDone = CompletableDeferred<Unit>()
        val calls = listOf("slow", "a", "cancel", "b").map { key ->
            ToolCall(key, "lookup", """{"key":"$key"}""", providerId = "wire-$key")
        }
        val tool = object : AgentTool {
            override val definition = ToolDefinition("lookup", "", JsonObject(emptyMap()))
            override fun supportsParallelExecution(arguments: JsonObject) = true
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                when ((arguments.getValue("key") as JsonPrimitive).content) {
                    "slow" -> awaitCancellation()
                    "cancel" -> { bothDone.await(); throw CancellationException() }
                    "a" -> delay(1)
                }
                return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
            }
        }
        val returned = mutableListOf<String>()
        val saved = mutableListOf<AgentMessage>()
        val failure = runCatching {
            withTimeout(2000) {
                AgentRunner(oneToolBatch(calls)).run(ModelPreset(name = "Test", model = "test"), "", emptyList(),
                    ToolRegistry(listOf(tool)), ApprovalMode.AUTO, object : ApprovalRequester {
                        override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = error("Unexpected approval")
                    }, onEvent = { event ->
                        when (event) {
                            is AgentRunEvent.ParallelCompleted -> {
                                returned += event.call.id
                                if (returned.size == 2) bothDone.complete(Unit)
                            }
                            is AgentRunEvent.ToolFinished -> saved += event.message
                            else -> Unit
                        }
                    })
            }
        }.exceptionOrNull()
        assertEquals(true, failure is CancellationException && failure !is kotlinx.coroutines.TimeoutCancellationException)
        assertEquals(listOf("b", "a"), returned)
        assertEquals(listOf("wire-a", "wire-b"), saved.map { it.toolCallId })
        assertEquals(listOf(ToolOutcomeStatus.SUCCEEDED, ToolOutcomeStatus.SUCCEEDED), saved.map { it.toolStatus })
    }

    @Test fun cancellationDuringCompletionNotificationStillStoresTheReturnedCall() = runTest {
        val tool = object : AgentTool {
            override val definition = ToolDefinition("lookup", "", JsonObject(emptyMap()))
            override fun supportsParallelExecution(arguments: JsonObject) = true
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                if ("slow" in arguments) awaitCancellation()
                return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
            }
        }
        val calls = listOf(ToolCall("slow", "lookup", """{"slow":true}"""), ToolCall("ready", "lookup", "{}"))
        val saved = mutableListOf<AgentMessage>()
        val failure = runCatching {
            withTimeout(2_000) {
                AgentRunner(oneToolBatch(calls)).run(ModelPreset(name = "Test", model = "test"), "", emptyList(),
                    ToolRegistry(listOf(tool)), ApprovalMode.AUTO, object : ApprovalRequester {
                        override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = error("Unexpected approval")
                    }, onEvent = { event ->
                        when (event) {
                            is AgentRunEvent.ParallelCompleted -> throw CancellationException()
                            is AgentRunEvent.ToolFinished -> saved += event.message
                            else -> Unit
                        }
                    })
            }
        }.exceptionOrNull()
        assertEquals(true, failure is CancellationException && failure !is kotlinx.coroutines.TimeoutCancellationException)
        assertEquals(listOf("ready"), saved.map { it.toolCallId })
        assertEquals(ToolOutcomeStatus.SUCCEEDED, saved.single().toolStatus)
    }

    @Test fun pageLaneIsOrderedWhileOtherPagesRunAndExclusiveCallsWait() = runTest {
        val firstStarted = CompletableDeferred<Unit>()
        val otherFinished = CompletableDeferred<Unit>()
        val executed = mutableListOf<String>()
        fun id(args: JsonObject) = (args.getValue("id") as JsonPrimitive).content
        val tool = object : AgentTool {
            override val definition = ToolDefinition("browser", "", JsonObject(emptyMap()))
            override suspend fun parallelAdmission(arguments: JsonObject): ParallelToolAdmission? =
                (arguments["page"] as? JsonPrimitive)?.let { ParallelToolAdmission(it.content) }

            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                val id = id(arguments)
                when (id) {
                    "a1" -> { firstStarted.complete(Unit); otherFinished.await() }
                    "b1" -> firstStarted.await()
                    "a2" -> assertEquals(listOf("b1", "a1"), executed)
                    "close" -> assertEquals(listOf("b1", "a1", "a2"), executed)
                    "b2" -> assertEquals("close", executed.last())
                }
                executed += id
                if (id == "b1") otherFinished.complete(Unit)
                return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
            }
        }
        val calls = listOf("a1" to "a", "a2" to "a", "b1" to "b", "close" to null, "b2" to "b").map { (id, page) ->
            val arguments = buildJsonObject {
                put("id", JsonPrimitive(id))
                page?.let { put("page", JsonPrimitive(it)) }
            }
            ToolCall(id, "browser", arguments.toString())
        }
        val receipts = withTimeout(2_000) {
            AgentRunner(oneToolBatch(calls)).run(ModelPreset(name = "Test", model = "test"), "", emptyList(),
                ToolRegistry(listOf(tool)), ApprovalMode.AUTO, object : ApprovalRequester {
                    override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = error("Unexpected approval")
                })
        }.filter { it.role == MessageRole.TOOL }
        assertEquals(listOf("b1", "a1", "a2", "close", "b2"), executed)
        assertEquals(calls.map(ToolCall::wireId), receipts.map { it.toolCallId })
        assertEquals(List(calls.size) { ToolOutcomeStatus.SUCCEEDED }, receipts.map { it.toolStatus })
    }

    @Test fun approvalChangeInsideParallelPreparationFailsOnlyTheAffectedCall() = runTest {
        var approvalRequested = false
        var unsafeExecuted = false
        val browser = object : AgentTool {
            override val definition = ToolDefinition("browser", "", JsonObject(emptyMap()))
            override suspend fun parallelAdmission(arguments: JsonObject) = ParallelToolAdmission()
            override suspend fun prepareParallel(arguments: JsonObject): PreparedTool =
                if ("changed" in arguments) PreparedTool(arguments, requiresExplicitApproval = true) {
                    unsafeExecuted = true
                    ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
                } else super.prepareParallel(arguments)
            override suspend fun execute(arguments: JsonObject) = ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
        }
        val calls = listOf(ToolCall("changed", "browser", """{"changed":true}"""), ToolCall("safe", "browser", "{}"))
        val receipts = AgentRunner(oneToolBatch(calls)).run(ModelPreset(name = "Test", model = "test"), "", emptyList(),
            ToolRegistry(listOf(browser)), ApprovalMode.AUTO, object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean {
                    approvalRequested = true
                    return true
                }
            }).filter { it.role == MessageRole.TOOL }
        assertEquals(false, approvalRequested)
        assertEquals(false, unsafeExecuted)
        assertEquals(calls.map(ToolCall::wireId), receipts.map { it.toolCallId })
        assertEquals(listOf(ToolOutcomeStatus.FAILED, ToolOutcomeStatus.SUCCEEDED), receipts.map { it.toolStatus })
    }

    private fun oneToolBatch(calls: List<ToolCall>, checkReplay: (LlmChatRequest) -> Unit = {}) = object : LlmAdapter {
        private var first = true
        override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
            val log = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock")
            if (first) {
                first = false
                return LlmChatResult("", toolCalls = calls, requestLog = log)
            }
            checkReplay(request)
            return LlmChatResult("Done", requestLog = log)
        }
        override suspend fun fetchModels(preset: ModelPreset): List<String> = emptyList()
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
