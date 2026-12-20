package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Estimates model-visible history using the reference's 3.35 UTF-8 bytes/token and 1,600 tokens/image. */
object ContextTokens {
    private const val IMAGE_TOKENS = 1_600L
    private const val DOCUMENT_BYTES = 180_000L // 60,000 UTF-16 code units, at most three UTF-8 bytes each.
    private const val GEMINI_SIGNATURE = "skip_thought_signature_validator"
    private val emptyObject = JsonObject(emptyMap())
    private val omittedSchemaKeys = setOf("\$schema", "additionalProperties", "\$defs", "definitions")
    private val geminiDataKeys = setOf("text", "inlineData", "functionCall", "functionResponse", "fileData", "executableCode", "codeExecutionResult")

    fun estimate(request: LlmChatRequest): Int {
        val preset = request.preset
        val history = HistoryProjector.projectForModel(request.messages, preset)
        val lastUser = history.indexOfLast { it.role == MessageRole.USER }
        val wire = Wire(preset, request.tools.isNotEmpty(), request.reasoningLevel)
        val cost = Cost()
        if (request.systemPrompt.isNotBlank()) cost.add(message("system", request.systemPrompt))
        if (preset.supportsTools) request.tools.forEach { cost.add(wire.definition(it)) }
        var calls: Map<String, ToolCall> = emptyMap()
        for ((index, entry) in history.withIndex()) {
            if (entry.role != MessageRole.TOOL) calls = entry.toolCalls.associateBy { it.wireId() }
            wire.add(cost, entry, index > lastUser, entry.toolCallId?.let(calls::get))
        }
        return cost.tokens()
    }

    /** Prices an active tail item even when its preceding tool call is absent. */
    fun messageCost(message: AgentMessage, preset: ModelPreset): Int = Cost().apply {
        Wire(preset, preset.supportsTools, preset.reasoningLevel).add(this, message, afterUser = true)
    }.tokens()

    private class Wire(private val preset: ModelPreset, hasTools: Boolean, level: ReasoningLevel) {
        private val provider = preset.provider
        private val google = provider == ProviderType.GOOGLE || provider == ProviderType.GOOGLE_VERTEX
        private val compatible = provider == ProviderType.OPENAI_COMPATIBLE
        private val model = preset.model.lowercase()
        private val deepSeek = compatible && "deepseek" in model
        private val kimi = "kimi" in model || "moonshot" in model
        private val geminiChat = compatible && !deepSeek && !kimi && "gemini" in model
        private val claudeChat = compatible && !deepSeek && !kimi && !geminiChat && "claude" in model
        private val deepSeekThinking = deepSeek && preset.supportsTools && hasTools &&
            (!preset.supportsReasoning || level != ReasoningLevel.OFF)

        fun definition(tool: ToolDefinition): JsonObject {
            val schema = if (google || geminiChat) geminiSchema(tool.parametersSchema) else tool.parametersSchema
            val schemaKey = if (provider == ProviderType.ANTHROPIC) "input_schema" else "parameters"
            val fields = obj("name" to str(tool.name), "description" to str(tool.description), schemaKey to schema)
            return when (provider) {
                ProviderType.OPENAI_COMPATIBLE -> obj("type" to str("function"), "function" to fields)
                ProviderType.OPENAI_RESPONSES -> JsonObject(fields + mapOf("type" to str("function"), "strict" to JsonPrimitive(false)))
                else -> fields
            }
        }

        fun add(cost: Cost, entry: AgentMessage, afterUser: Boolean, call: ToolCall? = null) {
            when (entry.role) {
                MessageRole.USER -> addUser(cost, entry)
                MessageRole.ASSISTANT -> addAssistant(cost, entry, afterUser)
                MessageRole.TOOL -> addReceipt(cost, entry, call)
                MessageRole.NOTICE, MessageRole.CHECKPOINT -> Unit
            }
        }

