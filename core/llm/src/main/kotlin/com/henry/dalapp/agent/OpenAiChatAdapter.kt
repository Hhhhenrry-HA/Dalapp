package com.henry.dalapp.agent

import com.henry.dalapp.agent.ProviderProtocolRules.ReasoningMode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * OpenAI Chat Completions 兼容协议（/chat/completions）。
 * 参照小白助手 adapters/openai-compatible.js：
 * - 助手原生消息整体存为 `openaiCompatibleMessage`，签名、reasoning_details、extra_content 原样回放；
 * - 流式 tool_calls 按 wire index / id 归入唯一槽位，无法唯一归属即停止本轮；
 * - 带思维签名的并行批次在执行前整体校验，损坏则不执行任何工具。
 */
internal object OpenAiChatAdapter : ProviderAdapter {

    const val PAYLOAD_KEY = "openaiCompatibleMessage"

    private val CACHE_CONTROL = buildJsonObject { put("type", JsonPrimitive("ephemeral")) }

    /** 流式增量中按字符串拼接的字段。 */
    private val APPENDABLE_FIELDS = setOf("content", "refusal", "arguments", "reasoning_content", "reasoning_text", "thinking", "text")

    /** 部分中转把 Google 签名附在调用 id 后。 */
    private const val ID_SIGNATURE_MARKER = "__thought__"

