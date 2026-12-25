package com.henry.dalapp.agent

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okio.Buffer
import java.io.IOException
import java.nio.charset.Charset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Exercise the registered tools and the HTTP boundary together, without a search subscription. */
class WebRetrievalTest {
    private val server = MockWebServer()
    private val client = WebToolsClient()
    private val tools = newRun()

    @Before fun start() = server.start()
    @After fun close() = server.close()

    private fun newRun(config: WebSearchConfig = WebSearchConfig()) = ToolRegistry(client.createTools(config))
    private fun url(path: String) = server.url(path).toString()
    private fun enqueue(text: String, type: String = "text/plain", code: Int = 200) {
        server.enqueue(MockResponse.Builder().code(code).addHeader("Content-Type", type).body(text).build())
    }

    private fun enqueueBytes(bytes: ByteArray, type: String = "text/html", code: Int = 200) {
        server.enqueue(MockResponse.Builder().code(code).addHeader("Content-Type", type).body(Buffer().write(bytes)).build())
    }

    private suspend fun ToolRegistry.invokeTool(name: String, arguments: JsonObject, ok: Boolean = true): JsonObject {
        val receipt = checkNotNull(find(name)).execute(arguments)
        assertEquals(if (ok) ToolOutcomeStatus.SUCCEEDED else ToolOutcomeStatus.FAILED, receipt.status)
        return AgentJson.parseToJsonElement(receipt.contentJson).jsonObject.also {
            assertEquals(JsonPrimitive(ok), it["ok"])
        }
    }

    private fun JsonObject.results() = getValue("results").jsonArray.map { it.jsonObject }
    private fun JsonObject.field(name: String) = getValue(name).jsonPrimitive.content
    private fun one(path: String, refresh: Boolean = false) = buildJsonObject {
        put("url", url(path))
        if (refresh) put("refresh", true)
    }
    private fun next(page: JsonObject) = buildJsonObject {
        put("reference", page.getValue("reference"))
        put("offset", page.getValue("nextOffset"))
    }

    @Test fun tavilyBasicRequestsOneRelevantChunkAndHonorsTheChannelCount() = runBlocking {
        val config = WebSearchConfig(WebSearchProvider.TAVILY, "fixture-tavily", url("/tavily"), maxResults = 1)
        enqueue("""{"results":[{"url":"https://one.example","content":"相关段落","raw_content":"full"},{"url":"https://two.example"}]}""", "application/json")
        val results = newRun(config).invokeTool(WEB_SEARCH_TOOL, buildJsonObject { put("query", "问题") }).results()
        assertEquals("相关段落", results.single().field("snippet"))
        val request = server.takeRequest()
        assertEquals("Bearer fixture-tavily", request.headers["Authorization"])
        assertNull(request.headers["x-api-key"])
        val body = AgentJson.parseToJsonElement(request.body!!.utf8()).jsonObject
        assertEquals("basic", body.field("search_depth"))
        assertEquals(JsonPrimitive(1), body["chunks_per_source"])
        assertEquals(JsonPrimitive(1), body["max_results"])
        assertFalse("include_raw_content" in body)
    }

