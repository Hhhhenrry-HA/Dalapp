package com.henry.dalapp.agent

import com.henry.dalapp.agent.ProviderProtocolRules.AnthropicThinking
import com.henry.dalapp.agent.ProviderProtocolRules.ClaudeThinkingOff
import com.henry.dalapp.agent.ProviderProtocolRules.ReasoningMode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Anthropic Messages 协议（/v1/messages）。参照小白助手 adapters/anthropic.js：
 * - 助手原生内容块整体存为 `anthropicContent`，thinking / redacted_thinking 及签名原样回放；
 * - Claude 模型使用三个静态缓存断点：tools 末项、system 末块、消息末尾可缓存块；回放块上的旧标记先清除；
 * - 工具参数不是完整 JSON 对象时停止本轮，不执行也不以 `{}` 冒充。
 */
internal object AnthropicAdapter : ProviderAdapter {

    const val PAYLOAD_KEY = "anthropicContent"
    const val API_VERSION = "2023-06-01"

    private val CACHE_CONTROL = buildJsonObject { put("type", JsonPrimitive("ephemeral")) }
    private val CACHEABLE_BLOCKS = setOf("text", "image", "tool_use", "tool_result")

    override fun httpRequest(request: LlmChatRequest, body: String): Request =
        Request.Builder()
            .url(ProviderEndpoints.anthropic(request.preset.baseUrl, "messages"))
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .header("anthropic-version", API_VERSION)
            .header("Accept", "text/event-stream")
            .providerAuth(request.preset.provider, request.preset.apiKey)
            .build()

    /** 官方默认每页 20 条，取上限 1000 让绝大多数情况一页拿完；剩余页由调用方按 has_more 翻。 */
    fun modelListUrl(preset: ModelPreset): String = "${ProviderEndpoints.anthropic(preset.baseUrl, "models")}?limit=1000"

    override fun newAccumulator(request: LlmChatRequest): StreamAccumulator = Accumulator()

    // ---------------------------------------------------------------------
    // 请求体
    // ---------------------------------------------------------------------

    override fun buildBody(request: LlmChatRequest): JsonObject {
        val preset = request.preset
        val mode = ProviderProtocolRules.mode(preset, request.reasoningLevel)
        val thinking = ProviderProtocolRules.anthropicThinking(preset.model)
        val caching = ProviderProtocolRules.family(preset.model) == ModelFamily.CLAUDE
        val tools = if (preset.supportsTools) request.tools else emptyList()

        var maxTokens = preset.maxOutputTokens.coerceAtLeast(ProviderProtocolRules.ANTHROPIC_MIN_BUDGET)
        var budget: Int? = null
        if (mode == ReasoningMode.ON && thinking == AnthropicThinking.MANUAL) {
            // budget_tokens ≥ 1024 且必须小于 max_tokens，思考额度计入 max_tokens。
            val wanted = ProviderProtocolRules.anthropicBudget(request.reasoningLevel)
            budget = wanted.coerceAtMost(maxTokens - ProviderProtocolRules.ANTHROPIC_MIN_BUDGET)
                .coerceAtLeast(ProviderProtocolRules.ANTHROPIC_MIN_BUDGET)
            if (budget >= maxTokens) maxTokens = budget + ProviderProtocolRules.ANTHROPIC_MIN_BUDGET
        }

        val messages = buildMessages(request).toMutableList()
        if (caching) markCacheBreakpoints(messages)

        return buildJsonObject {
            put("model", JsonPrimitive(preset.model))
            put("stream", JsonPrimitive(true))
            put("max_tokens", JsonPrimitive(maxTokens))
            if (request.systemPrompt.isNotBlank()) {
                if (caching) {
                    put(
                        "system",
                        buildJsonArray { add(textBlock(request.systemPrompt).with("cache_control", CACHE_CONTROL)) },
                    )
                } else {
                    put("system", JsonPrimitive(request.systemPrompt))
                }
            }
            if (ProviderProtocolRules.anthropicAcceptsTemperature(preset.model, mode)) {
                preset.temperature?.let { put("temperature", JsonPrimitive(it)) }
            }
            when {
                mode == ReasoningMode.OFF -> when (ProviderProtocolRules.claudeThinkingOff(preset.model)) {
                    ClaudeThinkingOff.DISABLED -> put("thinking", buildJsonObject { put("type", JsonPrimitive("disabled")) })
                    ClaudeThinkingOff.BETWEEN_TOOLS -> put("thinking", buildJsonObject { put("type", JsonPrimitive("between_tools")) })
                    ClaudeThinkingOff.UNSUPPORTED -> throw IllegalStateException(ProviderMessages.thinkingCannotBeDisabled(preset.model))
                }
                mode == ReasoningMode.ON && thinking == AnthropicThinking.ADAPTIVE -> {
                    put(
                        "thinking",
                        buildJsonObject {
                            put("type", JsonPrimitive("adaptive"))
                            put("display", JsonPrimitive("summarized"))
                        },
                    )
                    put(
                        "output_config",
                        buildJsonObject {
                            put("effort", JsonPrimitive(ProviderProtocolRules.effort(request.reasoningLevel, ProviderProtocolRules.claudeEfforts(preset.model))))
                        },
                    )
                }
                mode == ReasoningMode.ON -> put(
                    "thinking",
                    buildJsonObject {
                        put("type", JsonPrimitive("enabled"))
                        put("budget_tokens", JsonPrimitive(budget!!))
                    },
                )
            }
            put("messages", JsonArray(messages))
            if (tools.isNotEmpty()) {
                put(
                    "tools",
                    buildJsonArray {
                        tools.forEachIndexed { i, tool ->
                            var def = buildJsonObject {
                                put("name", JsonPrimitive(tool.name))
                                put("description", JsonPrimitive(tool.description))
                                put("input_schema", tool.parametersSchema)
                            }
                            if (caching && i == tools.lastIndex) def = def.with("cache_control", CACHE_CONTROL)
                            add(def)
                        }
                    },
                )
                put("tool_choice", buildJsonObject { put("type", JsonPrimitive("auto")) })
            }
        }
    }

