package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleProtocolAndCapabilitiesTest {

    @Test
    fun sanitizeReplayParts_preservesSignatureAndGuaranteesInitializedDataField() {
        val rawParts = listOf(
            buildJsonObject {
                put("thought", JsonPrimitive(true))
                put("text", JsonPrimitive("先检查"))
            },
            buildJsonObject {
                put("thought", JsonPrimitive(true))
                put("text", JsonPrimitive("运行环境"))
            },
            // 空流终结符（无签名）
            buildJsonObject { put("text", JsonPrimitive("")) },
            // 裸空壳（无 data oneof 字段，复现 HTTP 400 根因之一）
            buildJsonObject { put("thought", JsonPrimitive(true)) },
            // 孤立签名（无 data oneof 字段，复现 HTTP 400 根因之二）
            buildJsonObject { put("thoughtSignature", JsonPrimitive("sig_real_xyz")) },
            buildJsonObject {
                put(
                    "functionCall",
                    buildJsonObject {
                        put("id", JsonPrimitive("call_native_1"))
                        put("name", JsonPrimitive("shell"))
                        put("args", buildJsonObject { put("command", JsonPrimitive("uname -a")) })
                    },
                )
            },
        )

        val cleaned = GoogleGeminiProtocol.sanitizeReplayParts(rawParts)
        assertEquals(2, cleaned.size)
        for (elem in cleaned) {
            assertTrue(
                "回放给 Gemini 的每个 part 都必须初始化 data oneof 字段: $elem",
                GoogleGeminiProtocol.hasInitializedDataField(elem.jsonObject),
            )
        }
        // 连续 thought 已合并，且 thoughtSignature 被保留而未被丢弃
        val first = cleaned[0].jsonObject
        assertEquals("先检查运行环境", first["text"]?.jsonPrimitive?.contentOrNull)
        assertEquals("sig_real_xyz", first["thoughtSignature"]?.jsonPrimitive?.contentOrNull)
        // functionCall 完整保留
        assertEquals("shell", cleaned[1].jsonObject["functionCall"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun buildGoogleBody_sanitizesLegacyBrokenPayloadAlignsIdsAndEscapesRef() {
        val client = DirectLlmClient()
        val preset = ModelPreset(
            name = "Gemini",
            provider = ProviderType.GOOGLE,
            model = "gemini-4-hydrogen",
            supportsVision = true,
            supportsReasoning = true,
            supportsTools = true,
        )
        // 模拟旧版落库的脏 providerPayloadJson（parts[1] 是无 data 字段的空壳）
        val dirtyPayload = buildJsonObject {
            put(
                "googleContent",
                buildJsonObject {
                    put("role", JsonPrimitive("model"))
                    put(
                        "parts",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put(
                                        "functionCall",
                                        buildJsonObject {
                                            put("id", JsonPrimitive("goog_id_9"))
                                            put("name", JsonPrimitive("shell"))
                                            put("args", buildJsonObject { put("command", JsonPrimitive("pwd")) })
                                        },
                                    )
                                    put("thoughtSignature", JsonPrimitive("sig_tool_9"))
                                },
                            )
                            add(buildJsonObject { put("thought", JsonPrimitive(true)) })
                        },
                    )
                },
            )
        }.toString()

        val messages = listOf(
            AgentMessage(role = MessageRole.USER, content = "你是在什么环境"),
            AgentMessage(
                role = MessageRole.ASSISTANT,
                content = "",
                toolCalls = listOf(ToolCall(id = "goog_id_9", name = "shell", argumentsJson = """{"command":"pwd"}""", providerId = "goog_id_9")),
                providerPayloadJson = dirtyPayload,
            ),
            AgentMessage(
                role = MessageRole.TOOL,
                toolCallId = "goog_id_9",
                toolName = "shell",
                // 包含 $ref 键，测试防误判多模态保护
                content = """{"${'$'}ref":"file.txt","stdout":"/workspace"}""",
            ),
        )
        val schemaWithUnsupportedKeys = buildJsonObject {
            put("\$schema", JsonPrimitive("http://json-schema.org/draft-07/schema#"))
            put("type", JsonPrimitive("object"))
            put("additionalProperties", JsonPrimitive(false))
            put("properties", buildJsonObject { put("command", buildJsonObject { put("type", JsonPrimitive("string")) }) })
        }

        val body = GoogleGeminiAdapter.buildBody(
            LlmChatRequest(
                preset = preset,
                systemPrompt = "sys",
                messages = messages,
                tools = listOf(ToolDefinition("shell", "run", schemaWithUnsupportedKeys)),
            ),
        )

        val contents = body["contents"]!!.jsonArray
        val modelParts = contents[1].jsonObject["parts"]!!.jsonArray
        assertEquals(1, modelParts.size)
        assertTrue(GoogleGeminiProtocol.hasInitializedDataField(modelParts[0].jsonObject))
        assertEquals("sig_tool_9", modelParts[0].jsonObject["thoughtSignature"]?.jsonPrimitive?.contentOrNull)

        val fnResp = contents[2].jsonObject["parts"]!!.jsonArray[0].jsonObject["functionResponse"]!!.jsonObject
        assertEquals("goog_id_9", fnResp["id"]?.jsonPrimitive?.contentOrNull)
        assertTrue(fnResp["response"]!!.jsonObject.containsKey("output"))

        // 校验 tool schema 已清理 $schema / additionalProperties
        val params = body["tools"]!!.jsonArray[0].jsonObject["functionDeclarations"]!!
            .jsonArray[0].jsonObject["parameters"]!!.jsonObject
        assertFalse(params.containsKey("\$schema"))
        assertFalse(params.containsKey("additionalProperties"))
        assertEquals(5, body["safetySettings"]!!.jsonArray.size)
    }

    @Test
    fun buildGoogleBody_crossModelHistoryGetsSyntheticSignatureAndOmitsFakeResponseId() {
        val client = DirectLlmClient()
        val preset = ModelPreset(name = "Gemini", provider = ProviderType.GOOGLE, model = "gemini-3-pro")
        val messages = listOf(
            AgentMessage(role = MessageRole.USER, content = "查一下"),
            AgentMessage(
                role = MessageRole.ASSISTANT,
                content = "",
                // 来自其它供应商（providerId 为空，无 googleContent）
                toolCalls = listOf(ToolCall(id = "local_1", name = "shell", argumentsJson = """{"command":"ls"}""", providerId = null)),
                providerPayloadJson = null,
            ),
            AgentMessage(
                role = MessageRole.TOOL,
                toolCallId = "local_1",
                toolName = "shell",
                content = """{"ok":true}""",
            ),
        )
        val body = GoogleGeminiAdapter.buildBody(LlmChatRequest(preset = preset, systemPrompt = "", messages = messages))
        val contents = body["contents"]!!.jsonArray
        val callPart = contents[1].jsonObject["parts"]!!.jsonArray[0].jsonObject
        assertEquals(GoogleGeminiProtocol.SYNTHETIC_HISTORY_SIGNATURE, callPart["thoughtSignature"]?.jsonPrimitive?.contentOrNull)

        val fnResp = contents[2].jsonObject["parts"]!!.jsonArray[0].jsonObject["functionResponse"]!!.jsonObject
        assertNull(fnResp["id"])
    }

    @Test
    fun idlessGeminiReplayKeepsAnInterruptedFirstCallInItsOriginalSlot() {
        val accumulator = GoogleGeminiAdapter.Accumulator()
        accumulator.accept(SseParser.SseEvent(null, """{"candidates":[{"content":{"parts":[
            {"functionCall":{"name":"lookup","args":{"slot":"first"}}},
            {"functionCall":{"name":"lookup","args":{"slot":"second"}}}
        ]},"finishReason":"STOP"}]}"""))
        val turn = accumulator.finish()
        val assistant = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = turn.toolCalls,
            providerPayloadJson = turn.providerPayloadJson)
        val second = AgentMessage(role = MessageRole.TOOL, toolCallId = turn.toolCalls[1].id,
            toolStatus = ToolOutcomeStatus.SUCCEEDED, content = """{"status":"succeeded","value":"second"}""")
        val recorded = listOf(AgentMessage(role = MessageRole.USER, content = "Look up both"), assistant, second)
        val preset = ModelPreset(name = "Gemini", provider = ProviderType.GOOGLE, model = "gemini-3-pro")
        val body = GoogleGeminiAdapter.buildBody(LlmChatRequest(preset, "", recorded))
        val outgoing = AgentJson.parseToJsonElement(body.toString()).jsonObject.getValue("contents").jsonArray
        fun functions(index: Int, key: String) = outgoing[index].jsonObject.getValue("parts").jsonArray
            .map { it.jsonObject.getValue(key).jsonObject }
        val calls = functions(1, "functionCall")
        val responses = functions(2, "functionResponse")
        assertTrue((calls + responses).all { "id" !in it && it["name"] == JsonPrimitive("lookup") })
        assertEquals(listOf("first", "second"), calls.map { it["args"]?.jsonObject?.get("slot")?.jsonPrimitive?.content })
        val values = responses.map { it.getValue("response").jsonObject }
        assertEquals(listOf("unconfirmed", "succeeded"), values.map { it["status"]?.jsonPrimitive?.content })
        assertEquals(JsonPrimitive("second"), values.last()["value"])
    }

    @Test
    fun nonVisionModelRejectsLatestImageAndDegradesHistoricalImageAndSupportsToolsToggle() {
        val client = DirectLlmClient()
        val textOnlyPreset = ModelPreset(
            name = "DeepSeek",
            provider = ProviderType.OPENAI_COMPATIBLE,
            model = "deepseek-chat",
            supportsVision = false,
            supportsTools = false,
        )
        val img = MessageAttachment(name = "shot.png", mimeType = "image/png", localPath = "/nonexistent/shot.png", kind = AttachmentKind.IMAGE)

        // 最新用户消息带图：必须拒绝
        var rejected = false
        try {
            client.assertVisionForRequest(
                LlmChatRequest(
                    preset = textOnlyPreset,
                    systemPrompt = "",
                    messages = listOf(AgentMessage(role = MessageRole.USER, content = "看图", attachments = listOf(img))),
                ),
            )
        } catch (e: IllegalStateException) {
            rejected = true
        }
        assertTrue(rejected)

        // 历史旧图 + 最新纯文本：历史图降级为文本，不读图片字节也不发 tools
        val body = OpenAiChatAdapter.buildBody(
            LlmChatRequest(
                preset = textOnlyPreset,
                systemPrompt = "",
                messages = listOf(
                    AgentMessage(role = MessageRole.USER, content = "旧图", attachments = listOf(img)),
                    AgentMessage(role = MessageRole.ASSISTANT, content = "收到"),
                    AgentMessage(role = MessageRole.USER, content = "继续聊"),
                ),
                tools = listOf(ToolDefinition("shell", "run", JsonObject(emptyMap()))),
            ),
        )
        assertFalse(body.containsKey("tools"))
        val firstUserContent = body["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
        assertTrue(firstUserContent.contains("shot.png"))
    }

    @Test
    fun newModelUses32kOutputUnlessOverridden() {
        val profile = ProviderProfile(name = "Gemini", provider = ProviderType.GOOGLE)
        val model = ModelCapabilitiesInference.inferProviderModel("gemini-4-carbon")
        fun outputLimit(item: ProviderModel) = GoogleGeminiAdapter.buildBody(
            LlmChatRequest(profile.toPreset(item), "", listOf(AgentMessage(role = MessageRole.USER, content = "Hi"))),
        ).getValue("generationConfig").jsonObject.getValue("maxOutputTokens")

        assertEquals(JsonPrimitive(32_000), outputLimit(model))
        assertEquals(JsonPrimitive(16_384), outputLimit(model.copy(maxOutputTokens = 16_384)))
    }

    @Test
    fun modelFamiliesUseTheActualNameAndRespectManuallyConfiguredCapabilities() {
        assertEquals(ModelFamily.DEEPSEEK, ModelFamily.resolve("claude/DeepSeek-v4-flash"))
        assertEquals(ModelFamily.KIMI, ModelFamily.resolve("deepseek/moonshot-v1"))
        assertEquals(ModelFamily.GEMINI, ModelFamily.resolve("deepseek/relay/gemini-4-neon"))
        assertEquals(ModelFamily.CLAUDE, ModelFamily.resolve("deepseek/claude-sonnet-4-6"))
        assertEquals(ModelFamily.OPENAI, ModelFamily.resolve("gemini/GPT 6.3 Astra"))
        assertEquals(ModelFamily.OTHER, ModelFamily.resolve("claude/gemini/deepseek/demo3-model"))
        val inferred = ModelCapabilitiesInference.inferProviderModel("  relay/gpt-6.3-astra  ")
        assertEquals("relay/gpt-6.3-astra", inferred.modelId)
        assertTrue(inferred.supportsVision)
        assertTrue(inferred.supportsReasoning)
        val unknown = ModelCapabilitiesInference.inferProviderModel("relay/demo3-model")
        assertFalse(unknown.supportsVision)
        assertFalse(unknown.supportsReasoning)

        val fixture = inferred.copy(supportsVision = false, supportsReasoning = false, supportsTools = false)
        val preset = ProviderProfile(name = "Relay", provider = ProviderType.OPENAI_COMPATIBLE).toPreset(fixture)
        assertFalse(preset.supportsVision)
        assertFalse(preset.supportsReasoning)
        assertFalse(preset.supportsTools)
    }

    @Test
    fun onlySelectedChatGenerationsReceiveCapabilitySuggestions() {
        for (id in listOf("deepseek/relay/gemini-4-neon", "GPT-6-Astra", "gemini/GPT 6.3 Astra", "deepseek/Claude Opus 5.5",
            "anthropic.claude-sonnet-4-5-20250929-v1:0", "claude-haiku-4.5", "claude-4-6-sonnet", "claude-fable-5",
            "deepseek-flash", "claude/deepseek-ai/DeepSeek-V4.1-Flash-1214")) {
            val model = ModelCapabilitiesInference.inferProviderModel(id)
            assertTrue(id, model.supportsVision && model.supportsTools && model.supportsReasoning)
            assertEquals(ReasoningLevel.AUTO, model.reasoningLevel)
        }
        for (id in listOf("gemini-3-pro", "gemini-40", "gpt-5.5", "gpt-60", "o3", "deepseek-v3", "deepseek-v40",
            "claude-opus-4-20250514", "claude-4.4", "deepseek-v4-flash/unknown-vision-thinking", "relay/kimi")) {
            val model = ModelCapabilitiesInference.inferProviderModel(id)
            assertFalse(id, model.supportsVision || model.supportsReasoning || model.supportsTools)
            assertEquals(ReasoningLevel.OFF, model.reasoningLevel)
        }
    }

    @Test
    fun modelCapabilitiesInferenceDefaultsTo256KAndDistinguishesVision() {
        val gemini = ModelCapabilitiesInference.inferProviderModel("gemini-4-carbon")
        assertEquals(256_000, gemini.contextLength)
        assertTrue(gemini.supportsVision)
        assertTrue(gemini.supportsReasoning)

        val deepseek = ModelCapabilitiesInference.inferProviderModel("deepseek-v4-pro")
        assertEquals(256_000, deepseek.contextLength)
        assertFalse(deepseek.supportsVision)
        assertTrue(deepseek.supportsReasoning)

        val profile = ProviderProfile(
            name = "主力中转",
            provider = ProviderType.GOOGLE,
            baseUrl = "https://relay.example.com",
            apiKey = "sk-test",
            models = listOf(gemini, deepseek),
        )
        val derived = profile.toPresets()
        assertEquals(2, derived.size)
        assertEquals(profile.id, derived[0].providerProfileId)
        assertEquals("主力中转", derived[0].providerName)
        assertEquals(256_000, derived[0].contextLength)
    }
}