    @Test fun concurrentSearchesUseIndependentRequestsWithoutOptingInPageState() = runBlocking {
        val entered = CountDownLatch(2)
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            entered.countDown()
            if (!entered.await(5, TimeUnit.SECONDS)) throw IOException("Second request did not arrive")
            chain.proceed(chain.request())
        }.build()
        val config = WebSearchConfig(WebSearchProvider.TAVILY, "fixture", url("/search"))
        val registered = WebToolsClient(transport).createTools(config)
        val search = registered.single { it.definition.name == WEB_SEARCH_TOOL }
        val inputs = listOf("first", "second").map { query -> buildJsonObject { put("query", query) } }
        assertTrue(inputs.all(search::supportsParallelExecution))
        assertTrue(registered.filter { it != search }.none { it.supportsParallelExecution(one("/page")) })
        repeat(2) { enqueue("""{"results":[{"url":"https://example.test","content":"fixture"}]}""", "application/json") }
        val registry = ToolRegistry(registered)
        val first = async { registry.invokeTool(WEB_SEARCH_TOOL, inputs[0]) }
        val second = async { registry.invokeTool(WEB_SEARCH_TOOL, inputs[1]) }
        assertEquals(inputs.map { it.field("query") }, listOf(first.await(), second.await()).map { it.field("query") })
        val requests = List(2) { AgentJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject }
        assertEquals(inputs.map { it.field("query") }.toSet(), requests.map { it.field("query") }.toSet())
        assertEquals(2, server.requestCount)
    }

    @Test fun exaReadsHighlightsRatherThanAnUnrelatedStartOfPage() = runBlocking {
        val config = WebSearchConfig(WebSearchProvider.EXA, "fixture-exa", url("/exa"))
        val tail = "🦊".repeat(WEB_SNIPPET_CHARS)
        enqueue("""{"results":[{"url":"https://one.example","highlights":["证据","$tail"],"text":"menu"}]}""", "application/json")
        val result = newRun(config).invokeTool(WEB_SEARCH_TOOL, buildJsonObject {
            put("query", "wildlife"); put("max_results", 3)
        }).results().single()
        assertEquals("证据\n" + "🦊".repeat(WEB_SNIPPET_CHARS - 3), result.field("snippet"))
        val request = server.takeRequest()
        assertEquals("fixture-exa", request.headers["x-api-key"])
        assertNull(request.headers["Authorization"])
        val body = AgentJson.parseToJsonElement(request.body!!.utf8()).jsonObject
        assertEquals(JsonPrimitive(3), body["numResults"])
        val contents = body.getValue("contents").jsonObject
        assertEquals(JsonPrimitive(WEB_SNIPPET_CHARS), contents.getValue("highlights").jsonObject["maxCharacters"])
        assertFalse("text" in contents)
    }

    @Test fun paidSearchDoesNotFollowCrossOriginRedirect() = runBlocking {
        val redirected = MockWebServer().also { it.start() }
        try {
            redirected.enqueue(MockResponse(body = "destination"))
            val redirect = MockResponse.Builder().code(302).addHeader("Location", redirected.url("/search").toString()).build()
            server.enqueue(redirect)
            val config = WebSearchConfig(WebSearchProvider.EXA, "secret-key", url("/search"))
            newRun(config).invokeTool(WEB_SEARCH_TOOL, buildJsonObject { put("query", "redirect") }, ok = false)
            assertEquals(1, server.requestCount)
            assertEquals(0, redirected.requestCount)
            server.enqueue(redirect)
            val page = tools.invokeTool(WEB_FETCH_TOOL, one("/page")).results().single()
            assertEquals("destination", page.field("content"))
            assertEquals(1, redirected.requestCount)
            assertNull(redirected.takeRequest().headers["x-api-key"])
        } finally {
            redirected.close()
        }
    }

    @Test fun paidSearch503RetryAfterZeroIsSentOnce() = runBlocking {
        server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0").body("reflected secret-key").build())
        enqueue("""{"results":[]}""", "application/json")
        val config = WebSearchConfig(WebSearchProvider.TAVILY, "secret-key", url("/search"))
        val result = newRun(config).invokeTool(WEB_SEARCH_TOOL, buildJsonObject { put("query", "retry") }, ok = false)
        assertFalse(result.toString().contains(config.apiKey))
        assertEquals(1, server.requestCount)
    }

    @Test fun searchRequiresOneUsableActiveChannelAndCannotFollowAChangedGrant() = runBlocking {
        val original = WebSearchConfig(WebSearchProvider.EXA, "key", url("/search"))
        val disabled = listOf(WebSearchConfig(), original.copy(apiKey = "  "), original.copy(endpointOverride = "file:///local"))
        for (config in disabled) {
            val registry = newRun(config)
            assertNull(registry.find(WEB_SEARCH_TOOL))
            assertTrue(registry.find(WEB_FETCH_TOOL) != null)
            assertTrue(runCatching { client.search(config, "query") }.isFailure)
        }
        var current: WebSearchConfig? = original
        var pages = true
        val registry = ToolRegistry(client.createTools(original, currentSearch = { current }, pagesCurrent = { pages }))
        val search = checkNotNull(registry.find(WEB_SEARCH_TOOL)).prepare(buildJsonObject { put("query", "question") })
        val fetch = checkNotNull(registry.find(WEB_FETCH_TOOL)).prepare(one("/page"))
        current = original.copy(endpointOverride = url("/other"))
        pages = false
        assertEquals(ToolOutcomeStatus.FAILED, search().status)
        assertEquals(ToolOutcomeStatus.FAILED, fetch().status)
        assertEquals(0, server.requestCount)
    }

    @Test fun revokingWebPageAccessBlocksPreviouslyCachedContentButNotSearch() = runBlocking {
        val config = WebSearchConfig(WebSearchProvider.TAVILY, "key", url("/search"))
        var pages = true
        val registry = ToolRegistry(client.createTools(config, pagesCurrent = { pages }))
        enqueue("page body")
        val args = buildJsonObject { put("url", url("/one")); put("max_chars", 2) }
        val saved = registry.invokeTool(WEB_FETCH_TOOL, args).results().single()
        pages = false
        registry.invokeTool(WEB_READ_MORE_TOOL, next(saved), ok = false)
        registry.invokeTool(WEB_FETCH_TOOL, args, ok = false)
        assertEquals(1, server.requestCount)
        enqueue("""{"results":[]}""", "application/json")
        registry.invokeTool(WEB_SEARCH_TOOL, buildJsonObject { put("query", "fixture") })
        assertEquals(2, server.requestCount)
    }

    @Test fun invalidSearchKeyAndMalformedResponseNeverReachTheReceipt() = runBlocking {
        val invalidKey = WebSearchConfig(WebSearchProvider.EXA, "secret-key\nleak", url("/search"))
        assertNull(newRun(invalidKey).find(WEB_SEARCH_TOOL))
        val invalid = checkNotNull(runCatching { client.search(invalidKey, "secret") }.exceptionOrNull())
        assertFalse(invalid.stackTraceToString().contains("secret-key"))
        assertFalse(invalid.stackTraceToString().contains("leak"))
        assertEquals(0, server.requestCount)

        val config = WebSearchConfig(WebSearchProvider.EXA, "fixture-sensitive-token", url("/search"))
        enqueue("not-json ${config.apiKey}", "application/json")
        val malformed = newRun(config).invokeTool(WEB_SEARCH_TOOL, buildJsonObject { put("query", "malformed") }, ok = false)
        assertFalse(malformed.toString().contains(config.apiKey))
        assertEquals(1, server.requestCount)

        enqueue("not-json ${config.apiKey}", "application/json")
        val error = checkNotNull(runCatching { client.search(config, "direct") }.exceptionOrNull())
        assertFalse(error.stackTraceToString().contains(config.apiKey))
        assertEquals(2, server.requestCount)
    }

    @Test fun htmlUsesHttpCharsetBeforeConflictingMetaDeclaration() = runBlocking {
        enqueueBytes("<html><head><meta charset=gbk></head><body><main><p>你好</p></main></body></html>".toByteArray(Charsets.UTF_8), "text/html; charset=utf-8")
        val page = tools.invokeTool(WEB_FETCH_TOOL, one("/utf8")).results().single()
        assertTrue(page.field("content").contains("你好"))
    }

    @Test fun htmlWithoutHttpCharsetUsesMetaCharsetFromTheLimitedByteStream() = runBlocking {
        val html = "<html><head><meta charset=gbk></head><body><main><p>你好</p></main></body></html>"
        enqueueBytes(html.toByteArray(Charset.forName("GBK")), "text/html")
        val page = tools.invokeTool(WEB_FETCH_TOOL, one("/gbk")).results().single()
        assertTrue(page.field("content").contains("你好"))
    }

    @Test fun htmlWithoutHttpOrMetaCharsetUsesItsByteOrderMark() = runBlocking {
        val html = "<main><p>中文正文</p></main>"
        enqueueBytes(html.toByteArray(Charsets.UTF_16))
        val page = tools.invokeTool(WEB_FETCH_TOOL, one("/bom")).results().single()
        assertEquals("中文正文", page.field("content"))
    }

    @Test fun batchSharesItsBudgetInOrderAndReturnsEachDistinctPageEvenOnPartialFailure() = runBlocking {
        assertNull(tools.find(WEB_SEARCH_TOOL))
        enqueue("<main><p>短文</p></main><nav>links</nav>", "text/html")
        val small = tools.invokeTool(WEB_FETCH_TOOL, one("/small")).results().single()
        repeat(2) { enqueue("x".repeat(WEB_RESULT_CHARS)) }
        val targets = listOf(url("/a#heading"), url("/small"), url("/a#again"), "file:///invalid", url("/b"))
        val receipt = tools.invokeTool(WEB_FETCH_TOOL, buildJsonObject {
            put("urls", JsonArray(targets.map { JsonPrimitive(it) }))
        })
        val pages = receipt.results()
        assertEquals(listOf(url("/a"), url("/small"), url("/b")), pages.map { it.field("url") })
        assertEquals(small, pages[1])
        assertEquals("短文", small.field("content"))
        assertEquals(JsonNull, small["nextOffset"])
        assertEquals(WEB_RESULT_CHARS, pages.sumOf { it.field("content").length })
        assertEquals(pages.first().field("content").length, pages.last().field("content").length)
        assertEquals("file:///invalid", receipt.getValue("failures").jsonArray.single().jsonObject.field("url"))
        assertEquals(3, server.requestCount)
    }

    @Test fun oneHttpErrorDoesNotDiscardOtherSourcesOrPoisonTheNextRead() = runBlocking {
        enqueue("evidence")
        enqueue("unavailable", code = 503)
        val targets = listOf(url("/one"), url("/two"))
        val result = tools.invokeTool(WEB_FETCH_TOOL, buildJsonObject {
            put("urls", JsonArray(targets.map { JsonPrimitive(it) }))
        })
        val page = result.results().single()
        val failed = result.getValue("failures").jsonArray.single().jsonObject
        assertEquals("evidence", page.field("content"))
        assertEquals(targets.toSet(), setOf(page.field("url"), failed.field("url")))
        enqueue("recovered")
        val retry = tools.invokeTool(WEB_FETCH_TOOL, buildJsonObject { put("url", failed.field("url")) })
        assertEquals("recovered", retry.results().single().field("content"))
        assertEquals(3, server.requestCount)
    }

    @Test fun refreshCreatesANewVersionAndFailedRefreshDoesNotInvalidateEitherRange() = runBlocking {
        val args = buildJsonObject { put("url", url("/story")); put("max_chars", 2) }
        enqueue("a🦊原文")
        val first = tools.invokeTool(WEB_FETCH_TOOL, args).results().single()
        assertEquals("a🦊", first.field("content"))
        assertEquals(JsonPrimitive(2), first["nextOffset"])
        assertEquals(JsonPrimitive(4), first["totalChars"])
        enqueue("新版原文")
        val updated = tools.invokeTool(WEB_FETCH_TOOL, one("/story", refresh = true)).results().single()
        assertNotEquals(first["reference"], updated["reference"])
        enqueue("invalid", code = 503)
        tools.invokeTool(WEB_FETCH_TOOL, one("/story", refresh = true), ok = false)
        val oldRange = tools.invokeTool(WEB_READ_MORE_TOOL, next(first)).results().single()
        assertEquals("原文", oldRange.field("content"))
        assertEquals(JsonNull, oldRange["nextOffset"])
        assertEquals(updated, tools.invokeTool(WEB_FETCH_TOOL, one("/story")).results().single())
        val freshRun = newRun()
        freshRun.invokeTool(WEB_READ_MORE_TOOL, next(first), ok = false)
        enqueue("another run")
        assertEquals("another run", freshRun.invokeTool(WEB_FETCH_TOOL, one("/story")).results().single().field("content"))
        assertEquals(4, server.requestCount)
    }

    @Test fun noNetworkForInvalidRangesAndNoCachedErrors() = runBlocking {
        tools.invokeTool(WEB_FETCH_TOOL, buildJsonObject { put("url", url("/bad")); put("max_chars", -1) }, ok = false)
        tools.invokeTool(WEB_FETCH_TOOL, buildJsonObject { put("url", url("/bad")); put("refresh", "true") }, ok = false)
        tools.invokeTool(WEB_FETCH_TOOL, buildJsonObject { put("url", url("/bad")); put("urls", JsonArray(emptyList())) }, ok = false)
        tools.invokeTool(WEB_FETCH_TOOL, buildJsonObject {
            put("urls", JsonArray(List(WEB_BATCH_SIZE + 1) { JsonPrimitive(url("/page$it")) }))
        }, ok = false)
        assertEquals(0, server.requestCount)
        enqueue("no", code = 404)
        tools.invokeTool(WEB_FETCH_TOOL, one("/story"), ok = false)
        enqueue("text")
        val page = tools.invokeTool(WEB_FETCH_TOOL, one("/story")).results().single()
        for (offset in listOf(-1, 5)) {
            tools.invokeTool(WEB_READ_MORE_TOOL, buildJsonObject {
                put("reference", page.getValue("reference")); put("offset", offset)
            }, ok = false)
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun queryStringsIdentifyDifferentPagesAndEvictedReferencesNeverDownload() = runBlocking {
        enqueue("page-0")
        val first = tools.invokeTool(WEB_FETCH_TOOL, buildJsonObject { put("url", url("/?id=0")); put("max_chars", 2) })
            .results().single()
        for (n in 1..WEB_SNAPSHOT_COUNT) {
            enqueue("page-$n")
            val page = tools.invokeTool(WEB_FETCH_TOOL, one("/?id=$n")).results().single()
            assertEquals("page-$n", page.field("content"))
        }
        tools.invokeTool(WEB_READ_MORE_TOOL, next(first), ok = false)
        assertEquals(WEB_SNAPSHOT_COUNT + 1, server.requestCount)
    }

    @Test fun continuationAndRefreshAppendReceiptsWithoutChangingAnyEarlierModelPrefix() = runBlocking {
        enqueue("abcdef")
        enqueue("012345")
        val registry = tools.definitions()
        val finished = mutableListOf<AgentMessage>()
        val seen = mutableListOf<List<AgentMessage>>()
        val adapter = object : LlmAdapter {
            override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                val projected = HistoryProjector.projectForModel(request.messages, request.preset)
                assertEquals(registry, request.tools)
                seen.lastOrNull()?.let { assertEquals(it, projected.take(it.size)) }
                assertEquals(finished, projected.filter { it.role == MessageRole.TOOL })
                seen += projected
                val call = when (seen.size) {
                    1 -> ToolCall("fetch", WEB_FETCH_TOOL, buildJsonObject {
                        put("url", url("/evidence")); put("max_chars", 3)
                    }.toString())
                    2 -> {
                        val page = AgentJson.parseToJsonElement(projected.last().content).jsonObject.results().single()
                        ToolCall("more", WEB_READ_MORE_TOOL, next(page).toString())
                    }
                    3 -> ToolCall("refresh", WEB_FETCH_TOOL, one("/evidence", refresh = true).toString())
                    else -> null
                }
                return LlmChatResult(if (call == null) "done" else "", toolCalls = listOfNotNull(call),
                    requestLog = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock"))
            }
        }
        val initial = listOf(AgentMessage(role = MessageRole.USER, content = "read"))
        val produced = AgentRunner(adapter).run(ModelPreset(name = "Test", model = "mock"), "", initial, tools,
            ApprovalMode.ASK, object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = error("Read-only operation")
            }, onEvent = { event -> if (event is AgentRunEvent.ToolFinished) finished += event.message })
        val replay = HistoryProjector.projectForModel(initial + produced).filter { it.role == MessageRole.TOOL }
        assertEquals(newRun().definitions(), registry)
        assertEquals(finished, replay)
        assertEquals(listOf("fetch", "more", "refresh"), replay.map { it.toolCallId })
        assertEquals(listOf("abc", "def", "012345"), replay.map {
            AgentJson.parseToJsonElement(it.content).jsonObject.results().single().field("content")
        })
        assertEquals(2, server.requestCount)
    }

    @Test fun downloadLimitAndContinuationLimitAreSeparate() = runBlocking {
        enqueue("x".repeat(WEB_SOURCE_BYTES + 100))
        val page = tools.invokeTool(WEB_FETCH_TOOL, one("/large")).results().single()
        assertEquals(JsonPrimitive(true), page["sourceTruncated"])
        val length = page.getValue("totalChars").jsonPrimitive.int
        assertEquals(WEB_SOURCE_BYTES, length)
        assertTrue(page.getValue("nextOffset").jsonPrimitive.int < length)
        val end = tools.invokeTool(WEB_READ_MORE_TOOL, buildJsonObject {
            put("reference", page.getValue("reference")); put("offset", length - 1)
        }).results().single()
        assertEquals("x", end.field("content"))
        assertEquals(JsonPrimitive(true), end["sourceTruncated"])
        assertEquals(JsonNull, end["nextOffset"])
        assertEquals(1, server.requestCount)
    }
}
