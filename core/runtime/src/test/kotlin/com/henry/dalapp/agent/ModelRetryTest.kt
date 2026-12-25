package com.henry.dalapp.agent

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelRetryTest {
    private val preset = ModelPreset(name = "local", model = "test")
    private val question = AgentMessage(role = MessageRole.USER, content = "go")
    private fun log(code: Int) = RequestLogEntry(provider = preset.provider, model = preset.model, url = "mock", statusCode = code)
    private fun failure(code: Int, waitMs: Long? = null) = ProviderRequestException("test", log(code), waitMs)
    private fun adapter(call: (LlmChatRequest, (StreamDraft) -> Unit) -> LlmChatResult) = object : LlmAdapter {
        override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit) = call(request, onDraft)
        override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
    }

    private val events = mutableListOf<AgentRunEvent>()
    private val drafts = mutableListOf<AgentMessage>()
    private val retries get() = events.filterIsInstance<AgentRunEvent.ModelRetry>()
    private val statuses get() = events.filterIsInstance<AgentRunEvent.RequestLogged>().map { it.log.statusCode }
    private var approvals = 0
    private var prepared = 0
    private suspend fun run(agent: LlmAdapter, model: ModelPreset = preset, tools: ToolRegistry = ToolRegistry(),
                            effects: TurnEffects = TurnEffects(), continuation: ReplyContinuation? = null) =
        AgentRunner(agent).run(model, "", continuation?.history ?: listOf(question), tools, ApprovalMode.ASK,
            object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean { approvals++; return true }
            }, beforeRequest = { prepared++; null }, onStreamDraft = { drafts += it }, effects = effects,
            replyContinuation = continuation, onEvent = { events += it })

    @Test fun completedGroupMediaNeedsNoTextRetryOrEmptyAssistantHistoryRow() = runTest {
        val member = GroupMember("a", "A", "phone")
        val trigger = GroupEvent(text = "Draw", mentions = listOf(member.id))
        val thread = GroupThread("room", listOf(GroupEvent(profile = GroupProfile("G", listOf(member))), trigger))
        val turn = GroupTurn(GroupInput(thread, member.id, trigger.id))
        val picture = MessageAttachment(name = "draw.png", mimeType = "image/png", localPath = "draw", kind = AttachmentKind.IMAGE)
        val draw = object : AgentTool {
            override val definition = ToolDefinition(IMAGE_GENERATE_TOOL_NAME, "", JsonObject(emptyMap()), readOnly = false)
            override suspend fun execute(arguments: JsonObject) = ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}", attachments = listOf(picture))
        }
        var calls = 0
        val produced = run(adapter { _, _ ->
            when (++calls) {
                1 -> LlmChatResult("", toolCalls = listOf(ToolCall("draw", IMAGE_GENERATE_TOOL_NAME, "{}")), requestLog = log(200))
                2 -> LlmChatResult("", requestLog = log(200))
                else -> error("No retry after successful media")
            }
        }, tools = ToolRegistry(listOf(draw, turn.tool())))
        assertEquals(1, approvals)
        assertEquals(listOf(MessageRole.ASSISTANT, MessageRole.TOOL), produced.map { it.role })
        assertEquals(GroupOutput("", emptyList(), trigger.id, listOf(picture)), turn.result(produced))
    }

    @Test fun httpAndProxyFailuresUseExactlyOnePostPerAttemptAndOneDraft() = runTest {
        val posts = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                posts.add(it.requestBody.bufferedReader().readText())
                val code = when (posts.size) { 1 -> 503; 2 -> 502; else -> 200 }
                val body = when (posts.size) {
                    1 -> { it.responseHeaders.add("Retry-After", "0"); "busy" }
                    2 -> { it.responseHeaders.add("retry-after-ms", "6000"); "busy" }
                    3 -> """data: {"choices":[{"finish_reason":"Proxy error (HTTP 504)","delta":{}}]}"""
                    else -> """data: {"choices":[{"finish_reason":"stop","delta":{"content":"done"}}]}"""
                }.plus("\n\n").toByteArray()
                it.sendResponseHeaders(code, body.size.toLong())
                it.responseBody.write(body)
            }
        }
        server.start()
        try {
            val result = run(DirectLlmClient(), preset.copy(baseUrl = "http://127.0.0.1:${server.address.port}"))
            assertEquals("done", result.single().content)
            assertEquals(4, posts.size)
            assertEquals(1, posts.distinct().size)
            assertEquals(1, prepared)
            assertEquals(listOf(503, 502, 200, 200), statuses)
            assertEquals(listOf(503, 502, 504), retries.map { it.status })
            assertEquals(listOf(1000L, 6000L, 4000L), retries.map { it.waitMs })
            assertEquals(listOf(result.single().id), drafts.map { it.id }.distinct())
        } finally { server.stop(0) }
    }

    @Test fun httpStreamEndingWithoutFinishMarkerContinuesFromItsLastText() = runTest {
        val posts = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                posts.add(it.requestBody.bufferedReader().readText())
                val body = (if (posts.size == 1) {
                    """data: {"choices":[{"delta":{"content":"part-one"}}]}"""
                } else {
                    """data: {"choices":[{"finish_reason":"stop","delta":{"content":" part-two"}}]}"""
                }).plus("\n\n").toByteArray()
                it.sendResponseHeaders(200, body.size.toLong())
                it.responseBody.write(body)
            }
        }
        server.start()
        try {
            val result = run(DirectLlmClient(), preset.copy(baseUrl = "http://127.0.0.1:${server.address.port}"))
            assertEquals("part-one part-two", result.single().content)
            assertEquals(2, posts.size)
            assertTrue(posts.last().contains("part-one"))
            assertEquals(ReplyIssue.INCOMPLETE, retries.single().issue)
            assertEquals(listOf(200, 200), statuses)
        } finally { server.stop(0) }
    }

    @Test fun retriesResetAfterToolWithoutReplayingApprovalExecutionOrCheckpoint() = runTest {
        var executed = 0
        val tool = object : AgentTool {
            override val definition = ToolDefinition("write", "write", JsonObject(emptyMap()), readOnly = false)
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                executed++
                return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
            }
        }
        val requests = mutableListOf<LlmChatRequest>()
        val result = run(adapter({ request, _ ->
            requests += request
            when (requests.size) {
                4 -> LlmChatResult("", toolCalls = listOf(ToolCall("id", "write", "{}")), requestLog = log(200))
                8 -> LlmChatResult("done", requestLog = log(200))
                else -> throw failure(500)
            }
        }), tools = ToolRegistry(listOf(tool)))
        assertEquals(1, executed)
        assertEquals(1, approvals)
        assertEquals(2, prepared)
        assertEquals(listOf(1, 2, 3, 1, 2, 3), retries.map { it.attempt })
        assertEquals(1, events.count { it is AgentRunEvent.ToolFinished })
        assertEquals("done", result.last().content)
        assertEquals(MessageRole.TOOL, requests.last().messages.last().role)
        requests.chunked(4).forEach { batch -> batch.forEach { assertSame(batch.first(), it) } }
    }

    @Test fun manualContinuationAfterExhaustionUsesTheSameSettledWeatherReceipt() = runTest {
        var searches = 0
        var requests = 0
        val search = object : AgentTool {
            override val definition = ToolDefinition("weather", "", JsonObject(emptyMap()), readOnly = false)
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                searches++
                return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, """{"temperature":26}""")
            }
        }
        val effects = TurnEffects()
        val llm = adapter { request, _ ->
            when (++requests) {
                1 -> LlmChatResult("", toolCalls = listOf(ToolCall("s", "weather", "{}")), requestLog = log(200))
                in 2..5 -> throw failure(503)
                else -> {
                    assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.TOOL), request.messages.map { it.role })
                    assertEquals(question, request.messages.first())
                    assertEquals(events.filterIsInstance<AgentRunEvent.ToolFinished>().single().message, request.messages.last())
                    LlmChatResult("26°C", requestLog = log(200))
                }
            }
        }
        val tools = ToolRegistry(listOf(search))
        assertTrue(runCatching { run(llm, tools = tools, effects = effects) }.exceptionOrNull() is ProviderRequestException)
        val batch = events.filterIsInstance<AgentRunEvent.AssistantCommitted>().single().message
        val receipt = events.filterIsInstance<AgentRunEvent.ToolFinished>().single().message
        val marker = AgentMessage(role = MessageRole.NOTICE, isError = true, recovery = checkNotNull(effects.replyRecovery))
        val resume = checkNotNull(listOf(question, batch, receipt, marker).replyContinuation())
        val result = run(llm, tools = tools, continuation = resume)
        assertEquals("26°C", result.single().content)
        assertEquals(6, requests)
        assertEquals(1, searches)
        assertEquals(1, approvals)
        assertEquals(2, prepared)
        assertEquals(null, listOf(question, batch, marker).replyContinuation())
        assertEquals(null, listOf(question, batch, receipt.copy(toolStatus = ToolOutcomeStatus.UNCONFIRMED), marker).replyContinuation())
        assertEquals(null, listOf(question, batch, receipt, marker.copy(requiresReview = true)).replyContinuation())
        assertEquals(null, listOf(question, batch, receipt, marker, question.copy(id = "new")).replyContinuation())
    }

    @Test fun repeatedInterruptionsKeepOnePrefixAndOneAnswerIdentity() = runTest {
        val effects = TurnEffects()
        var calls = 0
        val llm = adapter { _, _ ->
            val text = listOf("A", "B", "C", "D")[calls++]
            LlmChatResult(text, completionState = if (calls == 4) CompletionState.COMPLETE else CompletionState.TRUNCATED,
                requestLog = log(200))
        }
        assertTrue(runCatching { run(llm, effects = effects) }.exceptionOrNull() is InterruptedReply)
        val partial = drafts.last().copy(isStreaming = false)
        assertEquals("AB", partial.content)
        val marker = AgentMessage(role = MessageRole.NOTICE, recovery = checkNotNull(effects.replyRecovery))
        val resume = checkNotNull(listOf(question, partial, marker).replyContinuation())
        val answer = run(llm, continuation = resume).single()
        assertEquals(partial.id, answer.id)
        assertEquals("ABCD", answer.content)
        assertEquals(1, prepared)
        assertEquals(1, events.filterIsInstance<AgentRunEvent.AssistantCommitted>().size)
    }

    @Test fun noRecoveryWithoutProgressOrAfterUncertainEffects() = runTest {
        val empty = TurnEffects()
        assertTrue(runCatching { run(adapter { _, _ -> throw failure(503) }, effects = empty) }.isFailure)
        assertEquals(null, empty.replyRecovery)
        val uncertain = TurnEffects().apply { lost() }
        val llm = adapter { _, emit -> emit(StreamDraft("partial")); throw failure(503) }
        assertTrue(runCatching { run(llm, effects = uncertain) }.isFailure)
        assertEquals(null, uncertain.replyRecovery)
    }

    @Test fun exhaustionPropagatesLastErrorAndLogsEachAttempt() = runTest {
        val errors = listOf(502, 504, 429, 503).map { failure(it) }
        var sent = 0
        val error = runCatching { run(adapter { _, _ -> throw errors[sent++] }) }.exceptionOrNull()
        assertSame(errors.last(), error)
        assertEquals(4, sent)
        assertEquals(listOf(502, 504, 429, 503), statuses)
        assertEquals(listOf(1000L, 2000L, 4000L), retries.map { it.waitMs })
        assertTrue(events.none { it is AgentRunEvent.AssistantCommitted })
    }

    @Test fun partialThoughtsAfterWriteRetryOnlyTheModelWithItsReceipt() = runTest {
        var writes = 0
        val tool = object : AgentTool {
            override val definition = ToolDefinition("write", "write", JsonObject(emptyMap()), readOnly = false)
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                writes++
                return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
            }
        }
        var calls = 0
        val result = run(adapter({ request, emit ->
            when (++calls) {
                1 -> LlmChatResult("", toolCalls = listOf(ToolCall("id", "write", "{}")), requestLog = log(200))
                2 -> {
                    emit(StreamDraft(thoughts = listOf(ThoughtBlock(text = "thinking"))))
                    throw ProviderRequestException("reset", log(200), failureStatus = null,
                        retryable = true, issue = ReplyIssue.DISCONNECTED)
                }
                else -> {
                    assertEquals(MessageRole.TOOL, request.messages.last().role)
                    LlmChatResult("done", requestLog = log(200))
                }
            }
        }), tools = ToolRegistry(listOf(tool)))
        assertEquals("done", result.last().content)
        assertEquals(1, writes)
        assertEquals(1, approvals)
        assertEquals(2, prepared)
        assertEquals(ReplyIssue.DISCONNECTED, retries.single().issue)
    }

    @Test fun truncationJoinsOnlyVisibleTextAndDoesNotPersistRecoveryPrompt() = runTest {
        var calls = 0
        val result = run(adapter { req, emit ->
            if (++calls == 1) {
                emit(StreamDraft("first"))
                LlmChatResult("first", completionState = CompletionState.TRUNCATED, requestLog = log(200))
            } else {
                assertEquals(listOf(question.content, "first"), req.messages.dropLast(1).map { it.content })
                emit(StreamDraft(" second"))
                LlmChatResult(" second", providerPayloadJson = "suffix-only", requestLog = log(200))
            }
        })
        assertEquals("first second", result.single().content)
        assertEquals(null, result.single().providerPayloadJson)
        assertEquals("first second", drafts.last().content)
        assertTrue(retries.single().continuing)
        assertEquals(1, prepared)
    }

    @Test fun recoveryThatCannotFitKeepsPartialDraftWithoutSendingAgain() = runTest {
        val model = preset.copy(contextLength = 4_096, maxOutputTokens = 512)
        val partial = "文".repeat(8_000)
        var sent = 0
        val error = runCatching { run(adapter { _, _ ->
            sent++
            LlmChatResult(partial, completionState = CompletionState.TRUNCATED, requestLog = log(200))
        }, model) }.exceptionOrNull()
        assertTrue(error is CompactionFailure)
        assertEquals(1, sent)
        assertEquals(partial, drafts.last().content)
        assertEquals(1, prepared)
        assertTrue(events.none { it is AgentRunEvent.AssistantCommitted })
    }

    @Test fun missingFinishMarkerWithProvisionalCallNeverDispatchesIt() = runTest {
        var calls = 0
        val result = run(adapter { _, emit ->
            if (++calls == 1) {
                val pending = listOf(ToolCall("x", "write", "{}"))
                emit(StreamDraft(provisionalToolCalls = pending))
                LlmChatResult("", toolCalls = pending, completionState = CompletionState.INCOMPLETE, requestLog = log(200))
            } else LlmChatResult("done", requestLog = log(200))
        })
        assertEquals("done", result.single().content)
        assertEquals(0, approvals)
        assertTrue(events.none { it is AgentRunEvent.ToolStarted })
        assertEquals(ReplyIssue.TOOL_ARGUMENTS, retries.single().issue)
    }

    @Test fun emptyAnswersGetOneCorrectionAndLogTheActualFailure() = runTest {
        var calls = 0
        val failure = runCatching { run(adapter { _, _ ->
            calls++
            LlmChatResult("", thoughts = listOf(ThoughtBlock(text = "thinking")), requestLog = log(200))
        }) }.exceptionOrNull()
        assertEquals(ReplyIssue.THOUGHT_ONLY, (failure as InterruptedReply).issue)
        assertEquals(2, calls)
        assertTrue(events.filterIsInstance<AgentRunEvent.RequestLogged>().all { it.log.errorMessage == ReplyIssue.THOUGHT_ONLY.label })
        assertTrue(events.none { it is AgentRunEvent.AssistantCommitted })
    }

    @Test fun emptyAnswerWithDeliveryToolsIsAskedToDeliver() = runTest {
        val tools = ToolRegistry(createDeliverResponseTools(DeliverResponseConfig(enabled = true)))
        val requests = mutableListOf<LlmChatRequest>()
        val result = run(adapter { request, _ ->
            requests += request
            if (requests.size == 1) LlmChatResult("", requestLog = log(200))
            else LlmChatResult("", toolCalls = listOf(ToolCall("d", DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
                """{"body":"done"}""")), requestLog = log(200))
        }, tools = tools)
        assertTrue(DeliverResponseProtocol.DELIVERY_FINAL_STEP in requests.last().messages.last().content)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, result.last().toolStatus)
    }

    @Test fun permanentFailureAfterPartialOutputIsNeverReplayed() = runTest {
        val error = failure(403)
        assertSame(error, runCatching { run(adapter { _, emit -> emit(StreamDraft("partial")); throw error }) }.exceptionOrNull())
        assertTrue(retries.isEmpty())
    }

    @Test fun noReplayOnAuthPermanentErrorsLongWaitOrAmbiguousDisconnect() = runTest {
        for (error in listOf(failure(400), failure(401), failure(403), failure(404), failure(501), failure(503, 30_001),
                failure(429, 60_000), SocketException("reset after upload"))) {
            var sent = 0
            assertSame(error, runCatching { run(adapter { _, _ -> sent++; throw error }) }.exceptionOrNull())
            assertEquals(1, sent)
        }
        assertTrue(retries.isEmpty())
    }

    @Test fun stopDuringCooldownCancelsNextPost() = runTest {
        val failed = CompletableDeferred<Unit>()
        var calls = 0
        val job = launch { run(adapter { _, _ -> calls++; failed.complete(Unit); throw failure(429, 20_000) }) }
        failed.await()
        assertEquals(20_000L, retries.single().waitMs)
        job.cancelAndJoin()
        assertEquals(1, calls)
        assertEquals(listOf(429), statuses)
    }
}
