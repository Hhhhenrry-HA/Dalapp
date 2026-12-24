package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Google Gemini / Vertex 中转协议（streamGenerateContent?alt=sse）。
 * part 清洗、签名与 `$ref` 编码规则在 [GoogleGeminiProtocol]；本对象只负责请求组装与流式解析。
 */
internal object GoogleGeminiAdapter : ProviderAdapter {

    const val PAYLOAD_KEY = "googleContent"

    override fun httpRequest(request: LlmChatRequest, body: String): Request =
        Request.Builder()
            .url(ProviderEndpoints.google(request.preset.baseUrl, "models/${request.preset.model}:streamGenerateContent?alt=sse"))
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "text/event-stream")
            .providerAuth(request.preset.provider, request.preset.apiKey)
            .build()

    override fun newAccumulator(request: LlmChatRequest): StreamAccumulator = Accumulator()

    override fun buildBody(request: LlmChatRequest): JsonObject {
        val preset = request.preset
        val projected = HistoryProjector.projectForModel(request.messages)
        return buildJsonObject {
            if (request.systemPrompt.isNotBlank()) {
                put("systemInstruction", buildJsonObject { put("parts", buildJsonArray { add(textPart(request.systemPrompt)) }) })
            }
            put("safetySettings", GoogleGeminiProtocol.buildSafetySettingsOff())
            put("generationConfig", generationConfig(preset, request.reasoningLevel))
            put("contents", buildContents(projected, preset.supportsVision))
            if (preset.supportsTools && request.tools.isNotEmpty()) {
                put(
                    "tools",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put(
                                    "functionDeclarations",
                                    buildJsonArray {
                                        for (tool in request.tools) {
                                            add(
                                                buildJsonObject {
                                                    put("name", JsonPrimitive(tool.name))
                                                    put("description", JsonPrimitive(tool.description))
                                                    put("parameters", GoogleGeminiProtocol.sanitizeToolSchema(tool.parametersSchema))
                                                },
                                            )
                                        }
                                    },
                                )
                            },
                        )
                    },
                )
            }
        }
    }

    private fun generationConfig(preset: ModelPreset, level: ReasoningLevel) = buildJsonObject {
        if (preset.maxOutputTokens > 0) put("maxOutputTokens", JsonPrimitive(preset.maxOutputTokens))
        preset.temperature?.let { put("temperature", JsonPrimitive(it)) }
        if (preset.supportsReasoning && level != ReasoningLevel.AUTO) {
            val isGemini25 = preset.model.contains("2.5", ignoreCase = true)
            if (level == ReasoningLevel.OFF && isGemini25 && Regex("""2\.5-pro""", RegexOption.IGNORE_CASE).containsMatchIn(preset.model)) {
                throw IllegalStateException(ProviderMessages.thinkingCannotBeDisabled(preset.model))
            }
            put(
                "thinkingConfig",
                buildJsonObject {
                    put("includeThoughts", JsonPrimitive(level.isEnabled))
                    if (isGemini25) {
                        val budget = when (level) {
                            ReasoningLevel.OFF -> 0
                            ReasoningLevel.LOW -> 2_048
                            ReasoningLevel.MEDIUM -> 8_192
                            ReasoningLevel.HIGH -> 16_384
                            ReasoningLevel.XHIGH -> 24_576
                            ReasoningLevel.AUTO -> -1
                        }
                        put("thinkingBudget", JsonPrimitive(budget))
                    } else if (level.isEnabled) {
                        put("thinkingLevel", JsonPrimitive(level.name))
                    }
                },
            )
        }
    }

    private fun buildContents(projected: List<AgentMessage>, supportsVision: Boolean) = buildJsonArray {
        val replay = RequestImages(projected, supportsVision)
        var i = 0
        while (i < projected.size) {
            val msg = projected[i]
            when (msg.role) {
                MessageRole.USER -> {
                    val text = replay.userText(i)
                    val images = replay.userImages(i)
                    add(
                        content(
                            "user",
                            buildJsonArray {
                                if (text.isNotEmpty() || images.isEmpty()) add(textPart(text))
                                images.forEach { add(inlineData(it.encode())) }
                            },
                        ),
                    )
                    i++
                }

                MessageRole.ASSISTANT -> {
                    val (text, images) = replay.assistant(i)
                    val native = msg.nativePayload(PAYLOAD_KEY).obj()?.get("parts").arr()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let(GoogleGeminiProtocol::sanitizeReplayParts)
                        ?.takeIf { it.isNotEmpty() }
                    val parts = buildJsonArray {
                        val base = native ?: GoogleGeminiProtocol.sanitizeReplayParts(rebuiltParts(msg, text.rebuilt))
                        base.forEach { add(it) }
                        if (native != null && text.afterNative.isNotBlank()) add(textPart(text.afterNative))
                        for ((label, image) in images) {
                            add(textPart(label))
                            add(inlineData(image))
                        }
                    }
                    val signed = GoogleGeminiProtocol.ensureFunctionCallSignatures(parts)
                    if (signed.isNotEmpty()) add(content("model", signed))
                    i++
                }

                MessageRole.TOOL -> {
                    val start = i
                    val parts = ArrayList<JsonElement>()
                    while (i < projected.size && projected[i].role == MessageRole.TOOL) {
                        val t = projected[i]
                        val providerCallId = projected[start - 1].toolCalls.firstOrNull {
                            it.wireId() == t.toolCallId
                        }?.providerId?.trim()
                        parts += buildJsonObject {
                            put(
                                "functionResponse",
                                buildJsonObject {
                                    if (!providerCallId.isNullOrBlank()) put("id", JsonPrimitive(providerCallId))
                                    put("name", JsonPrimitive(t.toolName.orEmpty()))
                                    put("response", GoogleGeminiProtocol.encodeToolResponseObject(t.content))
                                },
                            )
                        }
                        i++
                    }
                    // 工具返回的图片紧跟在同一 user turn 的 functionResponse 之后。
                    val images = replay.toolImages(start, i)
                    if (images.isNotEmpty()) {
                        parts += textPart(ProviderContent.TOOL_IMAGES_HEADER)
                        for (image in images) {
                            parts += textPart(image.text)
                            image.encoded?.let { parts += inlineData(it) }
                        }
                    }
                    add(content("user", JsonArray(parts)))
                }

                MessageRole.NOTICE, MessageRole.CHECKPOINT -> i++
            }
        }
    }

    /** 无原生 parts 的历史（来自其他协议）。input 必须是对象；参数无效的调用已由执行器以失败回执记录。 */
    private fun rebuiltParts(msg: AgentMessage, text: String) = buildJsonArray {
        if (text.isNotBlank()) add(textPart(text))
        for (call in msg.toolCalls) {
            add(
                buildJsonObject {
                    put(
                        "functionCall",
                        buildJsonObject {
                            call.providerId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("id", JsonPrimitive(it)) }
                            put("name", JsonPrimitive(call.name))
                            put("args", parseJsonObject(call.argumentsJson) ?: JsonObject(emptyMap()))
                        },
                    )
                },
            )
        }
    }

    private fun content(role: String, parts: JsonArray) = buildJsonObject {
        put("role", JsonPrimitive(role))
        put("parts", parts)
    }

    private fun textPart(text: String) = buildJsonObject { put("text", JsonPrimitive(text)) }

    private fun inlineData(image: ProviderContent.EncodedImage) = buildJsonObject {
        val (mime, b64) = image
        put(
            "inlineData",
            buildJsonObject {
                put("mimeType", JsonPrimitive(mime))
                put("data", JsonPrimitive(b64))
            },
        )
    }

    internal class Accumulator : StreamAccumulator {
        private val text = StringBuilder()
        private val thought = StringBuilder()
        private val collectedParts = ArrayList<JsonElement>()
        private val toolCalls = ArrayList<ToolCall>()
        private var usage: TokenUsage? = null
        private var finishReason: String? = null
        private var blockReason: String? = null

        override fun accept(event: SseParser.SseEvent) {
            val obj = parseJsonObject(event.data) ?: return
            obj["error"].obj()?.let { err ->
                throw streamFailure(err)
            }
            obj["promptFeedback"].obj()?.get("blockReason").str()?.let { blockReason = it }
            obj["usageMetadata"].obj()?.let(ProviderUsage::gemini)?.let { usage = it }
            val candidate = obj["candidates"].arr()?.firstOrNull().obj() ?: return
            candidate["finishReason"].str()?.let { finishReason = it }
            val parts = candidate["content"].obj()?.get("parts").arr() ?: return
            for (part in parts) {
                collectedParts += part
                val p = part.obj() ?: continue
                val isThought = (p["thought"] as? JsonPrimitive)?.booleanOrNull == true
                p["text"].str()?.takeIf { it.isNotEmpty() }?.let { if (isThought) thought.append(it) else text.append(it) }
                p["functionCall"].obj()?.let { fn ->
                    val providerId = fn["id"].str()
                    val id = providerId?.ifBlank { null } ?: "gemini_call_${toolCalls.size + 1}"
                    toolCalls += ToolCall(id = id, name = fn["name"].str().orEmpty(), argumentsJson = fn["args"]?.toString() ?: "{}", providerId = providerId)
                }
            }
        }

        private fun thoughts(): List<ThoughtBlock> = if (thought.isBlank()) emptyList() else listOf(ThoughtBlock(text = thought.toString()))

        override fun draft(): StreamDraft = StreamDraft(text = text.toString(), thoughts = thoughts(), provisionalToolCalls = toolCalls.toList())

        override fun finish(): LlmTurn {
            val completion = ProviderProtocolRules.completion(ProviderProtocolRules.Protocol.GOOGLE, finishReason, refused = blockReason != null)
            val payload = buildJsonObject {
                put(PAYLOAD_KEY, content("model", GoogleGeminiProtocol.sanitizeReplayParts(collectedParts)))
            }
            return LlmTurn(
                text = text.toString(),
                thoughts = thoughts(),
                toolCalls = toolCalls.toList(),
                providerPayloadJson = payload.toString(),
                usage = usage,
                finishReason = finishReason,
                completionState = completion,
            )
        }
    }
}
