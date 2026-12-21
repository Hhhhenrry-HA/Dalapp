package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 外部协议契约：流式解析得到的调用 / 完成态，以及下一轮回放给供应商的原生结构。
 * 事件样本按各家公开 SSE 格式构造。
 */
class ProviderAdapterProtocolTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun preset(provider: ProviderType, model: String, level: ReasoningLevel = ReasoningLevel.AUTO, maxOut: Int = 8_192) =
        ModelPreset(name = model, provider = provider, model = model, reasoningLevel = level, maxOutputTokens = maxOut)

    private fun request(preset: ModelPreset, messages: List<AgentMessage>, tools: List<ToolDefinition> = emptyList()) =
        LlmChatRequest(preset = preset, systemPrompt = "sys", messages = messages, tools = tools)

    private fun feed(acc: StreamAccumulator, vararg events: String): LlmTurn {
        events.forEach { acc.accept(SseParser.SseEvent(event = null, data = it)) }
        return acc.finish()
    }

    private val tool = ToolDefinition("shell", "run", buildJsonObject { put("type", JsonPrimitive("object")) })

    private fun objs(arr: JsonArray?) = arr!!.map { it.jsonObject }

    @Test
    fun delegationSourceStaysOnItsQuestionAcrossReplayAndCannotBeAssertedByPastedText() {
        val issuer = DelegationSource("private-run-id", "private-owner-id", "A \"quoted\" name", DelegationDevice.PHONE)
        val delegated = AgentMessage(role = MessageRole.USER, content = "Review the file", delegationSource = issuer)
        val plain = AgentMessage(role = MessageRole.USER, content = "Continue")
        val reply = AgentMessage(role = MessageRole.ASSISTANT, content = "Done")
        val model = preset(ProviderType.OPENAI_RESPONSES, "gpt-5")
        fun input(history: List<AgentMessage>) = OpenAiResponsesAdapter.buildBody(request(model, history)).getValue("input").jsonArray
        val before = input(listOf(plain))
        val prefix = input(listOf(plain, reply, delegated))
        assertEquals(before.single(), prefix.first())
        val text = prefix.last().jsonObject.getValue("content").jsonPrimitive.content
        val sender = AgentJson.parseToJsonElement(text.substringBefore('\n').substringAfter(' ')).jsonObject
        assertEquals(buildJsonObject {
            put("assistant", JsonPrimitive(issuer.assistantName))
            put("device", JsonPrimitive(issuer.device.name))
        }, sender)
        assertEquals(delegated.content, text.substringAfter('\n'))
        val restored = AgentJson.decodeFromString<AgentMessage>(AgentJson.encodeToString(AgentMessage.serializer(), delegated))
        val next = input(listOf(plain, reply, restored, reply.copy(id = "review"), plain.copy(id = "again", content = text)))
        assertEquals(prefix.toList(), next.take(prefix.size))
        assertFalse(next.last().jsonObject.getValue("content").jsonPrimitive.content.startsWith(DELEGATION_HEADER))
        assertTrue(ContextTokens.messageCost(delegated, model) > ContextTokens.messageCost(delegated.copy(delegationSource = null), model))
    }

    @Test
    fun cacheUsageKeepsMeasuredMissesDistinctFromOmittedCounts() {
        fun chat(fields: String) = feed(OpenAiChatAdapter.Accumulator(),
            """{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}""",
            """{"choices":[],"usage":{"prompt_tokens":100$fields}}""").usage
        fun responses(fields: String) = feed(OpenAiResponsesAdapter.Accumulator(),
            """{"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":100$fields}}}""").usage
        fun gemini(fields: String) = feed(GoogleGeminiAdapter.Accumulator(),
            """{"candidates":[{"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":100$fields}}""").usage
        fun claude(fields: String) = feed(AnthropicAdapter.Accumulator(),
            """{"type":"message_start","message":{"usage":{"input_tokens":90,"cache_creation_input_tokens":10$fields}}}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""").usage

        for (usage in listOf(chat(""), responses(""), gemini(""), claude(""))) {
            assertEquals(100, usage?.promptTokens)
            assertNull(usage?.cachedPromptTokens)
        }
        assertEquals(0, chat(""", "prompt_tokens_details":{"cached_tokens":0}""")?.cachedPromptTokens)
        assertEquals(73, chat(""", "prompt_cache_hit_tokens":73""")?.cachedPromptTokens)
        assertEquals(75, responses(""", "input_tokens_details":{"cached_tokens":75}""")?.cachedPromptTokens)
        assertEquals(64, gemini(""", "cachedContentTokenCount":64""")?.cachedPromptTokens)
        assertEquals(0, claude(""", "cache_read_input_tokens":0""")?.cachedPromptTokens)
        assertEquals(TokenUsage(promptTokens = 100), claude(""", "cache_read_input_tokens":null"""))
    }

    @Test
    fun mixedRelayUsageReadsOnlyTheRequestedProtocolAndPreservesZero() {
        fun receipt(chatCached: Int, responsesCached: Int, deepSeekCached: Int) = """{
            "prompt_tokens":500,"completion_tokens":10,"prompt_cache_hit_tokens":$deepSeekCached,
            "prompt_tokens_details":{"cached_tokens":$chatCached},
            "input_tokens":1000,"output_tokens":50,"input_tokens_details":{"cached_tokens":$responsesCached}
        }"""
        fun responses(report: String) = feed(OpenAiResponsesAdapter.Accumulator(),
            """{"type":"response.completed","response":{"status":"completed","usage":$report}}""").usage
        fun chat(modelId: String, report: String) = feed(
            OpenAiChatAdapter.newAccumulator(request(preset(ProviderType.OPENAI_COMPATIBLE, modelId), emptyList())),
            """{"choices":[],"usage":$report}""").usage

        val mixed = receipt(0, 800, 450)
        assertEquals(TokenUsage(1000, 50, 800), responses(mixed))
        assertEquals(TokenUsage(500, 10, 0), chat("relay/gpt-5", mixed))
        assertEquals(TokenUsage(500, 10, 450), chat("openai/DeepSeek-v4-flash", mixed))
        val explicitZero = receipt(480, 0, 0)
        assertEquals(TokenUsage(1000, 50, 0), responses(explicitZero))
        assertEquals(TokenUsage(500, 10, 0), chat("openai/DeepSeek-v4-flash", explicitZero))
        assertEquals(TokenUsage(500, 10, 480), chat("relay/gpt-5", explicitZero))
        assertEquals(TokenUsage(500, 10, 73), chat("openai/DeepSeek-v4-flash", receipt(73, 800, 501)))
        assertEquals(TokenUsage(500, 10, 73), chat("relay/gpt-6-astra", receipt(501, 800, 73)))
        assertEquals(TokenUsage(500, 10, 480), chat("deepseek/relay/gpt-6-astra", explicitZero))
        assertEquals(TokenUsage(500, 10, 0), chat("openai/DeepSeek-v4-flash", receipt(0, 800, 501)))
        assertEquals(TokenUsage(500, 10), chat("relay/DeepSeek-v4-flash", receipt(501, 800, 501)))
        assertEquals(TokenUsage(1000, 50), responses(receipt(73, 1001, 73)))
        assertNull(responses("""{"prompt_tokens":100,"prompt_tokens_details":{"cached_tokens":80}}"""))
        assertEquals(TokenUsage(100, 5), responses("""{"input_tokens":100,"output_tokens":5,"prompt_cache_hit_tokens":80}"""))
        assertEquals(TokenUsage(100, 5, 70), chat("relay/deepseek-v4",
            """{"prompt_tokens":100,"completion_tokens":5,"prompt_tokens_details":{"cached_tokens":70}}"""))
    }

    @Test
    fun invalidCacheAndInputCountsCannotBecomeMeasuredUsage() {
        for (invalid in listOf("-1", "101", "1.5", "2147483648", "\"73\"")) {
            val result = feed(OpenAiResponsesAdapter.Accumulator(),
                """{"type":"response.completed","response":{"status":"completed","usage":{
                    "input_tokens":100,"output_tokens":5,"input_tokens_details":{"cached_tokens":$invalid}
                }}}""").usage
            assertEquals(TokenUsage(100, 5), result)
        }
        val invalidInput = feed(OpenAiChatAdapter.Accumulator(),
            """{"choices":[],"usage":{"prompt_tokens":-1,"completion_tokens":3,"prompt_cache_hit_tokens":0}}""").usage
        assertEquals(TokenUsage(completionTokens = 3), invalidInput)
        val overflow = feed(AnthropicAdapter.Accumulator(),
            """{"type":"message_start","message":{"usage":{"input_tokens":2147483647,"cache_read_input_tokens":1}}}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":9}}""").usage
        assertEquals(TokenUsage(completionTokens = 9), overflow)
    }

    @Test
    fun geminiCacheIsAlreadyInInputAndThinkingCountsTowardOutput() {
        val usage = feed(GoogleGeminiAdapter.Accumulator(),
            """{"candidates":[{"finishReason":"STOP"}],"usageMetadata":{
                "promptTokenCount":100,"cachedContentTokenCount":80,"candidatesTokenCount":7,"thoughtsTokenCount":5
            }}""").usage
        assertEquals(TokenUsage(100, 12, 80, 5), usage)
    }

    // ---- OpenAI Chat Completions ----

    @Test
    fun openAiChat_distinctIdsOnReusedIndexBecomeSeparateCallsAndArgumentsConcatenate() {
        val turn = feed(
            OpenAiChatAdapter.Accumulator(),
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","type":"function","function":{"name":"shell","arguments":"{\"cmd\":"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"","function":{"arguments":"\"ls\"}"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"b","type":"function","function":{"name":"shell","arguments":"{}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
        )
        assertEquals(listOf("a", "b"), turn.toolCalls.map { it.id })
        assertEquals("""{"cmd":"ls"}""", turn.toolCalls[0].argumentsJson)
        assertEquals(CompletionState.COMPLETE, turn.completionState)
    }

    @Test
    fun openAiChat_unattributableFragmentStopsTheTurn() {
        val acc = OpenAiChatAdapter.Accumulator()
        acc.accept(SseParser.SseEvent(null, """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"x","arguments":"{}"}},{"index":1,"id":"b","function":{"name":"y","arguments":"{}"}}]}}]}"""))
        assertThrows(ProviderProtocolException::class.java) {
            acc.accept(SseParser.SseEvent(null, """{"choices":[{"delta":{"tool_calls":[{"function":{"arguments":"x"}},{"function":{"arguments":"y"}}]}}]}"""))
        }
    }

    @Test
    fun openAiChat_finishReasonsMapToCompletionStates() {
        fun finish(reason: String) = feed(OpenAiChatAdapter.Accumulator(), """{"choices":[{"delta":{"content":"x"},"finish_reason":"$reason"}]}""")
        assertEquals(CompletionState.COMPLETE, finish("function_call").completionState)
        assertEquals(CompletionState.TRUNCATED, finish("length").completionState)
        assertThrows(ProviderProtocolException::class.java) { finish("content_filter") }
        assertThrows(ProviderProtocolException::class.java) { finish("Proxy error (HTTP 502)") }
        assertThrows(ProviderProtocolException::class.java) {
            feed(OpenAiChatAdapter.Accumulator(), """{"error":{"message":"overloaded"}}""")
        }
    }

    @Test
    fun openAiChat_signedCallsReplayByteForByteAndCorruptSignedBatchIsRejected() {
        val turn = feed(
            OpenAiChatAdapter.Accumulator(),
            """{"choices":[{"delta":{"reasoning_content":"plan","tool_calls":[{"index":0,"id":"c1","function":{"name":"shell","arguments":"{\"a\":1}"},"extra_content":{"google":{"thought_signature":"SIG"}}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
        )
        val assistant = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = turn.toolCalls, providerPayloadJson = turn.providerPayloadJson)
        val messages = listOf(
            AgentMessage(role = MessageRole.USER, content = "go"),
            assistant,
            AgentMessage(role = MessageRole.TOOL, toolCallId = "c1", toolName = "shell", content = "ok", toolStatus = ToolOutcomeStatus.SUCCEEDED),
        )
        val body = OpenAiChatAdapter.buildBody(request(preset(ProviderType.OPENAI_COMPATIBLE, "gemini-3-pro"), messages, listOf(tool)))
        val replayed = objs(body["messages"]!!.jsonArray).single { it["role"]!!.jsonPrimitive.content == "assistant" }
        val call = replayed["tool_calls"]!!.jsonArray.single().jsonObject
        assertEquals("SIG", call["extra_content"]!!.jsonObject["google"]!!.jsonObject["thought_signature"]!!.jsonPrimitive.content)
        assertEquals("plan", replayed["reasoning_content"]!!.jsonPrimitive.content)

        assertThrows(ProviderProtocolException::class.java) {
            feed(
                OpenAiChatAdapter.Accumulator(),
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"shell","arguments":"{broken"},"extra_content":{"google":{"thought_signature":"SIG"}}}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            )
        }
    }

    @Test
    fun openAiChat_reasoningControlsFollowModelFamily() {
        fun body(model: String, level: ReasoningLevel) =
            OpenAiChatAdapter.buildBody(request(preset(ProviderType.OPENAI_COMPATIBLE, model, level).copy(temperature = 0.7), listOf(AgentMessage(role = MessageRole.USER, content = "hi"))))

        val gpt = body("gpt-5.1", ReasoningLevel.HIGH)
        assertEquals("high", gpt["reasoning_effort"]!!.jsonPrimitive.content)
        assertTrue(gpt.containsKey("max_completion_tokens"))
        assertFalse(gpt.containsKey("max_tokens"))
        assertFalse(gpt.containsKey("temperature"))

        val deepseekOff = body("deepseek-v4", ReasoningLevel.OFF)
        assertEquals("disabled", deepseekOff["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(0.7, deepseekOff["temperature"]!!.jsonPrimitive.content.toDouble(), 0.0)

        assertEquals("off", body("kimi-k2", ReasoningLevel.OFF)["reasoning_effort"]!!.jsonPrimitive.content)
        assertFalse(body("qwen3", ReasoningLevel.AUTO).containsKey("reasoning_effort"))
    }

    // ---- OpenAI Responses ----

    @Test
    fun responses_nativeOutputIsReplayedAndStreamFailuresAreErrors() {
        val output = """[{"type":"reasoning","id":"rs_1","encrypted_content":"ENC","summary":[]},{"type":"function_call","id":"fc_1","call_id":"call_1","name":"shell","arguments":"{}","status":"completed"}]"""
        val turn = feed(
            OpenAiResponsesAdapter.Accumulator(),
            """{"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","call_id":"call_1","name":"shell","arguments":""}}""",
            """{"type":"response.function_call_arguments.delta","output_index":1,"delta":"{"}""",
            """{"type":"response.function_call_arguments.done","output_index":1,"arguments":"{}"}""",
            """{"type":"response.completed","response":{"status":"completed","output":$output}}""",
        )
        assertEquals("{}", turn.toolCalls.single().argumentsJson)
        assertEquals(CompletionState.COMPLETE, turn.completionState)

        val body = OpenAiResponsesAdapter.buildBody(
            request(
                preset(ProviderType.OPENAI_RESPONSES, "gpt-5.1", ReasoningLevel.HIGH),
                listOf(
                    AgentMessage(role = MessageRole.USER, content = "go"),
                    AgentMessage(role = MessageRole.ASSISTANT, toolCalls = turn.toolCalls, providerPayloadJson = turn.providerPayloadJson),
                    AgentMessage(role = MessageRole.TOOL, toolCallId = "call_1", toolName = "shell", content = "ok"),
                ),
                listOf(tool),
            ),
        )
        val input = objs(body["input"]!!.jsonArray)
        assertEquals("ENC", input.single { it["type"]?.jsonPrimitive?.content == "reasoning" }["encrypted_content"]!!.jsonPrimitive.content)
        assertEquals("reasoning.encrypted_content", body["include"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("false", body["tools"]!!.jsonArray.single().jsonObject["strict"]!!.jsonPrimitive.content)

        val truncated = feed(
            OpenAiResponsesAdapter.Accumulator(),
            """{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[]}}""",
        )
        assertEquals(CompletionState.TRUNCATED, truncated.completionState)
        assertThrows(ProviderProtocolException::class.java) {
            feed(OpenAiResponsesAdapter.Accumulator(), """{"type":"response.failed","response":{"status":"failed","error":{"message":"boom"}}}""")
        }
        assertThrows(ProviderProtocolException::class.java) {
            feed(
                OpenAiResponsesAdapter.Accumulator(),
                """{"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"refusal","refusal":"no"}]}]}}""",
            )
        }
    }

    // ---- Anthropic ----

    @Test
    fun anthropic_thinkingModeAndBudgetFollowModelGeneration() {
        fun body(model: String, level: ReasoningLevel, maxOut: Int = 8_192) =
            AnthropicAdapter.buildBody(request(preset(ProviderType.ANTHROPIC, model, level, maxOut), listOf(AgentMessage(role = MessageRole.USER, content = "hi"))))

        val manual = body("claude-sonnet-4-5", ReasoningLevel.XHIGH, maxOut = 4_096)
        val budget = manual["thinking"]!!.jsonObject["budget_tokens"]!!.jsonPrimitive.content.toInt()
        assertTrue(budget >= 1_024 && budget < manual["max_tokens"]!!.jsonPrimitive.content.toInt())

        val adaptive = body("claude-opus-4-7", ReasoningLevel.HIGH)
        assertEquals("adaptive", adaptive["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("high", adaptive["output_config"]!!.jsonObject["effort"]!!.jsonPrimitive.content)

        assertEquals("disabled", body("claude-opus-4-7", ReasoningLevel.OFF)["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertNull(body("claude-opus-4-7", ReasoningLevel.AUTO)["thinking"])
    }

    @Test
    fun anthropic_redactedThinkingIsPreservedAndReplayedWithStaticCacheBreakpoints() {
        val turn = feed(
            AnthropicAdapter.Accumulator(),
            """{"type":"message_start","message":{"usage":{"input_tokens":10,"cache_read_input_tokens":90,"cache_creation_input_tokens":5}}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"hmm"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"S1"}}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"redacted_thinking","data":"OPAQUE"}}""",
            """{"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"tu_1","name":"shell","input":{}}}""",
            """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"a\":1}"}}""",
            """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":7}}""",
        )
        assertEquals(CompletionState.COMPLETE, turn.completionState)
        assertEquals(105, turn.usage!!.promptTokens)
        assertEquals(90, turn.usage!!.cachedPromptTokens)

        val messages = listOf(
            AgentMessage(role = MessageRole.USER, content = "go"),
            AgentMessage(role = MessageRole.ASSISTANT, toolCalls = turn.toolCalls, providerPayloadJson = turn.providerPayloadJson),
            AgentMessage(role = MessageRole.TOOL, toolCallId = "tu_1", toolName = "shell", content = "ok"),
        )
        val body = AnthropicAdapter.buildBody(request(preset(ProviderType.ANTHROPIC, "claude-sonnet-4-5", ReasoningLevel.HIGH), messages, listOf(tool)))
        val replayed = objs(objs(body["messages"]!!.jsonArray)[1]["content"]!!.jsonArray)
        assertEquals(listOf("thinking", "redacted_thinking", "tool_use"), replayed.map { it["type"]!!.jsonPrimitive.content })
        assertEquals("S1", replayed[0]["signature"]!!.jsonPrimitive.content)
        assertEquals("OPAQUE", replayed[1]["data"]!!.jsonPrimitive.content)

        // 断点：工具末项、系统提示、上一次请求的末尾（"go"）、本次请求的末尾（tool_result），共 4 个，等于 API 上限。
        val msgs = objs(body["messages"]!!.jsonArray)
        fun marked(blocks: List<JsonObject>) = blocks.filter { "cache_control" in it }.map { it["type"]!!.jsonPrimitive.content }
        assertEquals(listOf("text"), marked(objs(body["system"]!!.jsonArray)))
        assertTrue("cache_control" in objs(body["tools"]!!.jsonArray).last())
        assertEquals(listOf("text"), marked(objs(msgs[0]["content"]!!.jsonArray)))
        assertEquals(emptyList<String>(), marked(replayed))
        assertEquals(listOf("tool_result"), marked(objs(msgs[2]["content"]!!.jsonArray)))
    }

    @Test
    fun anthropic_firstRequestUsesOnlyTheTrailingCacheBreakpoint() {
        val body = AnthropicAdapter.buildBody(
            request(preset(ProviderType.ANTHROPIC, "claude-sonnet-4-5"), listOf(AgentMessage(role = MessageRole.USER, content = "hi")), listOf(tool)),
        )
        val blocks = objs(objs(body["messages"]!!.jsonArray).single()["content"]!!.jsonArray)
        assertEquals(1, blocks.count { "cache_control" in it })
    }

    @Test
    fun modelList_followsAnthropicPagesUntilHasMoreIsFalse() {
        val seen = ArrayList<okhttp3.HttpUrl>()
        val pages = ArrayDeque(
            listOf(
                """{"data":[{"id":"claude-b"},{"id":"claude-a"}],"has_more":true,"last_id":"claude-a"}""",
                // 部分网关不回 last_id，只能取本页最后一个 id 作为游标。
                """{"data":[{"id":"claude-c"}],"has_more":true,"last_id":null}""",
                """{"data":[{"id":"claude-d"}],"has_more":false,"last_id":"claude-d"}""",
            ),
        )
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            seen += chain.request().url
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(pages.removeFirst().toResponseBody()).build()
        }.build()
        val models = kotlinx.coroutines.runBlocking {
            DirectLlmClient(http).fetchModels(ModelPreset(name = "p", provider = ProviderType.ANTHROPIC, apiKey = "k"))
        }
        assertEquals(listOf("claude-a", "claude-b", "claude-c", "claude-d"), models)
        assertEquals(listOf(null, "claude-a", "claude-c"), seen.map { it.queryParameter("after_id") })
        assertTrue(seen.all { it.queryParameter("limit") == "1000" })
    }

    @Test
    fun anthropic_invalidToolJsonAndStreamErrorsStopTheTurn() {
        assertThrows(ProviderProtocolException::class.java) {
            feed(
                AnthropicAdapter.Accumulator(),
                """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_1","name":"shell","input":{}}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"a\":"}}""",
                """{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""",
            )
        }
        assertThrows(ProviderProtocolException::class.java) {
            feed(AnthropicAdapter.Accumulator(), """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""")
        }
        assertThrows(ProviderProtocolException::class.java) {
            feed(AnthropicAdapter.Accumulator(), """{"type":"message_delta","delta":{"stop_reason":"refusal"}}""")
        }
        val stopSeq = feed(AnthropicAdapter.Accumulator(), """{"type":"message_delta","delta":{"stop_reason":"stop_sequence"}}""")
        assertEquals(CompletionState.COMPLETE, stopSeq.completionState)
    }

    // ---- 模型列表鉴权：中转默认 Bearer，原生仅在显式选择时使用 ----

    private fun captureModelListRequest(preset: ModelPreset): okhttp3.Request {
        var captured: okhttp3.Request? = null
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            captured = chain.request()
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"data":[{"id":"m1"}]}""".toResponseBody()).build()
        }.build()
        kotlinx.coroutines.runBlocking { DirectLlmClient(http).fetchModels(preset) }
        return captured!!
    }

    @Test
    fun modelList_relaysUseBearerByDefaultAndNativeOnlyWhenChosen() {
        for (provider in ProviderType.entries) {
            val req = captureModelListRequest(ModelPreset(name = "p", provider = provider, baseUrl = "https://relay.example", apiKey = "k"))
            assertEquals("$provider", "Bearer k", req.header("Authorization"))
            assertNull(req.header("x-api-key"))
            assertNull(req.header("x-goog-api-key"))
            assertEquals(if (provider == ProviderType.ANTHROPIC) "https://relay.example/v1/models?limit=1000" else "https://relay.example/v1/models", req.url.toString())
        }
        val claude = captureModelListRequest(ModelPreset(name = "p", provider = ProviderType.ANTHROPIC, apiKey = "k", modelListAuth = ModelListAuth.NATIVE))
        assertEquals("k", claude.header("x-api-key"))
        assertNull(claude.header("Authorization"))
        val google = captureModelListRequest(ModelPreset(name = "p", provider = ProviderType.GOOGLE, apiKey = "k", modelListAuth = ModelListAuth.NATIVE))
        assertEquals("k", google.header("x-goog-api-key"))
        assertTrue(google.url.encodedPath.endsWith("/v1beta/models"))
    }

    @Test
    fun anthropic_temperatureOmittedWhereClaudeRejectsIt() {
        fun sendsTemperature(model: String) = AnthropicAdapter.buildBody(
            request(preset(ProviderType.ANTHROPIC, model).copy(temperature = 0.7), listOf(AgentMessage(role = MessageRole.USER, content = "hi"))),
        ).containsKey("temperature")
        assertTrue(sendsTemperature("claude-sonnet-4-5"))
        assertTrue(sendsTemperature("claude-3-5-sonnet-20241022"))
        assertFalse(sendsTemperature("claude-opus-4-7"))
        assertFalse(sendsTemperature("claude-latest-relay-alias"))
    }

    @Test
    fun claudeModelNames_relayAliasFormsResolveToTheSameModel() {
        val opus55 = ClaudeModel("opus", 5 to 5)
        for (name in listOf("claude-opus-5-5", "L/claude-opus-5-5", "claude-opus-5.5", "anthropic/claude-opus-5.5", "Claude Opus 5.5", "claude-opus-5-5-20261201", "claude-opus-5-5[1m]")) {
            assertEquals(name, opus55, ClaudeModel.parse(name))
        }
        assertEquals(ClaudeModel("sonnet", 4 to 5), ClaudeModel.parse("anthropic.claude-sonnet-4-5-20250929-v1:0"))
        assertEquals(ClaudeModel("opus", 4 to 0), ClaudeModel.parse("claude-opus-4-20250514"))
        assertEquals(ClaudeModel("sonnet", 3 to 5), ClaudeModel.parse("claude-3-5-sonnet-latest"))
        assertEquals(ClaudeModel("opus", 3 to 0), ClaudeModel.parse("claude-3-opus-20240229"))
        assertEquals(ClaudeModel("mythos", null), ClaudeModel.parse("claude-mythos-preview"))
        assertNull(ClaudeModel.parse("gpt-5.1"))
    }

    @Test
    fun anthropic_thinkingOffAndEffortFollowEachModel() {
        fun body(model: String, level: ReasoningLevel) =
            AnthropicAdapter.buildBody(request(preset(ProviderType.ANTHROPIC, model, level), listOf(AgentMessage(role = MessageRole.USER, content = "hi"))))
        fun thinkingType(model: String, level: ReasoningLevel) = body(model, level)["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content
        fun effort(model: String) = body(model, ReasoningLevel.XHIGH)["output_config"]!!.jsonObject["effort"]!!.jsonPrimitive.content

        assertEquals("disabled", thinkingType("L/claude-sonnet-4.5", ReasoningLevel.OFF))
        assertEquals("disabled", thinkingType("claude-opus-5", ReasoningLevel.OFF))
        assertEquals("between_tools", thinkingType("L/claude-sonnet-5.5", ReasoningLevel.OFF))
        for (model in listOf("claude-opus-5.5", "L/claude-opus-5-5", "claude-fable-5-2", "claude-mythos-preview")) {
            assertThrows(model, IllegalStateException::class.java) { body(model, ReasoningLevel.OFF) }
        }

        assertEquals("enabled", thinkingType("L/claude-opus-4.5", ReasoningLevel.HIGH))
        assertEquals("adaptive", thinkingType("claude-sonnet-4.6", ReasoningLevel.HIGH))
        assertEquals("adaptive", thinkingType("deepseek/relay/ Claude_Opus_4.6  ", ReasoningLevel.HIGH))
        assertEquals("max", effort("claude-opus-4-6"))
        assertEquals("xhigh", effort("claude-opus-4.7"))
        assertEquals("xhigh", effort("L/claude-opus-5-5"))
    }

    // ---- 跨协议：工具返回的图片 ----

    @Test
    fun toolResultImagesAreSentToVisionModelsInEveryProtocol() {
        val png = tmp.newFile("shot.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val image = MessageAttachment(name = "shot.png", mimeType = "image/png", localPath = png.absolutePath, kind = AttachmentKind.IMAGE)
        val call = ToolCall(id = "c1", name = "screenshot", argumentsJson = "{}", providerId = "c1")
        val messages = listOf(
            AgentMessage(role = MessageRole.USER, content = "look"),
            AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call)),
            AgentMessage(role = MessageRole.TOOL, toolCallId = "c1", toolName = "screenshot", content = "{}", attachments = listOf(image)),
        )
        for (provider in listOf(ProviderType.OPENAI_COMPATIBLE, ProviderType.OPENAI_RESPONSES, ProviderType.ANTHROPIC, ProviderType.GOOGLE)) {
            val body: JsonObject = DirectLlmClient.adapterFor(provider).buildBody(request(preset(provider, "m"), messages))
            assertTrue("$provider 应发送工具图片", body.toString().contains("AQID"))
        }
    }
}
