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
    private suspend fun run(agent: LlmAdapter, model: ModelPreset = preset, tools: ToolRegistry = ToolRegistry()) =
        AgentRunner(agent, maxSteps = 2).run(model, "", listOf(question), tools, ApprovalMode.ASK,
            object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean { approvals++; return true }
            }, beforeRequest = { prepared++; null }, onStreamDraft = { drafts += it }, onEvent = { events += it })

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

    @Test fun partialTextThoughtsAndToolsBlockReplayEvenIfLaterDraftIsEmpty() = runTest {
        for (part in listOf(StreamDraft("start"), StreamDraft(thoughts = listOf(ThoughtBlock(text = "thinking"))),
                StreamDraft(provisionalToolCalls = listOf(ToolCall("i", "write", "{}"))))) {
            var calls = 0
            val error = failure(503)
            val caught = runCatching { run(adapter { _, emit ->
                calls++; emit(part); emit(StreamDraft()); throw error
            }) }.exceptionOrNull()
            assertSame(error, caught)
            assertEquals(1, calls)
        }
        assertTrue(retries.isEmpty())
        assertEquals(0, approvals)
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