    private fun buildMessages(request: LlmChatRequest): List<JsonObject> {
        val projected = HistoryProjector.projectForModel(request.messages)
        val supportsVision = request.preset.supportsVision
        val out = ArrayList<JsonObject>()
        var i = 0
        while (i < projected.size) {
            val msg = projected[i]
            when (msg.role) {
                MessageRole.USER -> {
                    val text = ProviderContent.userText(msg, supportsVision)
                    val blocks = buildJsonArray {
                        ProviderContent.images(msg, supportsVision).forEach { add(imageBlock(it)) }
                        if (text.isNotBlank()) add(textBlock(text))
                    }
                    // 空用户消息不合法；只有附件被投影为空时补一个占位文本。
                    out += message("user", if (blocks.isEmpty()) JsonArray(listOf(textBlock(text.ifBlank { " " }))) else blocks)
                    i++
                }

                MessageRole.ASSISTANT -> {
                    val content = assistantBlocks(msg)
                    if (content.isNotEmpty()) out += message("assistant", content)
                    i++
                }

                MessageRole.TOOL -> {
                    val start = i
                    val blocks = ArrayList<JsonElement>()
                    while (i < projected.size && projected[i].role == MessageRole.TOOL) {
                        val t = projected[i]
                        blocks += buildJsonObject {
                            put("type", JsonPrimitive("tool_result"))
                            put("tool_use_id", JsonPrimitive(t.toolCallId.orEmpty()))
                            put("content", JsonPrimitive(t.content))
                            if (t.toolStatus == ToolOutcomeStatus.FAILED) put("is_error", JsonPrimitive(true))
                        }
                        i++
                    }
                    // 工具返回的图片直接追加在同一条 tool_result 用户消息末尾，不破坏 tool_use / tool_result 配对。
                    val images = ProviderContent.toolImages(projected.subList(start, i), supportsVision)
                    if (images.isNotEmpty()) {
                        blocks += textBlock(ProviderContent.TOOL_IMAGES_HEADER)
                        for (image in images) {
                            blocks += textBlock(image.label)
                            blocks += imageBlock(image.attachment)
                        }
                    }
                    out += message("user", JsonArray(blocks))
                }

                MessageRole.NOTICE, MessageRole.CHECKPOINT -> i++
            }
        }
        return out
    }