        private fun addUser(cost: Cost, entry: AgentMessage) {
            val images = if (preset.supportsVision) entry.attachments.filter { it.kind == AttachmentKind.IMAGE } else emptyList()
            val text = entry.modelUserText()
            val content = if (images.size != entry.attachments.size) text.trimEnd() else text
            cost.add(message("user", content))
            cost.images += images.size
            for (attachment in entry.attachments) when (attachment.kind) {
                AttachmentKind.IMAGE -> if (!preset.supportsVision) cost.add(str(attachment.name))
                AttachmentKind.BINARY -> cost.add(obj(
                    "name" to str(attachment.name), "mime" to str(attachment.mimeType), "size" to JsonPrimitive(attachment.sizeBytes),
                ))
                AttachmentKind.TEXT_DOCUMENT -> {
                    cost.add(obj("name" to str(attachment.name), "mime" to str(attachment.mimeType), "text" to str("")))
                    cost.addBytes(attachment.sizeBytes.coerceIn(0L, DOCUMENT_BYTES))
                }
            }
            if (claudeChat && images.isNotEmpty()) {
                cost.add(str(if (content.isNotBlank()) images.last().name else images.joinToString(", ") { it.name }))
            }
        }

        private fun addAssistant(cost: Cost, entry: AgentMessage, afterUser: Boolean) {
            val payload = entry.providerPayloadJson?.let(::parseObject).orEmpty()
            when (provider) {
                ProviderType.OPENAI_COMPATIBLE -> cost.add(chatReply(entry, payload["openaiCompatibleMessage"] as? JsonObject, afterUser))
                ProviderType.OPENAI_RESPONSES -> {
                    val output = payload["openAIResponseOutput"] as? JsonArray
                    if (!output.isNullOrEmpty()) output.forEach(cost::add) else {
                        if (entry.hasVisibleText()) cost.add(message("assistant", entry.content))
                        for (call in entry.toolCalls) cost.add(obj(
                            "type" to str("function_call"), "call_id" to str(call.wireId()), "name" to str(call.name),
                            "arguments" to str(call.argumentsJson), "status" to str("completed"),
                        ))
                    }
                }
                ProviderType.ANTHROPIC -> addAnthropic(cost, entry, payload["anthropicContent"] as? JsonArray)
                ProviderType.GOOGLE, ProviderType.GOOGLE_VERTEX -> addGemini(cost, entry, payload["googleContent"] as? JsonObject)
            }
        }

        private fun addAnthropic(cost: Cost, entry: AgentMessage, native: JsonArray?) {
            val blocks = if (!native.isNullOrEmpty()) {
                val ids = entry.toolCalls.mapTo(HashSet()) { it.wireId() }
                native.filterIsInstance<JsonObject>().filter { block ->
                    when (block["type"].string()) {
                        "tool_use" -> block["id"].string() in ids
                        "text" -> !block["text"].string().isNullOrBlank()
                        else -> true
                    }
                }.map { JsonObject(it - "cache_control") }
            } else buildList {
                if (entry.hasVisibleText()) add(obj("type" to str("text"), "text" to str(entry.content)))
                for (call in entry.toolCalls) add(obj(
                    "type" to str("tool_use"), "id" to str(call.wireId()), "name" to str(call.name),
                    "input" to (parseObject(call.argumentsJson) ?: emptyObject),
                ))
            }
            if (blocks.isNotEmpty()) cost.add(obj("role" to str("assistant"), "content" to JsonArray(blocks)))
        }