    override fun httpRequest(request: LlmChatRequest, body: String): Request =
        Request.Builder()
            .url("${ProviderEndpoints.openAiBase(request.preset.baseUrl)}/chat/completions")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "text/event-stream")
            .providerAuth(request.preset.provider, request.preset.apiKey)
            .build()

    override fun newAccumulator(request: LlmChatRequest): StreamAccumulator =
        Accumulator(ModelFamily.resolve(request.preset.model))

    // ---------------------------------------------------------------------
    // 请求体
    // ---------------------------------------------------------------------

    override fun buildBody(request: LlmChatRequest): JsonObject {
        val preset = request.preset
        val family = ModelFamily.resolve(preset.model)
        val mode = ProviderProtocolRules.mode(preset, request.reasoningLevel)
        val tools = if (preset.supportsTools) request.tools else emptyList()
        val claudeCaching = family == ModelFamily.CLAUDE
        val thinkingWithTools = family == ModelFamily.DEEPSEEK && tools.isNotEmpty() && mode != ReasoningMode.OFF

        var messages = buildMessages(request, family, thinkingWithTools, claudeCaching)
        if (claudeCaching) messages = applyClaudePromptCaching(messages)

        return buildJsonObject {
            put("model", JsonPrimitive(preset.model))
            put("stream", JsonPrimitive(true))
            put("stream_options", buildJsonObject { put("include_usage", JsonPrimitive(true)) })
            if (preset.maxOutputTokens > 0) {
                val key = if (ProviderProtocolRules.usesMaxCompletionTokens(family)) "max_completion_tokens" else "max_tokens"
                put(key, JsonPrimitive(preset.maxOutputTokens))
            }
            if (!ProviderProtocolRules.omitTemperatureOpenAiCompatible(family, mode, preset.supportsReasoning)) {
                preset.temperature?.let { put("temperature", JsonPrimitive(it)) }
            }
            reasoningControls(family, mode, request.reasoningLevel, preset.model).forEach { (k, v) -> put(k, v) }
            put("messages", JsonArray(messages))
            if (tools.isNotEmpty()) {
                put(
                    "tools",
                    buildJsonArray {
                        for (tool in tools) {
                            val parameters = if (family == ModelFamily.GEMINI) {
                                GoogleGeminiProtocol.sanitizeToolSchema(tool.parametersSchema)
                            } else {
                                tool.parametersSchema
                            }
                            add(
                                buildJsonObject {
                                    put("type", JsonPrimitive("function"))
                                    put(
                                        "function",
                                        buildJsonObject {
                                            put("name", JsonPrimitive(tool.name))
                                            put("description", JsonPrimitive(tool.description))
                                            put("parameters", parameters)
                                        },
                                    )
                                },
                            )
                        }
                    },
                )
                put("tool_choice", JsonPrimitive("auto"))
            }
        }
    }

    /** reasoning-capabilities.js 的 OpenAI 兼容档位：Kimi 关闭用 "off"，DeepSeek 用 thinking 开关，其余用 reasoning_effort。 */
    internal fun reasoningControls(family: ModelFamily, mode: ReasoningMode, level: ReasoningLevel, model: String): Map<String, JsonElement> {
        if (mode == ReasoningMode.INHERIT) return emptyMap()
        val effort = if (mode == ReasoningMode.ON) {
            val supported = if (family == ModelFamily.CLAUDE) ProviderProtocolRules.claudeEfforts(model) else ProviderProtocolRules.openAiCompatibleEfforts(family)
            ProviderProtocolRules.effort(level, supported)
        } else {
            null
        }
        return when (family) {
            ModelFamily.KIMI -> mapOf("reasoning_effort" to JsonPrimitive(effort ?: "off"))
            ModelFamily.DEEPSEEK -> buildMap {
                put("thinking", buildJsonObject { put("type", JsonPrimitive(if (effort == null) "disabled" else "enabled")) })
                if (effort != null) put("reasoning_effort", JsonPrimitive(effort))
            }
            else -> mapOf("reasoning_effort" to JsonPrimitive(effort ?: "none"))
        }
    }

    private fun buildMessages(
        request: LlmChatRequest,
        family: ModelFamily,
        thinkingWithTools: Boolean,
        arrayContent: Boolean,
    ): List<JsonObject> {
        val projected = HistoryProjector.projectForModel(request.messages)
        val supportsVision = request.preset.supportsVision
        val replay = RequestImages(projected, supportsVision)
        // 当前工具循环（最后一条真实用户消息之后）回放完整原生消息；经 Claude 中转时为保持缓存前缀，全部回放。
        val lastUserIndex = if (family == ModelFamily.CLAUDE) -1 else projected.indexOfLast { it.role == MessageRole.USER }
        val out = ArrayList<JsonObject>()

        if (request.systemPrompt.isNotBlank()) {
            out += buildJsonObject {
                put("role", JsonPrimitive("system"))
                put("content", textContent(request.systemPrompt, arrayContent))
            }
        }

        projected.forEachIndexed { index, msg ->
            when (msg.role) {
                MessageRole.USER -> out += buildJsonObject {
                    put("role", JsonPrimitive("user"))
                    val text = replay.userText(index)
                    val images = replay.userImages(index)
                    if (images.isEmpty()) {
                        put("content", textContent(text, arrayContent))
                    } else {
                        put(
                            "content",
                            buildJsonArray {
                                if (text.isNotEmpty()) add(textPart(text))
                                images.forEach { add(imagePart(it.encode())) }
                                if (arrayContent) add(textPart(trailingImageLabel(text, images)))
                            },
                        )
                    }
                }

                MessageRole.ASSISTANT -> {
                    val (text, images) = replay.assistant(index)
                    out += assistantMessage(msg, text.rebuilt, family, thinkingWithTools, fullNative = index > lastUserIndex)
                    if (images.isNotEmpty()) out += buildJsonObject {
                        put("role", JsonPrimitive("user"))
                        put("content", buildJsonArray {
                            add(textPart(ImageReplayPlan.ASSISTANT_IMAGES_HEADER))
                            for ((label, image) in images) {
                                add(textPart(label))
                                add(imagePart(image))
                            }
                        })
                    }
                }

                MessageRole.TOOL -> {
                    out += buildJsonObject {
                        put("role", JsonPrimitive("tool"))
                        put("tool_call_id", JsonPrimitive(msg.toolCallId.orEmpty()))
                        val content = if (family == ModelFamily.GEMINI) encodeGeminiToolResult(msg.content) else msg.content
                        put("content", textContent(content, arrayContent))
                    }
                    val batchEnds = projected.getOrNull(index + 1)?.role != MessageRole.TOOL
                    if (batchEnds) toolImagesMessage(projected, index, replay, arrayContent)?.let { out += it }
                }

                MessageRole.NOTICE, MessageRole.CHECKPOINT -> Unit
            }
        }
        return out
    }

    private fun assistantMessage(msg: AgentMessage, text: String, family: ModelFamily, thinkingWithTools: Boolean, fullNative: Boolean): JsonObject {
        val preserved = msg.nativePayload(PAYLOAD_KEY).obj()
        val preservedCalls = preserved?.get("tool_calls").arr()?.mapNotNull { it.obj() }.orEmpty()
        // 签名绑定供应商返回的原始调用字节，必须原样回放，不能被重建的 tool_calls 覆盖。
        val usePreservedCalls = preservedCalls.isNotEmpty() && preservedCalls.any(::hasThoughtSignature)
        val rebuiltCalls = msg.toolCalls.map(::rebuildToolCall)

        val message: JsonObject = if (preserved != null && fullNative && preservedCalls.any { !it["function"].obj()?.get("name").str().isNullOrBlank() }) {
            if (rebuiltCalls.isNotEmpty() && !usePreservedCalls) preserved.with("tool_calls", JsonArray(rebuiltCalls)) else preserved
        } else {
            buildJsonObject {
                put("role", JsonPrimitive("assistant"))
                put("content", JsonPrimitive(text))
                if (thinkingWithTools) {
                    preserved?.get("reasoning_content").str()?.let { put("reasoning_content", JsonPrimitive(it)) }
                }
                when {
                    usePreservedCalls -> put("tool_calls", JsonArray(preservedCalls))
                    rebuiltCalls.isNotEmpty() -> put("tool_calls", JsonArray(rebuiltCalls))
                }
            }
        }
        return completeToolCallReasoning(signUnsignedGeminiToolCalls(message, family), family, thinkingWithTools)
    }

    private fun rebuildToolCall(call: ToolCall): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(call.wireId()))
        put("type", JsonPrimitive("function"))
        put(
            "function",
            buildJsonObject {
                put("name", JsonPrimitive(call.name))
                put("arguments", JsonPrimitive(call.argumentsJson))
            },
        )
    }

    /** 没有任何签名的 Gemini 调用批次（跨模型历史）按 Google 文档注入官方占位签名；真实签名批次不经过此投影。 */
    private fun signUnsignedGeminiToolCalls(message: JsonObject, family: ModelFamily): JsonObject {
        val calls = message["tool_calls"].arr()?.mapNotNull { it.obj() } ?: return message
        if (family != ModelFamily.GEMINI || calls.isEmpty() || calls.any(::hasThoughtSignatureField)) return message
        val signed = calls.map { call ->
            val extra = call["extra_content"].obj() ?: JsonObject(emptyMap())
            val google = (extra["google"].obj() ?: JsonObject(emptyMap()))
                .with("thought_signature", JsonPrimitive(GoogleGeminiProtocol.SYNTHETIC_HISTORY_SIGNATURE))
                .with("thoughtSignature", JsonPrimitive(GoogleGeminiProtocol.SYNTHETIC_HISTORY_SIGNATURE))
            call.with("extra_content", extra.with("google", google))
        }
        return message.with("tool_calls", JsonArray(signed))
    }

    /**
     * DeepSeek 思考模式带工具时拒绝没有非空推理的历史工具调用：原生推理原样回放；
     * 没有推理的调用以其正文（唯一真实的意图陈述）补齐。Dalapp 历史中的工具调用全部来自模型回复，
     * 正文也为空时是一轮未思考的回复，按返回时的样子回放空推理。
     */
    private fun completeToolCallReasoning(message: JsonObject, family: ModelFamily, thinkingWithTools: Boolean): JsonObject {
        if (family != ModelFamily.DEEPSEEK || message["tool_calls"].arr().isNullOrEmpty()) return message
        if (!message["reasoning_content"].str().isNullOrEmpty()) return message
        val text = message["content"].str().orEmpty()
        val reasoning = if (thinkingWithTools && text.isNotBlank()) text else ""
        return message.with("reasoning_content", JsonPrimitive(reasoning))
    }

    private fun toolImagesMessage(projected: List<AgentMessage>, lastToolIndex: Int, replay: RequestImages, arrayContent: Boolean): JsonObject? {
        var start = lastToolIndex
        while (start > 0 && projected[start - 1].role == MessageRole.TOOL) start--
        val images = replay.toolImages(start, lastToolIndex + 1)
        if (images.isEmpty()) return null
        return buildJsonObject {
            put("role", JsonPrimitive("user"))
            put(
                "content",
                buildJsonArray {
                    add(textPart(ProviderContent.TOOL_IMAGES_HEADER))
                    for (image in images) {
                        add(textPart(image.text))
                        image.encoded?.let { add(imagePart(it)) }
                    }
                    if (arrayContent && images.last().encoded != null) add(textPart(images.last().text))
                },
            )
        }
    }

    /** Gemini 中转把结构化结果里的 `$ref` 键当作多模态引用；只有这种 JSON 才包成 `{"output": 原文}`，其余原样发送。 */
    private fun encodeGeminiToolResult(text: String): String {
        val parsed = parseJsonObject(text) ?: return text
        val encoded = GoogleGeminiProtocol.encodeToolResponseObject(text)
        return if (encoded == parsed) text else encoded.toString()
    }

    private fun textPart(text: String) = buildJsonObject {
        put("type", JsonPrimitive("text"))
        put("text", JsonPrimitive(text))
    }

    private fun imagePart(image: ProviderContent.EncodedImage) = buildJsonObject {
        val (mime, b64) = image
        put("type", JsonPrimitive("image_url"))
        put("image_url", buildJsonObject { put("url", JsonPrimitive("data:$mime;base64,$b64")) })
    }

    /** Claude 中转只在 text part 上读取缓存断点；末尾是图片时补一个稳定的文本锚点，使每次回放字节一致。 */
    private fun trailingImageLabel(text: String, images: List<RequestImages.Part>): String =
        if (text.isNotBlank()) images.last().name else images.joinToString(", ") { it.name }

    private fun textContent(text: String, asArray: Boolean): JsonElement =
        if (asArray && text.isNotBlank()) JsonArray(listOf(textPart(text))) else JsonPrimitive(text)

    /** OpenRouter 文档形式：system 末个 text part 与最后一条非 assistant 消息的末个非空 text part 各打一个断点。 */
    internal fun applyClaudePromptCaching(messages: List<JsonObject>): List<JsonObject> {
        val out = messages.toMutableList()
        val systemIndex = out.indexOfFirst { it["role"].str() == "system" }
        if (systemIndex >= 0) out[systemIndex] = markLastText(out[systemIndex])
        val lastIndex = out.indexOfLast { it["role"].str() != "assistant" && it["role"].str() != "system" }
        if (lastIndex >= 0) out[lastIndex] = markLastText(out[lastIndex])
        return out
    }

    private fun markLastText(message: JsonObject): JsonObject {
        val content = message["content"].arr() ?: return message
        val index = content.indexOfLast { it.obj()?.get("type").str() == "text" && !it.obj()?.get("text").str().isNullOrBlank() }
        if (index < 0) return message
        val marked = content.mapIndexed { i, part -> if (i == index) part.obj()!!.with("cache_control", CACHE_CONTROL) else part }
        return message.with("content", JsonArray(marked))
    }

    // ---------------------------------------------------------------------
    // 思维签名
    // ---------------------------------------------------------------------

    private fun signatureFromId(id: String?): String? = id?.indexOf(ID_SIGNATURE_MARKER)?.takeIf { it >= 0 }
        ?.let { id.substring(it + ID_SIGNATURE_MARKER.length) }

    private fun findSignatures(value: JsonElement, sink: MutableList<JsonElement>) {
        when (value) {
            is JsonArray -> value.forEach { findSignatures(it, sink) }
            is JsonObject -> {
                signatureFromId(value["id"].str())?.let { sink += JsonPrimitive(it) }
                for ((key, nested) in value) {
                    if (key.replace("_", "").replace("-", "").lowercase() == "thoughtsignature") sink += nested else findSignatures(nested, sink)
                }
            }
            else -> Unit
        }
    }

    private fun signatures(value: JsonElement): List<JsonElement> = ArrayList<JsonElement>().also { findSignatures(value, it) }

    private fun hasThoughtSignatureField(value: JsonElement): Boolean = signatures(value).isNotEmpty()

    private fun hasThoughtSignature(value: JsonElement): Boolean = signatures(value).any { !it.str().isNullOrEmpty() }

    /** 签名约束整个并行批次：任一项结构、名称、参数或签名损坏，唯一安全的处理是不执行任何工具。 */
    internal fun assertSignedBatchIntact(calls: List<JsonObject>) {
        if (calls.none(::hasThoughtSignatureField)) return
        for (call in calls) {
            val fn = call["function"].obj()
            val name = fn?.get("name").str().orEmpty().trim()
            val defect = when {
                fn == null -> SignedCallDefect.INVALID_SHAPE
                name.isEmpty() -> SignedCallDefect.MISSING_NAME
                parseJsonObject(fn["arguments"].str().orEmpty()) == null -> SignedCallDefect.INVALID_ARGUMENTS
                signatures(call).any { it.str().isNullOrEmpty() } -> SignedCallDefect.INVALID_SIGNATURE
                else -> null
            }
            if (defect != null) throw ProviderProtocolException(ProviderMessages.signedToolCallCorrupted(name, defect), issue = ReplyIssue.TOOL_ARGUMENTS)
        }
    }

    // ---------------------------------------------------------------------
    // 流式解析
    // ---------------------------------------------------------------------

    internal class Accumulator(private val family: ModelFamily = ModelFamily.OTHER) : StreamAccumulator {
        private val snapshot = LinkedHashMap<String, JsonElement>()
        private val calls = ArrayList<MutableMap<String, JsonElement>?>()
        private val wireSlots = HashMap<Int, MutableSet<Int>>()
        private var usage: TokenUsage? = null
        private var finishReason: String? = null

        override fun accept(event: SseParser.SseEvent) {
            val chunk = parseJsonObject(event.data) ?: return
            chunk["error"].obj()?.let { err ->
                throw streamFailure(err)
            }
            chunk["usage"].obj()?.let { ProviderUsage.chat(it, family) }?.let { usage = it }
            val choice = chunk["choices"].arr()?.firstOrNull().obj() ?: return
            choice["finish_reason"].str()?.let { finishReason = it }
            val delta = choice["delta"].obj() ?: return
            for ((key, value) in delta) {
                if (key == "tool_calls") value.arr()?.let(::appendToolCalls) else appendDelta(snapshot, key, value)
            }
        }

        /** 逐块增量原样拼接；续传块里的空字符串（常见于 id/type）不覆盖首块给出的值。 */
        private fun appendDelta(target: MutableMap<String, JsonElement>, key: String, value: JsonElement) {
            if (value is JsonNull) return
            val current = target[key]
            when {
                value is JsonObject -> {
                    val nested = LinkedHashMap(current.obj() ?: emptyMap())
                    value.forEach { (k, v) -> appendDelta(nested, k, v) }
                    target[key] = JsonObject(nested)
                }
                value.str() != null && key in APPENDABLE_FIELDS ->
                    target[key] = JsonPrimitive(current.str().orEmpty() + value.str())
                value.str() == "" && current != null -> Unit
                value is JsonArray && current is JsonArray -> target[key] = JsonArray(current + value)
                else -> target[key] = value
            }
        }

        private fun appendToolCalls(deltas: JsonArray) {
            val batch = deltas.mapNotNull { it.obj() }
            for (delta in batch) {
                val index = resolveSlot(delta, batch.size)
                while (calls.size <= index) calls.add(null)
                val call = calls[index] ?: LinkedHashMap<String, JsonElement>().also { calls[index] = it }
                for ((key, value) in delta) {
                    when {
                        key == "index" -> Unit
                        key == "function" && value is JsonObject -> {
                            val fn = LinkedHashMap(call["function"].obj() ?: emptyMap())
                            value.forEach { (k, v) -> appendFunctionField(fn, k, v) }
                            call["function"] = JsonObject(fn)
                        }
                        key == "function" -> Unit
                        else -> appendDelta(call, key, value)
                    }
                }
                delta["index"].int()?.let { wireSlots.getOrPut(it) { LinkedHashSet() }.add(index) }
            }
        }

        /** 工具名在部分供应商每片都完整重发；只有参数按增量拼接。 */
        private fun appendFunctionField(fn: MutableMap<String, JsonElement>, key: String, value: JsonElement) {
            if (key == "name") {
                val next = value.str() ?: return
                val current = fn["name"].str()
                fn["name"] = JsonPrimitive(
                    when {
                        current.isNullOrEmpty() || next.startsWith(current) -> next
                        current.startsWith(next) || next.isEmpty() -> current
                        else -> current + next
                    },
                )
            } else {
                appendDelta(fn, key, value)
            }
        }

        /** 对应 openai-compatible.js resolveStreamToolCallIndex：无法唯一归属的分片直接停止本轮。 */
        private fun resolveSlot(delta: JsonObject, batchSize: Int): Int {
            val id = delta["id"].str()?.takeIf { it.isNotEmpty() }
            val idIndex = if (id != null) calls.indexOfFirst { it?.get("id").str() == id } else -1
            val rawIndex = delta["index"]
            val wireIndex = rawIndex.int()
            if (rawIndex != null && rawIndex !is JsonNull && (wireIndex == null || wireIndex < 0)) {
                throw ProviderProtocolException(ProviderMessages.TOOL_CALL_IDENTITY_INVALID, issue = ReplyIssue.TOOL_ARGUMENTS)
            }
            val candidates: List<Int> = if (wireIndex == null) {
                calls.indices.filter { calls[it] != null }
            } else {
                wireSlots[wireIndex]?.toList() ?: if (calls.getOrNull(wireIndex) != null) listOf(wireIndex) else emptyList()
            }
            var index: Int? = when {
                id != null -> when {
                    idIndex >= 0 -> idIndex
                    wireIndex != null && candidates.size == 1 && calls[candidates[0]]?.get("id").str().isNullOrEmpty() -> candidates[0]
                    wireIndex != null && calls.getOrNull(wireIndex) == null -> wireIndex
                    else -> calls.size
                }
                candidates.size == 1 && (wireIndex != null || batchSize == 1) -> candidates[0]
                wireIndex != null && candidates.isEmpty() -> wireIndex
                batchSize == 1 && delta["function"].obj()?.let { fn -> !fn["arguments"].str().isNullOrBlank() && fn["name"].str() == null } == true -> {
                    // 顺序调用的参数尾片可能不带身份；完整 JSON 对象不能再接收参数片段。
                    val unfinished = candidates.filter { parseJsonObject(calls[it]?.get("function").obj()?.get("arguments").str().orEmpty()) == null }
                    unfinished.singleOrNull()
                }
                else -> null
            }
            if (index == null && batchSize == 1 && calls.count { it != null } <= 1) {
                index = calls.indexOfFirst { it != null }.coerceAtLeast(0)
            }
            return index ?: throw ProviderProtocolException(ProviderMessages.TOOL_CALL_IDENTITY_INVALID, issue = ReplyIssue.TOOL_ARGUMENTS)
        }

        private fun namedCalls(): List<JsonObject> = calls.filterNotNull()
            .filter { !it["function"].obj()?.get("name").str().isNullOrBlank() }
            .mapIndexed { i, call ->
                val fn = call["function"].obj()!!
                JsonObject(
                    call + mapOf(
                        "id" to JsonPrimitive(call["id"].str()?.ifEmpty { null } ?: "call_${i + 1}"),
                        "type" to JsonPrimitive("function"),
                        "function" to fn.with("arguments", JsonPrimitive(fn["arguments"].str().orEmpty())),
                    ),
                )
            }

        private fun toToolCalls(native: List<JsonObject>): List<ToolCall> = native.map { call ->
            val fn = call["function"].obj()!!
            val id = call["id"].str()!!
            ToolCall(id = id, name = fn["name"].str()!!, argumentsJson = fn["arguments"].str().orEmpty().ifBlank { "{}" }, providerId = id)
        }

        private fun thoughts(): List<ThoughtBlock> {
            val text = snapshot["reasoning_content"].str() ?: snapshot["reasoning"].str()
            return if (text.isNullOrBlank()) emptyList() else listOf(ThoughtBlock(text = text))
        }

        override fun draft(): StreamDraft = StreamDraft(
            text = snapshot["content"].str().orEmpty(),
            thoughts = thoughts(),
            provisionalToolCalls = toToolCalls(namedCalls()),
        )

        override fun finish(): LlmTurn {
            val completion = ProviderProtocolRules.completion(ProviderProtocolRules.Protocol.OPENAI, finishReason)
            val native = namedCalls()
            assertSignedBatchIntact(native)
            val message = buildJsonObject {
                put("role", JsonPrimitive("assistant"))
                snapshot.forEach { (k, v) -> if (k != "role") put(k, v) }
                if (native.isNotEmpty()) put("tool_calls", JsonArray(native))
            }
            return LlmTurn(
                text = snapshot["content"].str().orEmpty(),
                thoughts = thoughts(),
                toolCalls = toToolCalls(native),
                providerPayloadJson = buildJsonObject { put(PAYLOAD_KEY, message) }.toString(),
                usage = usage,
                finishReason = finishReason,
                completionState = completion,
            )
        }
    }
}