    /**
     * 原生块原样回放（含 thinking 签名与 redacted_thinking）；tool_use 只保留仍在本条投影调用中的项，
     * 空文本块会被 API 拒绝因而去掉，回放块上的缓存标记清除，本次请求的断点另行选择。
     */
    private fun assistantBlocks(msg: AgentMessage): JsonArray {
        val raw = msg.nativePayload(PAYLOAD_KEY).arr()
        if (!raw.isNullOrEmpty()) {
            val callIds = msg.toolCalls.map { it.wireId() }.toSet()
            return JsonArray(
                raw.mapNotNull { it.obj() }
                    .filter { block ->
                        when (block["type"].str()) {
                            "tool_use" -> block["id"].str() in callIds
                            "text" -> !block["text"].str().isNullOrBlank()
                            else -> true
                        }
                    }
                    .map { JsonObject(it - "cache_control") },
            )
        }
        return buildJsonArray {
            if (msg.hasVisibleText()) add(textBlock(msg.content))
            for (call in msg.toolCalls) {
                add(
                    buildJsonObject {
                        put("type", JsonPrimitive("tool_use"))
                        put("id", JsonPrimitive(call.wireId()))
                        put("name", JsonPrimitive(call.name))
                        // 无原生块的历史（来自其他协议）中，参数无效的调用已由执行器以失败回执记录；input 必须是对象。
                        put("input", parseJsonObject(call.argumentsJson) ?: JsonObject(emptyMap()))
                    },
                )
            }
        }
    }

    /**
     * 消息区用两个断点：本次请求末尾（写入新缓存），以及上一次请求末尾——即最后一条助手消息之前的最后一个可缓存块，
     * 上一次请求正是在那里写入的。读缓存时每个断点只向前回溯 20 个位置，本轮新增内容超过 20 个位置（多图工具结果、
     * 长串思考与工具交替）时，单靠末尾断点找不到上次的写入；第二个断点让它总能命中。连同工具与系统提示共 4 个，正好是上限。
     * https://platform.claude.com/docs/en/build-with-claude/prompt-caching
     */
    private fun markCacheBreakpoints(messages: MutableList<JsonObject>) {
        markLastCacheable(messages, messages.size)
        val lastAssistant = messages.indexOfLast { it["role"].str() == "assistant" }
        if (lastAssistant > 0) markLastCacheable(messages, lastAssistant)
    }

    /** 给 [endExclusive] 之前最后一个可缓存块打断点。 */
    private fun markLastCacheable(messages: MutableList<JsonObject>, endExclusive: Int) {
        for (m in (0 until endExclusive).reversed()) {
            val content = messages[m]["content"].arr() ?: continue
            val b = content.indexOfLast { block ->
                val obj = block.obj() ?: return@indexOfLast false
                obj["type"].str() in CACHEABLE_BLOCKS && (obj["type"].str() != "text" || !obj["text"].str().isNullOrBlank())
            }
            if (b < 0) continue
            val marked = content.mapIndexed { i, block -> if (i == b) block.obj()!!.with("cache_control", CACHE_CONTROL) else block }
            messages[m] = messages[m].with("content", JsonArray(marked))
            return
        }
    }

    private fun message(role: String, content: JsonArray) = buildJsonObject {
        put("role", JsonPrimitive(role))
        put("content", content)
    }

    private fun textBlock(text: String) = buildJsonObject {
        put("type", JsonPrimitive("text"))
        put("text", JsonPrimitive(text))
    }

    private fun imageBlock(attachment: MessageAttachment) = buildJsonObject {
        val (mime, b64) = ProviderContent.encodeImage(attachment)
        put("type", JsonPrimitive("image"))
        put(
            "source",
            buildJsonObject {
                put("type", JsonPrimitive("base64"))
                put("media_type", JsonPrimitive(mime))
                put("data", JsonPrimitive(b64))
            },
        )
    }

    // ---------------------------------------------------------------------
    // 流式解析
    // ---------------------------------------------------------------------

    private class BlockState(val start: JsonObject) {
        val type: String = start["type"].str().orEmpty()
        val text = StringBuilder()
        val signature = StringBuilder()
        val json = StringBuilder()
    }

    internal class Accumulator : StreamAccumulator {
        private val blocks = sortedMapOf<Int, BlockState>()
        private var inputTokens = 0
        private var cacheReadTokens = 0
        private var cacheWriteTokens = 0
        private var outputTokens = 0
        private var sawUsage = false
        private var stopReason: String? = null

        override fun accept(event: SseParser.SseEvent) {
            val obj = parseJsonObject(event.data) ?: return
            when (obj["type"].str() ?: event.event) {
                "message_start" -> obj["message"].obj()?.get("usage").obj()?.let(::readUsage)
                "content_block_start" -> {
                    val index = obj["index"].int() ?: blocks.size
                    val block = obj["content_block"].obj() ?: return
                    blocks[index] = BlockState(block)
                }
                "content_block_delta" -> {
                    val state = obj["index"].int()?.let { blocks[it] } ?: return
                    val delta = obj["delta"].obj() ?: return
                    when (delta["type"].str()) {
                        "text_delta" -> state.text.append(delta["text"].str().orEmpty())
                        "thinking_delta" -> state.text.append(delta["thinking"].str().orEmpty())
                        "signature_delta" -> state.signature.append(delta["signature"].str().orEmpty())
                        "input_json_delta" -> state.json.append(delta["partial_json"].str().orEmpty())
                    }
                }
                "message_delta" -> {
                    obj["delta"].obj()?.get("stop_reason").str()?.let { stopReason = it }
                    obj["usage"].obj()?.let(::readUsage)
                }
                "error" -> {
                    val err = obj["error"].obj()
                    val detail = listOfNotNull(err?.get("type").str(), err?.get("message").str()).joinToString(": ")
                    throw ProviderProtocolException(ProviderMessages.streamError(detail.ifBlank { obj.toString() }))
                }
            }
        }