        private fun addGemini(cost: Cost, entry: AgentMessage, native: JsonObject?) {
            // The accumulator merges streamed parts before storing them.
            val parts = (native?.get("parts") as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { part ->
                when {
                    part["text"].string() == "" && part.keys.all { it == "text" || it == "thought" } -> null
                    part.keys.any { it in geminiDataKeys } -> part
                    !part["thoughtSignature"].string().isNullOrBlank() -> obj("text" to str(""), "thoughtSignature" to part.getValue("thoughtSignature"))
                    else -> null
                }
            }.ifEmpty {
                buildList {
                    if (entry.hasVisibleText()) add(obj("text" to str(entry.content)))
                    for (call in entry.toolCalls) {
                        val function = obj("name" to str(call.name), "args" to (parseObject(call.argumentsJson) ?: emptyObject)).toMutableMap()
                        call.providerId?.trim()?.takeIf(String::isNotEmpty)?.let { function["id"] = str(it) }
                        add(obj("functionCall" to JsonObject(function)))
                    }
                }
            }
            val firstCall = parts.indexOfFirst { "functionCall" in it }
            val signed = if (firstCall >= 0 && parts.none { !it["thoughtSignature"].string().isNullOrBlank() }) {
                parts.mapIndexed { i, part -> if (i == firstCall) JsonObject(part + ("thoughtSignature" to str(GEMINI_SIGNATURE))) else part }
            } else parts
            if (signed.isNotEmpty()) cost.add(obj("role" to str("model"), "parts" to JsonArray(signed)))
        }

        private fun chatReply(entry: AgentMessage, preserved: JsonObject?, afterUser: Boolean): JsonObject {
            val native = (preserved?.get("tool_calls") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            val signed = native.any { hasSignature(it, requireValue = true) }
            val fullReplay = (afterUser || claudeChat) && native.any {
                !(it["function"] as? JsonObject)?.get("name").string().isNullOrBlank()
            }
            val fields = if (fullReplay) preserved.orEmpty().toMutableMap() else message("assistant", entry.content).toMutableMap()
            if (!fullReplay || !signed) {
                val calls = if (signed) native else entry.toolCalls.map { call ->
                    obj("id" to str(call.wireId()), "type" to str("function"), "function" to obj(
                        "name" to str(call.name), "arguments" to str(call.argumentsJson),
                    ))
                }
                if (calls.isNotEmpty()) fields["tool_calls"] = JsonArray(calls)
            }
            if (!fullReplay && deepSeekThinking) {
                preserved?.get("reasoning_content").string()?.let { fields["reasoning_content"] = str(it) }
            }
            val calls = (fields["tool_calls"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            if (deepSeek && calls.isNotEmpty() && fields["reasoning_content"].string().isNullOrEmpty()) {
                val visible = fields["content"].string().orEmpty()
                fields["reasoning_content"] = str(if (deepSeekThinking && visible.isNotBlank()) visible else "")
            }
            if (geminiChat && calls.isNotEmpty() && calls.none { hasSignature(it, requireValue = false) }) {
                fields["tool_calls"] = JsonArray(calls.map { call ->
                    val extra = (call["extra_content"] as? JsonObject).orEmpty()
                    val google = (extra["google"] as? JsonObject).orEmpty()
                    val signature = str(GEMINI_SIGNATURE)
                    val metadata = JsonObject(google + mapOf("thought_signature" to signature, "thoughtSignature" to signature))
                    JsonObject(call + ("extra_content" to JsonObject(extra + ("google" to metadata))))
                })
            }
            return JsonObject(fields)
        }

        private fun addReceipt(cost: Cost, entry: AgentMessage, call: ToolCall?) {
            val id = str(call?.wireId() ?: entry.toolCallId.orEmpty())
            val raw = str(entry.content)
            val parsed = if (google || geminiChat) parseObject(entry.content) else null
            val needsWrapper = parsed != null && containsRef(parsed)
            val wrapped = obj("output" to raw)
            val result = when (provider) {
                ProviderType.GOOGLE, ProviderType.GOOGLE_VERTEX -> {
                    val body = obj("name" to str(entry.toolName.orEmpty()), "response" to (parsed?.takeUnless { needsWrapper } ?: wrapped)).toMutableMap()
                    call?.providerId?.trim()?.takeIf(String::isNotEmpty)?.let { body["id"] = str(it) }
                    obj("functionResponse" to JsonObject(body))
                }
                ProviderType.ANTHROPIC -> {
                    val fields = obj("type" to str("tool_result"), "tool_use_id" to id, "content" to raw)
                    if (entry.toolStatus == ToolOutcomeStatus.FAILED) JsonObject(fields + ("is_error" to JsonPrimitive(true))) else fields
                }
                ProviderType.OPENAI_RESPONSES -> obj("type" to str("function_call_output"), "call_id" to id, "output" to raw)
                ProviderType.OPENAI_COMPATIBLE -> obj(
                    "role" to str("tool"), "tool_call_id" to id, "content" to (if (needsWrapper) str(wrapped.toString()) else raw),
                )
            }
            cost.add(result)
            for (attachment in entry.toolImageAttachmentsForReplay(preset.supportsVision)) {
                cost.add(str("${entry.toolName.orEmpty()}: ${attachment.name}"))
                // A successful read is priced from its receipt, without opening local files in the meter.
                cost.images++
            }
        }
    }

    private fun geminiSchema(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.filterKeys { it !in omittedSchemaKeys }.mapValues { geminiSchema(it.value) })
        is JsonArray -> JsonArray(value.map(::geminiSchema))
        else -> value
    }

    private fun containsRef(value: JsonElement): Boolean = when (value) {
        is JsonObject -> "\$ref" in value || value.values.any(::containsRef)
        is JsonArray -> value.any(::containsRef)
        else -> false
    }

    private fun hasSignature(value: JsonElement, requireValue: Boolean): Boolean = when (value) {
        is JsonObject -> {
            val id = value["id"].string().orEmpty()
            val marker = "__thought__"
            val index = id.indexOf(marker)
            (index >= 0 && (!requireValue || index + marker.length < id.length)) || value.any { (key, part) ->
                if (key.replace("_", "").replace("-", "").lowercase() == "thoughtsignature") {
                    !requireValue || !part.string().isNullOrEmpty()
                } else hasSignature(part, requireValue)
            }
        }
        is JsonArray -> value.any { hasSignature(it, requireValue) }
        else -> false
    }

    private fun parseObject(value: String): JsonObject? = runCatching { AgentJson.parseToJsonElement(value) as? JsonObject }.getOrNull()
    private fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun str(value: String) = JsonPrimitive(value)
    private fun obj(vararg fields: Pair<String, JsonElement>) = JsonObject(linkedMapOf(*fields))
    private fun message(role: String, content: String) = obj("role" to str(role), "content" to str(content))

    private class Cost {
        private var bytes = 0L
        var images = 0L

        fun add(value: JsonElement) = addBytes(jsonBytes(value) + 1)
        fun addBytes(amount: Long) {
            bytes = (bytes + amount).coerceAtMost(Int.MAX_VALUE.toLong() * 335 / 100)
        }

        fun tokens(): Int {
            if (bytes == 0L && images == 0L) return 0
            // One extra byte accounts for the two outer brackets minus the final separator.
            val text = ((bytes + 1) * 100 + 334) / 335
            return (text + images * IMAGE_TOKENS).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }

    private fun jsonBytes(value: JsonElement): Long = when (value) {
        is JsonObject -> 2L + (value.size - 1).coerceAtLeast(0) + value.entries.sumOf { (key, part) ->
            utf8Bytes(key, quoted = true) + 1 + jsonBytes(part)
        }
        is JsonArray -> 2L + (value.size - 1).coerceAtLeast(0) + value.sumOf(::jsonBytes)
        is JsonPrimitive -> utf8Bytes(value.content, quoted = value.isString)
    }

    /** Counts escaped JSON UTF-8 without duplicating long strings in memory. */
    private fun utf8Bytes(value: String, quoted: Boolean): Long {
        var bytes = if (quoted) 2L else 0L
        var index = 0
        while (index < value.length) {
            val ch = value[index++]
            bytes += when {
                quoted && ch in "\"\\\b\t\n\r\u000C" -> 2
                quoted && ch.code < 32 -> 6
                ch.code < 128 -> 1
                ch.code < 2048 -> 2
                ch.isHighSurrogate() && index < value.length && value[index].isLowSurrogate() -> {
                    index++
                    4
                }
                ch.isSurrogate() -> 1
                else -> 3
            }
        }
        return bytes
    }
}
