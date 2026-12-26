package com.henry.dalapp.agent

import com.henry.dalapp.network.NetworkRoute
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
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

    @Test fun aCommittedGroupImageNeedsNoRegenerationWhenOnlyTheDeliveryIsMissing() = runTest {
        val member = GroupMember("a", "A", "phone")
        val trigger = GroupEvent(text = "Draw", mentions = listOf(member.id))
        val thread = GroupThread("room", listOf(GroupEvent(profile = GroupProfile("G", listOf(member))), trigger))
        val input = GroupInput(thread, member.id, trigger.id)
        val picture = MessageAttachment(name = "draw.png", mimeType = "image/png", localPath = "draw", kind = AttachmentKind.IMAGE)
        val draw = object : AgentTool {
            override val definition = ToolDefinition(IMAGE_GENERATE_TOOL_NAME, "", JsonObject(emptyMap()), readOnly = false)
            override suspend fun execute(arguments: JsonObject) = ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}", attachments = listOf(picture))
        }
        for (enabled in listOf(false, true)) {
            val turn = GroupTurn(input, delivery = DeliverResponseConfig(enabled = enabled))
            val priorApprovals = approvals
            var calls = 0
            val produced = run(adapter { _, _ ->
                when (++calls) {
                    1 -> LlmChatResult("", toolCalls = listOf(ToolCall("draw", IMAGE_GENERATE_TOOL_NAME, "{}")), requestLog = log(200))
                    2 -> LlmChatResult("", requestLog = log(200))
                    3 -> LlmChatResult("", toolCalls = listOf(ToolCall("d", DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
                        """{"body":"Chart"}""")), requestLog = log(200))
                    else -> error("Unexpected retry")
                }
            }, tools = ToolRegistry(turn.replyTools() + draw, group = turn))
            assertEquals(if (enabled) 3 else 2, calls)
            assertEquals(priorApprovals + 1, approvals)
            assertEquals(1, produced.count { it.toolName == IMAGE_GENERATE_TOOL_NAME })
            assertTrue(produced.none { it.role == MessageRole.ASSISTANT && it.toolCalls.isEmpty() })
            assertEquals(GroupOutput(if (enabled) "Chart" else "", emptyList(), trigger.id, listOf(picture)), turn.result(produced))
        }
    }

    @Test fun onlyAppGatewayPostsRetirePlaintextSocketsWithoutAResponseCloseHeader() = runTest {
        MockWebServer().use { gateway ->
            gateway.start(InetAddress.getByName("127.0.0.1"), 0)
            val address = InetSocketAddress("127.0.0.1", gateway.port)
            val remote = preset.copy(baseUrl = "http://model.invalid")
            val client = DirectLlmClient()
            suspend fun post(model: ModelPreset, llm: DirectLlmClient = client): mockwebserver3.RecordedRequest {
                val event = """data: {"choices":[{"finish_reason":"stop","delta":{"content":"done"}}]}"""
                gateway.enqueue(MockResponse.Builder().body("$event\n\n").build())
                llm.streamChat(LlmChatRequest(model, "", listOf(question)))
                return gateway.takeRequest()
            }
            try {
                NetworkRoute.install(address)
                val first = post(remote)
                val second = post(remote)
                assertEquals("close", first.headers["Connection"])
                assertTrue(first.connectionIndex != second.connectionIndex)
                val local = post(preset.copy(baseUrl = "http://127.0.0.1:${gateway.port}"))
                assertTrue(!local.headers["Connection"].equals("close", ignoreCase = true))
            } finally { NetworkRoute.install(null) }
            val other = DirectLlmClient(NetworkRoute.httpBuilder().proxy(gateway.proxyAddress).build())
            assertTrue(!post(remote, other).headers["Connection"].equals("close", ignoreCase = true))
        }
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

    @Test fun missingStreamEndRetriesIdenticalRequestWithoutAppendingPartialText() = runTest {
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
            assertEquals("part-two", result.single().content.trim())
            assertEquals(2, posts.size)
            assertEquals(posts.first(), posts.last())
            assertEquals(ReplyIssue.INCOMPLETE, retries.single().issue)
            assertEquals(listOf(200, 200), statuses)
        } finally { server.stop(0) }
    }

    private var writes = 0
    private val writeTools = ToolRegistry(listOf(object : AgentTool {
        override val definition = ToolDefinition("write", "write", JsonObject(emptyMap()), readOnly = false)
        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            writes++
            return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
        }
    }))

    @Test fun disconnectBeforeHeadersAfterAWriteRetriesOnlyThePostWithItsReceipt() = runTest {
        MockWebServer().use { server ->
            server.start()
            val call = """{"index":0,"id":"w","type":"function","function":{"name":"write","arguments":"{}"}}"""
            val first = """data: {"choices":[{"finish_reason":"tool_calls","delta":{"tool_calls":[$call]}}]}"""
            val last = """data: {"choices":[{"finish_reason":"stop","delta":{"content":"done"}}]}"""
            server.enqueue(MockResponse.Builder().body("$first\n\n").build())
            server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
            server.enqueue(MockResponse.Builder().body("$last\n\n").build())
            val model = preset.copy(baseUrl = server.url("/").toString(), supportsTools = true)
            val result = run(DirectLlmClient(), model, writeTools)
            assertEquals("done", result.last().content)
            assertEquals(1, writes)
            assertEquals(1, approvals)
            assertEquals(2, prepared)
            assertEquals(1, events.count { it is AgentRunEvent.ToolFinished })
            assertEquals(listOf(200, null, 200), statuses)
            assertEquals(1, retries.single().attempt)
            assertEquals(3, server.requestCount)
            val posts = List(3) { server.takeRequest().body!!.utf8() }
            assertEquals(posts[1], posts[2])
            val messages = AgentJson.parseToJsonElement(posts[2]).jsonObject.getValue("messages").jsonArray
            assertEquals("w", messages.last().jsonObject.getValue("tool_call_id").jsonPrimitive.content)
        }
    }

    @Test fun retriesResetAfterToolWithoutReplayingApprovalExecutionOrCheckpoint() = runTest {
        val requests = mutableListOf<LlmChatRequest>()
        val result = run(adapter({ request, _ ->
            requests += request
            when (requests.size) {
                4 -> LlmChatResult("", toolCalls = listOf(ToolCall("id", "write", "{}")), requestLog = log(200))
                8 -> LlmChatResult("done", requestLog = log(200))
                else -> throw failure(500)
            }
        }), tools = writeTools)
        assertEquals(1, writes)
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

    @Test fun threeToolsThen503WithoutProseRetriesOnlyTheFailedStepAndCanCallANewTool() = runTest {
        val effects = TurnEffects()
        val executed = mutableListOf<String>()
        val tools = ToolRegistry(listOf("location", "weather", "forecast", "alerts").map { name ->
            object : AgentTool {
                override val definition = ToolDefinition(name, "", JsonObject(emptyMap()), readOnly = false)
                override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                    executed += name
                    return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
                }
            }
        })
        val requests = mutableListOf<LlmChatRequest>()
        val llm = adapter { request, _ ->
            requests += request
            when (requests.size) {
                1 -> LlmChatResult("", toolCalls = listOf("location", "weather", "forecast").map { ToolCall(it, it, "{}") }, requestLog = log(200))
                in 2..5 -> throw failure(503)
                6 -> LlmChatResult("", toolCalls = listOf(ToolCall("new", "alerts", "{}")), requestLog = log(200))
                else -> LlmChatResult("26°C", requestLog = log(200))
            }
        }
        assertTrue(runCatching { run(llm, tools = tools, effects = effects) }.exceptionOrNull() is ProviderRequestException)
        assertEquals(ReplyRecovery(3), effects.replyRecovery)
        val history = listOf(question) + events.filterIsInstance<AgentRunEvent.AssistantCommitted>().single().message +
            events.filterIsInstance<AgentRunEvent.ToolFinished>().map { it.message }
        val marker = AgentMessage(role = MessageRole.NOTICE, isError = true, recovery = effects.replyRecovery)
        val resume = checkNotNull((history + marker).replyContinuation())
        val answer = run(llm, tools = tools, continuation = resume)
        assertEquals("26°C", answer.last().content)
        assertEquals(7, requests.size)
        requests.subList(1, 6).forEach { assertEquals(history, it.messages) }
        assertEquals(listOf("location", "weather", "forecast", "alerts"), executed)
        assertEquals(4, approvals)
        assertEquals(3, prepared)
        assertEquals(null, (history.dropLast(1) + marker).replyContinuation())
    }

    @Test fun firstRequestCanRetryWithoutOutputButUnknownEffectsCannot() = runTest {
        val empty = TurnEffects()
        assertTrue(runCatching { run(adapter { _, _ -> throw failure(503) }, effects = empty) }.isFailure)
        assertEquals(ReplyRecovery(0), empty.replyRecovery)
        val marker = AgentMessage(role = MessageRole.NOTICE, isError = true, recovery = empty.replyRecovery)
        val resume = checkNotNull(listOf(question, marker).replyContinuation())
        assertEquals(listOf(question), resume.history)
        assertEquals(null, listOf(question, marker.copy(isError = false)).replyContinuation())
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
        }), tools = writeTools)
        assertEquals("done", result.last().content)
        assertEquals(1, writes)
        assertEquals(1, approvals)
        assertEquals(2, prepared)
        assertEquals(ReplyIssue.DISCONNECTED, retries.single().issue)
    }

    @Test fun manualRetryDiscardsStreamingDraftAndUsesOnlyCommittedInput() = runTest {
        val effects = TurnEffects()
        val requests = mutableListOf<LlmChatRequest>()
        val llm = adapter { request, emit ->
            requests += request
            if (requests.size <= 4) {
                emit(StreamDraft("partial"))
                throw ProviderRequestException("reset", log(200), failureStatus = null,
                    retryable = true, issue = ReplyIssue.DISCONNECTED)
            }
            LlmChatResult("replacement", providerPayloadJson = "complete", requestLog = log(200))
        }
        assertTrue(runCatching { run(llm, effects = effects) }.exceptionOrNull() is ProviderRequestException)
        val draft = drafts.last().copy(isStreaming = false)
        val marker = AgentMessage(role = MessageRole.NOTICE, isError = true, recovery = effects.replyRecovery)
        assertEquals(null, listOf(question, draft).replyContinuation())
        val resume = checkNotNull(listOf(question, draft, marker).replyContinuation())
        assertEquals(draft, resume.discardedDraft)
        assertEquals(ReplyRecovery(0), resume.recovery)
        val answer = run(llm, continuation = resume).single()
        assertEquals(5, requests.size)
        requests.forEach { assertEquals(listOf(question), it.messages) }
        assertTrue(answer.id != draft.id)
        assertEquals("replacement", answer.content)
        assertEquals("complete", answer.providerPayloadJson)
        assertEquals(1, prepared)
    }

    @Test fun outputLimitIsNotADisconnectOrATextContinuation() = runTest {
        val effects = TurnEffects()
        var sent = 0
        val error = runCatching { run(adapter { _, emit ->
            sent++
            emit(StreamDraft("partial"))
            LlmChatResult("partial", completionState = CompletionState.TRUNCATED, requestLog = log(200))
        }, effects = effects) }.exceptionOrNull()
        assertEquals(ReplyIssue.TRUNCATED, (error as InterruptedReply).issue)
        assertEquals(1, sent)
        assertEquals(null, effects.replyRecovery)
        assertTrue(retries.isEmpty())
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

    @Test fun ambiguousCallIdsRejectTheWholeBatchBeforeApprovalButCanBeReusedInAnotherBatch() = runTest {
        val first = ToolCall("one", "write", "{}", providerId = "wire")
        val valid = listOf(first, ToolCall("two", "write", "{}", providerId = "two"))
        for (second in listOf(first.copy(providerId = "other"), first.copy(id = "two"),
            first.copy(id = "wire", providerId = "other"), first.copy(id = "two", providerId = "one"))) {
            events.clear()
            val prior = approvals
            var step = 0
            val rows = run(adapter { _, _ ->
                when (++step) {
                    1 -> LlmChatResult("", toolCalls = listOf(first, second), requestLog = log(200))
                    2, 3 -> LlmChatResult("", toolCalls = valid, requestLog = log(200))
                    else -> LlmChatResult("Done", requestLog = log(200))
                }
            }, tools = writeTools)
            assertEquals(ReplyIssue.TOOL_ARGUMENTS, retries.single().issue)
            assertEquals(4, approvals - prior)
            assertEquals(approvals, writes)
            assertEquals(listOf(valid, valid), rows.filter { it.toolCalls.isNotEmpty() }.map { it.toolCalls })
            assertEquals(listOf("wire", "two", "wire", "two"), rows.mapNotNull { it.toolCallId })
        }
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

    @Test fun aMissingGroupDeliveryRetriesOnlyTheLastStepAndNeverPublishesDrafts() = runTest {
        val member = GroupMember("a", "A", "phone")
        val trigger = GroupEvent(text = "Check", mentions = listOf(member.id))
        val thread = GroupThread("room", listOf(GroupEvent(profile = GroupProfile("G", listOf(member))), trigger))
        val input = GroupInput(thread, member.id, trigger.id)
        val turn = GroupTurn(input, delivery = DeliverResponseConfig(enabled = true))
        val tools = ToolRegistry(turn.replyTools(), group = turn)
        var calls = 0
        val result = run(adapter { request, _ ->
            when (++calls) {
                1 -> LlmChatResult("Draft 1", toolCalls = listOf(ToolCall("review", DeliverResponseProtocol.READ_REQUIREMENTS_TOOL, "{}")), requestLog = log(200))
                2 -> LlmChatResult("Draft 2", requestLog = log(200))
                else -> {
                    assertEquals(1, request.messages.count { it.toolCallId == "review" })
                    assertTrue(request.messages.none { it.content == "Draft 2" })
                    LlmChatResult("Draft 3", toolCalls = listOf(ToolCall("d", DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
                        """{"body":"Ready"}""")), requestLog = log(200))
                }
            }
        }, tools = tools)
        assertEquals(3, calls)
        assertEquals(2, prepared)
        assertEquals(0, approvals)
        assertEquals(ReplyIssue.DELIVERY_REQUIRED, retries.single().issue)
        assertTrue(result.none { it.groupProgress() != null })
        assertEquals(GroupOutput("Ready", emptyList(), trigger.id), turn.result(result))

        val next = GroupTurn(input, delivery = turn.delivery)
        var attempts = 0
        val failure = runCatching { run(adapter { _, _ ->
            attempts++
            LlmChatResult("Missing", requestLog = log(200))
        }, tools = ToolRegistry(next.replyTools(), group = next)) }.exceptionOrNull()
        assertEquals(ReplyIssue.DELIVERY_REQUIRED, (failure as InterruptedReply).issue)
        assertEquals(2, attempts)
        assertTrue(events.filterIsInstance<AgentRunEvent.AssistantCommitted>().none { it.message.content == "Missing" })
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

    @Test fun noReplayOnAuthPermanentErrorsLongWaitOrUnclassifiedAdapterFailure() = runTest {
        for (error in listOf(failure(400), failure(401), failure(403), failure(404), failure(501), failure(503, 30_001),
                failure(429, 60_000), SocketException())) {
            var sent = 0
            assertSame(error, runCatching { run(adapter { _, _ -> sent++; throw error }) }.exceptionOrNull())
            assertEquals(1, sent)
        }
        assertTrue(retries.isEmpty())
    }

    @Test fun stopDuringCooldownCancelsNextPost() = runTest {
        val failed = CompletableDeferred<Unit>()
        var calls = 0
        val effects = TurnEffects()
        val job = launch { run(adapter { _, _ -> calls++; failed.complete(Unit); throw failure(429, 20_000) }, effects = effects) }
        failed.await()
        assertEquals(20_000L, retries.single().waitMs)
        job.cancelAndJoin()
        assertEquals(null, effects.replyRecovery)
        assertEquals(1, calls)
        assertEquals(listOf(429), statuses)
    }
}