        /** message_delta 的 usage 是累计值，出现的字段覆盖 message_start 的值。 */
        private fun readUsage(u: JsonObject) {
            u["input_tokens"].int()?.let { inputTokens = it; sawUsage = true }
            u["cache_read_input_tokens"].int()?.let { cacheReadTokens = it; sawUsage = true }
            u["cache_creation_input_tokens"].int()?.let { cacheWriteTokens = it; sawUsage = true }
            u["output_tokens"].int()?.let { outputTokens = it; sawUsage = true }
        }

        private fun text(): String = blocks.values.filter { it.type == "text" }.joinToString("") { it.text }

        private fun thoughts(): List<ThoughtBlock> {
            val text = blocks.values.filter { it.type == "thinking" }.joinToString("") { it.text }
            return if (text.isBlank()) emptyList() else listOf(ThoughtBlock(text = text))
        }

        private fun toolBlocks(): List<Pair<Int, BlockState>> =
            blocks.entries.filter { it.value.type == "tool_use" && !it.value.start["name"].str().isNullOrBlank() }.map { it.key to it.value }

        private fun callId(index: Int, state: BlockState): String = state.start["id"].str()?.ifBlank { null } ?: "claude_tool_$index"

        override fun draft(): StreamDraft = StreamDraft(
            text = text(),
            thoughts = thoughts(),
            provisionalToolCalls = toolBlocks().map { (index, state) ->
                val id = callId(index, state)
                ToolCall(id = id, name = state.start["name"].str()!!, argumentsJson = state.json.toString().ifBlank { "{}" }, providerId = id)
            },
        )

        override fun finish(): LlmTurn {
            val completion = ProviderProtocolRules.completion(ProviderProtocolRules.Protocol.ANTHROPIC, stopReason)
            val inputs = toolBlocks().associate { (index, state) ->
                val raw = state.json.toString()
                val input = if (raw.isBlank()) {
                    JsonObject(emptyMap())
                } else {
                    parseJsonObject(raw) ?: throw ProviderProtocolException(ProviderMessages.toolArgumentsInvalid(state.start["name"].str()!!))
                }
                index to input
            }
            val native = buildJsonArray {
                for ((index, state) in blocks) {
                    when (state.type) {
                        "thinking" -> add(
                            buildJsonObject {
                                put("type", JsonPrimitive("thinking"))
                                put("thinking", JsonPrimitive(state.text.toString()))
                                if (state.signature.isNotEmpty()) put("signature", JsonPrimitive(state.signature.toString()))
                            },
                        )
                        "text" -> add(textBlock(state.text.toString()))
                        "tool_use" -> inputs[index]?.let { input ->
                            add(
                                buildJsonObject {
                                    put("type", JsonPrimitive("tool_use"))
                                    put("id", JsonPrimitive(callId(index, state)))
                                    put("name", state.start["name"]!!)
                                    put("input", input)
                                },
                            )
                        }
                        // redacted_thinking 等其余块按开始时的完整内容原样保存，下一轮签名校验依赖它们。
                        else -> add(state.start)
                    }
                }
            }
            val toolCalls = toolBlocks().map { (index, state) ->
                val id = callId(index, state)
                ToolCall(id = id, name = state.start["name"].str()!!, argumentsJson = inputs.getValue(index).toString(), providerId = id)
            }
            val usage = if (sawUsage) {
                TokenUsage(
                    promptTokens = inputTokens + cacheReadTokens + cacheWriteTokens,
                    completionTokens = outputTokens,
                    cachedPromptTokens = cacheReadTokens,
                )
            } else {
                null
            }
            return LlmTurn(
                text = text(),
                thoughts = thoughts(),
                toolCalls = toolCalls,
                providerPayloadJson = buildJsonObject { put(PAYLOAD_KEY, native) }.toString(),
                usage = usage,
                finishReason = stopReason,
                completionState = completion,
            )
        }
    }
}
