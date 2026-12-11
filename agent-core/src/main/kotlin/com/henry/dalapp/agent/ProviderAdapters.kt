package com.henry.dalapp.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
private const val MAX_TEXT_ATTACHMENT_CHARS = 60_000

class DirectLlmClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
) : LlmAdapter {

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()

        internal fun normalizeOpenAiBaseUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ProviderType.OPENAI_COMPATIBLE.defaultBaseUrl
            val hasVersionSuffix = Regex("""/v\d+(?:alpha\d*|beta\d*)?$""", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
            return if (hasVersionSuffix) trimmed else "$trimmed/v1"
        }

        internal fun normalizeBaseUrl(raw: String, fallback: String): String {
            val trimmed = raw.trim().trimEnd('/')
            return trimmed.ifEmpty { fallback.trimEnd('/') }
        }
    }

    override suspend fun streamChat(
        request: LlmChatRequest,
        onDraft: (StreamDraft) -> Unit,
    ): LlmChatResult = withContext(Dispatchers.IO) {
        when (request.preset.provider) {
            ProviderType.OPENAI_COMPATIBLE -> streamOpenAiCompatible(request, onDraft)
            ProviderType.OPENAI_RESPONSES -> streamOpenAiResponses(request, onDraft)
            ProviderType.ANTHROPIC -> streamAnthropic(request, onDraft)
            ProviderType.GOOGLE, ProviderType.GOOGLE_VERTEX -> streamGoogle(request, onDraft)
        }
    }

    override suspend fun fetchModels(preset: ModelPreset): List<String> = withContext(Dispatchers.IO) {
        val (url, reqBuilder) = when (preset.provider) {
            ProviderType.OPENAI_COMPATIBLE, ProviderType.OPENAI_RESPONSES -> {
                val base = normalizeOpenAiBaseUrl(preset.baseUrl)
                val b = Request.Builder().url("$base/models").get()
                if (preset.apiKey.isNotBlank()) b.header("Authorization", "Bearer ${preset.apiKey.trim()}")
                "$base/models" to b
            }

            ProviderType.ANTHROPIC -> {
                val base = normalizeBaseUrl(preset.baseUrl, ProviderType.ANTHROPIC.defaultBaseUrl)
                val endpoint = if (base.endsWith("/v1")) "$base/models" else "$base/v1/models"
                val b = Request.Builder().url(endpoint).get()
                    .header("anthropic-version", "2023-06-01")
                if (preset.apiKey.isNotBlank()) b.header("Authorization", "Bearer ${preset.apiKey.trim()}")
                endpoint to b
            }

            ProviderType.GOOGLE, ProviderType.GOOGLE_VERTEX -> {
                val base = normalizeBaseUrl(preset.baseUrl, ProviderType.GOOGLE.defaultBaseUrl)
                val endpoint = if (Regex("""/v\d+(beta)?$""").containsMatchIn(base)) {
                    "$base/models"
                } else {
                    "$base/v1beta/models"
                }
                val b = Request.Builder().url(endpoint).get()
                if (preset.apiKey.isNotBlank()) b.header("x-goog-api-key", preset.apiKey.trim())
                endpoint to b
            }
        }

        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val bodyText = resp.body.string()
            if (!resp.isSuccessful) {
                throw IOException("拉取模型失败 (HTTP ${resp.code}) [$url]: ${bodyText.take(300)}")
            }
            parseModelListJson(bodyText)
        }
    }

    internal fun parseModelListJson(bodyText: String): List<String> {
        val root = AgentJson.parseToJsonElement(bodyText).jsonObject
        val out = LinkedHashSet<String>()
        root["data"]?.jsonArray?.forEach { elem ->
            elem.jsonObject["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let(out::add)
        }
        root["models"]?.jsonArray?.forEach { elem ->
            val obj = elem.jsonObject
            val id = obj["id"]?.jsonPrimitive?.contentOrNull
                ?: obj["name"]?.jsonPrimitive?.contentOrNull?.removePrefix("models/")
            if (!id.isNullOrBlank()) out.add(id)
        }
        return out.sorted()
    }

    // -------------------------------------------------------------------------
    // 1. OpenAI Compatible (/chat/completions)
    // -------------------------------------------------------------------------

    internal fun buildOpenAiCompatibleBody(request: LlmChatRequest): JsonObject {
        val projected = HistoryProjector.projectForModel(request.messages)
        return buildJsonObject {
            put("model", JsonPrimitive(request.preset.model))
            put("stream", JsonPrimitive(true))
            put("stream_options", buildJsonObject { put("include_usage", JsonPrimitive(true)) })
            if (request.preset.maxOutputTokens > 0) {
                put("max_tokens", JsonPrimitive(request.preset.maxOutputTokens))
            }
            request.preset.temperature?.let { put("temperature", JsonPrimitive(it)) }

            if (request.preset.supportsReasoning && request.reasoningLevel != ReasoningLevel.AUTO) {
                val effort = when (request.reasoningLevel) {
                    ReasoningLevel.OFF -> "none"
                    ReasoningLevel.LOW -> "low"
                    ReasoningLevel.MEDIUM -> "medium"
                    ReasoningLevel.HIGH -> "high"
                    ReasoningLevel.XHIGH -> "xhigh"
                    ReasoningLevel.AUTO -> null
                }
                effort?.let { put("reasoning_effort", JsonPrimitive(it)) }
            }

            put(
                "messages",
                buildJsonArray {
                    if (request.systemPrompt.isNotBlank()) {
                        add(
                            buildJsonObject {
                                put("role", JsonPrimitive("system"))
                                put("content", JsonPrimitive(request.systemPrompt))
                            },
                        )
                    }
                    for (msg in projected) {
                        when (msg.role) {
                            MessageRole.USER -> add(
                                buildJsonObject {
                                    put("role", JsonPrimitive("user"))
                                    val expandedText = buildUserTextWithTextAttachments(msg)
                                    val imageAttachments = msg.attachments.filter { it.kind == AttachmentKind.IMAGE }
                                    if (imageAttachments.isEmpty()) {
                                        put("content", JsonPrimitive(expandedText))
                                    } else {
                                        put(
                                            "content",
                                            buildJsonArray {
                                                if (expandedText.isNotEmpty()) {
                                                    add(
                                                        buildJsonObject {
                                                            put("type", JsonPrimitive("text"))
                                                            put("text", JsonPrimitive(expandedText))
                                                        },
                                                    )
                                                }
                                                for (img in imageAttachments) {
                                                    encodeImageBase64(img).let { (mime, b64) ->
                                                        add(
                                                            buildJsonObject {
                                                                put("type", JsonPrimitive("image_url"))
                                                                put(
                                                                    "image_url",
                                                                    buildJsonObject {
                                                                        put("url", JsonPrimitive("data:$mime;base64,$b64"))
                                                                    },
                                                                )
                                                            },
                                                        )
                                                    }
                                                }
                                            },
                                        )
                                    }
                                },
                            )

                            MessageRole.ASSISTANT -> add(
                                buildJsonObject {
                                    put("role", JsonPrimitive("assistant"))
                                    put("content", JsonPrimitive(msg.content))
                                    if (msg.thoughts.isNotEmpty()) {
                                        put("reasoning_content", JsonPrimitive(msg.thoughts.joinToString("\n") { it.text }))
                                    }
                                    if (msg.toolCalls.isNotEmpty()) {
                                        put(
                                            "tool_calls",
                                            buildJsonArray {
                                                for (call in msg.toolCalls) {
                                                    add(
                                                        buildJsonObject {
                                                            put("id", JsonPrimitive(call.providerId?.ifBlank { call.id } ?: call.id))
                                                            put("type", JsonPrimitive("function"))
                                                            put(
                                                                "function",
                                                                buildJsonObject {
                                                                    put("name", JsonPrimitive(call.name))
                                                                    put("arguments", JsonPrimitive(call.argumentsJson))
                                                                },
                                                            )
                                                        },
                                                    )
                                                }
                                            },
                                        )
                                    }
                                },
                            )

                            MessageRole.TOOL -> add(
                                buildJsonObject {
                                    put("role", JsonPrimitive("tool"))
                                    put("tool_call_id", JsonPrimitive(msg.toolCallId.orEmpty()))
                                    put("content", JsonPrimitive(msg.content))
                                },
                            )

                            else -> Unit
                        }
                    }
                },
            )

            if (request.tools.isNotEmpty()) {
                put(
                    "tools",
                    buildJsonArray {
                        for (tool in request.tools) {
                            add(
                                buildJsonObject {
                                    put("type", JsonPrimitive("function"))
                                    put(
                                        "function",
                                        buildJsonObject {
                                            put("name", JsonPrimitive(tool.name))
                                            put("description", JsonPrimitive(tool.description))
                                            put("parameters", tool.parametersSchema)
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

    private suspend fun streamOpenAiCompatible(
        request: LlmChatRequest,
        onDraft: (StreamDraft) -> Unit,
    ): LlmChatResult {
        val base = normalizeOpenAiBaseUrl(request.preset.baseUrl)
        val url = "$base/chat/completions"
        val bodyJson = buildOpenAiCompatibleBody(request).toString()
        val reqBuilder = Request.Builder()
            .url(url)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "text/event-stream")
        if (request.preset.apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${request.preset.apiKey.trim()}")
        }

        val startMs = System.currentTimeMillis()
        val textBuf = StringBuilder()
        val thoughtBuf = StringBuilder()
        val toolAccum = LinkedHashMap<Int, MutableToolCall>()
        var usage: TokenUsage? = null
        var finishReason: String? = null

        return executeSse(
            request = request,
            httpRequest = reqBuilder.build(),
            url = url,
            requestBody = bodyJson,
            startMs = startMs,
        ) { sseEvent ->
            if (sseEvent.data == "[DONE]") return@executeSse
            val chunk = runCatching { AgentJson.parseToJsonElement(sseEvent.data).jsonObject }.getOrNull()
                ?: return@executeSse

            chunk["usage"]?.jsonObject?.let { u ->
                val prompt = u["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: 0
                val completion = u["completion_tokens"]?.jsonPrimitive?.intOrNull ?: 0
                val cached = u["prompt_tokens_details"]?.jsonObject?.get("cached_tokens")?.jsonPrimitive?.intOrNull
                    ?: u["prompt_cache_hit_tokens"]?.jsonPrimitive?.intOrNull
                    ?: 0
                val reasoning = u["completion_tokens_details"]?.jsonObject?.get("reasoning_tokens")?.jsonPrimitive?.intOrNull ?: 0
                usage = TokenUsage(prompt, completion, cached, reasoning)
            }

            val choice = chunk["choices"]?.jsonArray?.firstOrNull()?.jsonObject ?: return@executeSse
            choice["finish_reason"]?.jsonPrimitive?.contentOrNull?.let { finishReason = it }
            val delta = choice["delta"]?.jsonObject ?: return@executeSse

            val contentDelta = delta["content"]?.jsonPrimitive?.contentOrNull
            if (!contentDelta.isNullOrEmpty()) textBuf.append(contentDelta)

            val reasoningDelta = delta["reasoning_content"]?.jsonPrimitive?.contentOrNull
                ?: delta["reasoning"]?.jsonPrimitive?.contentOrNull
            if (!reasoningDelta.isNullOrEmpty()) thoughtBuf.append(reasoningDelta)

            delta["tool_calls"]?.jsonArray?.forEach { tcElem ->
                val tcObj = tcElem.jsonObject
                val idx = tcObj["index"]?.jsonPrimitive?.intOrNull ?: toolAccum.size
                val acc = toolAccum.getOrPut(idx) { MutableToolCall(id = "call_$idx") }
                tcObj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let {
                    acc.id = it
                    acc.providerId = it
                }
                val fn = tcObj["function"]?.jsonObject
                fn?.get("name")?.jsonPrimitive?.contentOrNull?.let { acc.name += it }
                fn?.get("arguments")?.jsonPrimitive?.contentOrNull?.let { acc.args.append(it) }
            }

            onDraft(
                StreamDraft(
                    text = textBuf.toString(),
                    thoughts = thoughtBuf.toString().takeIf { it.isNotBlank() }?.let { listOf(ThoughtBlock("思考", it)) }.orEmpty(),
                    provisionalToolCalls = toolAccum.values.filter { it.name.isNotBlank() }.map { it.toToolCall() },
                ),
            )
        }.let { outcome ->
            val completionState = when (finishReason) {
                "length" -> CompletionState.TRUNCATED
                "stop", "tool_calls" -> CompletionState.COMPLETE
                else -> CompletionState.INCOMPLETE
            }
            LlmChatResult(
                text = textBuf.toString(),
                thoughts = thoughtBuf.toString().takeIf { it.isNotBlank() }?.let { listOf(ThoughtBlock("思考", it)) }.orEmpty(),
                toolCalls = toolAccum.values.filter { it.name.isNotBlank() }.map { it.toToolCall() },
                usage = usage,
                finishReason = finishReason,
                completionState = completionState,
                requestLog = outcome.toLog(usage, textBuf.toString()),
            )
        }
    }

    // -------------------------------------------------------------------------
    // 2. OpenAI Responses (/responses)
    // -------------------------------------------------------------------------

    internal fun buildOpenAiResponsesBody(request: LlmChatRequest): JsonObject {
        val projected = HistoryProjector.projectForModel(request.messages)
        return buildJsonObject {
            put("model", JsonPrimitive(request.preset.model))
            put("stream", JsonPrimitive(true))
            if (request.systemPrompt.isNotBlank()) {
                put("instructions", JsonPrimitive(request.systemPrompt))
            }
            if (request.preset.maxOutputTokens > 0) {
                put("max_output_tokens", JsonPrimitive(request.preset.maxOutputTokens))
            }
            if (request.preset.supportsReasoning && request.reasoningLevel != ReasoningLevel.AUTO && request.reasoningLevel != ReasoningLevel.OFF) {
                val effort = when (request.reasoningLevel) {
                    ReasoningLevel.LOW -> "low"
                    ReasoningLevel.MEDIUM -> "medium"
                    ReasoningLevel.HIGH -> "high"
                    ReasoningLevel.XHIGH -> "xhigh"
                    ReasoningLevel.OFF, ReasoningLevel.AUTO -> "medium"
                }
                put("reasoning", buildJsonObject { put("effort", JsonPrimitive(effort)) })
            }
            put(
                "input",
                buildJsonArray {
                    for (msg in projected) {
                        when (msg.role) {
                            MessageRole.USER -> add(
                                buildJsonObject {
                                    put("role", JsonPrimitive("user"))
                                    val expandedText = buildUserTextWithTextAttachments(msg)
                                    val imageAttachments = msg.attachments.filter { it.kind == AttachmentKind.IMAGE }
                                    if (imageAttachments.isEmpty()) {
                                        put("content", JsonPrimitive(expandedText))
                                    } else {
                                        put(
                                            "content",
                                            buildJsonArray {
                                                if (expandedText.isNotEmpty()) {
                                                    add(
                                                        buildJsonObject {
                                                            put("type", JsonPrimitive("input_text"))
                                                            put("text", JsonPrimitive(expandedText))
                                                        },
                                                    )
                                                }
                                                for (img in imageAttachments) {
                                                    encodeImageBase64(img).let { (mime, b64) ->
                                                        add(
                                                            buildJsonObject {
                                                                put("type", JsonPrimitive("input_image"))
                                                                put("image_url", JsonPrimitive("data:$mime;base64,$b64"))
                                                            },
                                                        )
                                                    }
                                                }
                                            },
                                        )
                                    }
                                },
                            )

                            MessageRole.ASSISTANT -> {
                                if (msg.hasVisibleText()) {
                                    add(
                                        buildJsonObject {
                                            put("role", JsonPrimitive("assistant"))
                                            put("content", JsonPrimitive(msg.content))
                                        },
                                    )
                                }
                                for (call in msg.toolCalls) {
                                    add(
                                        buildJsonObject {
                                            put("type", JsonPrimitive("function_call"))
                                            put("call_id", JsonPrimitive(call.providerId?.ifBlank { call.id } ?: call.id))
                                            put("name", JsonPrimitive(call.name))
                                            put("arguments", JsonPrimitive(call.argumentsJson))
                                        },
                                    )
                                }
                            }

                            MessageRole.TOOL -> add(
                                buildJsonObject {
                                    put("type", JsonPrimitive("function_call_output"))
                                    put("call_id", JsonPrimitive(msg.toolCallId.orEmpty()))
                                    put("output", JsonPrimitive(msg.content))
                                },
                            )

                            else -> Unit
                        }
                    }
                },
            )
            if (request.tools.isNotEmpty()) {
                put(
                    "tools",
                    buildJsonArray {
                        for (tool in request.tools) {
                            add(
                                buildJsonObject {
                                    put("type", JsonPrimitive("function"))
                                    put("name", JsonPrimitive(tool.name))
                                    put("description", JsonPrimitive(tool.description))
                                    put("parameters", tool.parametersSchema)
                                },
                            )
                        }
                    },
                )
            }
        }
    }

    private suspend fun streamOpenAiResponses(
        request: LlmChatRequest,
        onDraft: (StreamDraft) -> Unit,
    ): LlmChatResult {
        val base = normalizeOpenAiBaseUrl(request.preset.baseUrl)
        val url = "$base/responses"
        val bodyJson = buildOpenAiResponsesBody(request).toString()
        val reqBuilder = Request.Builder()
            .url(url)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "text/event-stream")
        if (request.preset.apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${request.preset.apiKey.trim()}")
        }

        val startMs = System.currentTimeMillis()
        val textBuf = StringBuilder()
        val thoughtBuf = StringBuilder()
        val toolAccum = LinkedHashMap<String, MutableToolCall>()
        var usage: TokenUsage? = null
        var finishReason: String? = null

        return executeSse(request, reqBuilder.build(), url, bodyJson, startMs) { sseEvent ->
            if (sseEvent.data == "[DONE]") return@executeSse
            val obj = runCatching { AgentJson.parseToJsonElement(sseEvent.data).jsonObject }.getOrNull() ?: return@executeSse
            val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: sseEvent.event.orEmpty()
            when (type) {
                "response.output_text.delta" -> {
                    obj["delta"]?.jsonPrimitive?.contentOrNull?.let { textBuf.append(it) }
                }

                "response.reasoning_summary_text.delta" -> {
                    obj["delta"]?.jsonPrimitive?.contentOrNull?.let { thoughtBuf.append(it) }
                }

                "response.output_item.added" -> {
                    val item = obj["item"]?.jsonObject
                    if (item?.get("type")?.jsonPrimitive?.contentOrNull == "function_call") {
                        val itemId = item["id"]?.jsonPrimitive?.contentOrNull ?: "resp_${toolAccum.size}"
                        val callId = item["call_id"]?.jsonPrimitive?.contentOrNull ?: itemId
                        val name = item["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        toolAccum[itemId] = MutableToolCall(id = callId, providerId = callId, name = name)
                    }
                }

                "response.function_call_arguments.delta" -> {
                    val itemId = obj["item_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val delta = obj["delta"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    toolAccum[itemId]?.args?.append(delta)
                }

                "response.completed", "response.incomplete" -> {
                    val respObj = obj["response"]?.jsonObject
                    finishReason = respObj?.get("status")?.jsonPrimitive?.contentOrNull ?: type
                    respObj?.get("usage")?.jsonObject?.let { u ->
                        val input = u["input_tokens"]?.jsonPrimitive?.intOrNull ?: 0
                        val output = u["output_tokens"]?.jsonPrimitive?.intOrNull ?: 0
                        val cached = u["input_tokens_details"]?.jsonObject?.get("cached_tokens")?.jsonPrimitive?.intOrNull ?: 0
                        val reasoning = u["output_tokens_details"]?.jsonObject?.get("reasoning_tokens")?.jsonPrimitive?.intOrNull ?: 0
                        usage = TokenUsage(input, output, cached, reasoning)
                    }
                }
            }
            onDraft(
                StreamDraft(
                    text = textBuf.toString(),
                    thoughts = thoughtBuf.toString().takeIf { it.isNotBlank() }?.let { listOf(ThoughtBlock("思考", it)) }.orEmpty(),
                    provisionalToolCalls = toolAccum.values.filter { it.name.isNotBlank() }.map { it.toToolCall() },
                ),
            )
        }.let { outcome ->
            val completionState = when (finishReason) {
                "completed" -> CompletionState.COMPLETE
                "incomplete" -> CompletionState.TRUNCATED
                else -> CompletionState.INCOMPLETE
            }
            LlmChatResult(
                text = textBuf.toString(),
                thoughts = thoughtBuf.toString().takeIf { it.isNotBlank() }?.let { listOf(ThoughtBlock("思考", it)) }.orEmpty(),
                toolCalls = toolAccum.values.filter { it.name.isNotBlank() }.map { it.toToolCall() },
                usage = usage,
                finishReason = finishReason,
                completionState = completionState,
                requestLog = outcome.toLog(usage, textBuf.toString()),
            )
        }
    }

    // -------------------------------------------------------------------------
    // 3. Anthropic Messages (/v1/messages)
    // -------------------------------------------------------------------------

    internal fun buildAnthropicBody(request: LlmChatRequest): JsonObject {
        val projected = HistoryProjector.projectForModel(request.messages)
        return buildJsonObject {
            put("model", JsonPrimitive(request.preset.model))
            put("stream", JsonPrimitive(true))
            put("max_tokens", JsonPrimitive(request.preset.maxOutputTokens.coerceAtLeast(1024)))
            if (request.systemPrompt.isNotBlank()) {
                put("system", JsonPrimitive(request.systemPrompt))
            }
            if (request.preset.supportsReasoning && request.reasoningLevel.isEnabled && request.reasoningLevel != ReasoningLevel.AUTO) {
                val budget = when (request.reasoningLevel) {
                    ReasoningLevel.LOW -> 2_048
                    ReasoningLevel.MEDIUM -> 6_144
                    ReasoningLevel.HIGH -> 12_288
                    ReasoningLevel.XHIGH -> 24_576
                    else -> 4_096
                }
                put(
                    "thinking",
                    buildJsonObject {
                        put("type", JsonPrimitive("enabled"))
                        put("budget_tokens", JsonPrimitive(budget))
                    },
                )
            }
            put(
                "messages",
                buildJsonArray {
                    var i = 0
                    while (i < projected.size) {
                        val msg = projected[i]
                        when (msg.role) {
                            MessageRole.USER -> {
                                add(
                                    buildJsonObject {
                                        put("role", JsonPrimitive("user"))
                                        val expandedText = buildUserTextWithTextAttachments(msg)
                                        val imageAttachments = msg.attachments.filter { it.kind == AttachmentKind.IMAGE }
                                        if (imageAttachments.isEmpty()) {
                                            put("content", JsonPrimitive(expandedText))
                                        } else {
                                            put(
                                                "content",
                                                buildJsonArray {
                                                    for (img in imageAttachments) {
                                                        encodeImageBase64(img).let { (mime, b64) ->
                                                            add(
                                                                buildJsonObject {
                                                                    put("type", JsonPrimitive("image"))
                                                                    put(
                                                                        "source",
                                                                        buildJsonObject {
                                                                            put("type", JsonPrimitive("base64"))
                                                                            put("media_type", JsonPrimitive(mime))
                                                                            put("data", JsonPrimitive(b64))
                                                                        },
                                                                    )
                                                                },
                                                            )
                                                        }
                                                    }
                                                    if (expandedText.isNotEmpty()) {
                                                        add(
                                                            buildJsonObject {
                                                                put("type", JsonPrimitive("text"))
                                                                put("text", JsonPrimitive(expandedText))
                                                            },
                                                        )
                                                    }
                                                },
                                            )
                                        }
                                    },
                                )
                                i++
                            }

                            MessageRole.ASSISTANT -> {
                                val rawBlocks = msg.providerPayloadJson?.let { raw ->
                                    runCatching { AgentJson.parseToJsonElement(raw).jsonObject["anthropicContent"]?.jsonArray }.getOrNull()
                                }
                                if (rawBlocks != null && rawBlocks.isNotEmpty()) {
                                    add(
                                        buildJsonObject {
                                            put("role", JsonPrimitive("assistant"))
                                            put("content", rawBlocks)
                                        },
                                    )
                                } else {
                                    add(
                                        buildJsonObject {
                                            put("role", JsonPrimitive("assistant"))
                                            put(
                                                "content",
                                                buildJsonArray {
                                                    if (msg.hasVisibleText()) {
                                                        add(
                                                            buildJsonObject {
                                                                put("type", JsonPrimitive("text"))
                                                                put("text", JsonPrimitive(msg.content))
                                                            },
                                                        )
                                                    }
                                                    for (call in msg.toolCalls) {
                                                        val inputObj = runCatching {
                                                            AgentJson.parseToJsonElement(call.argumentsJson)
                                                        }.getOrElse { buildJsonObject {} }
                                                        add(
                                                            buildJsonObject {
                                                                put("type", JsonPrimitive("tool_use"))
                                                                put("id", JsonPrimitive(call.providerId?.ifBlank { call.id } ?: call.id))
                                                                put("name", JsonPrimitive(call.name))
                                                                put("input", inputObj)
                                                            },
                                                        )
                                                    }
                                                },
                                            )
                                        },
                                    )
                                }
                                i++
                            }

                            MessageRole.TOOL -> {
                                val toolResults = buildJsonArray {
                                    while (i < projected.size && projected[i].role == MessageRole.TOOL) {
                                        val t = projected[i]
                                        add(
                                            buildJsonObject {
                                                put("type", JsonPrimitive("tool_result"))
                                                put("tool_use_id", JsonPrimitive(t.toolCallId.orEmpty()))
                                                put("content", JsonPrimitive(t.content))
                                            },
                                        )
                                        i++
                                    }
                                }
                                add(
                                    buildJsonObject {
                                        put("role", JsonPrimitive("user"))
                                        put("content", toolResults)
                                    },
                                )
                            }

                            else -> i++
                        }
                    }
                },
            )
            if (request.tools.isNotEmpty()) {
                put(
                    "tools",
                    buildJsonArray {
                        for (tool in request.tools) {
                            add(
                                buildJsonObject {
                                    put("name", JsonPrimitive(tool.name))
                                    put("description", JsonPrimitive(tool.description))
                                    put("input_schema", tool.parametersSchema)
                                },
                            )
                        }
                    },
                )
            }
        }
    }

    private suspend fun streamAnthropic(
        request: LlmChatRequest,
        onDraft: (StreamDraft) -> Unit,
    ): LlmChatResult {
        val base = normalizeBaseUrl(request.preset.baseUrl, ProviderType.ANTHROPIC.defaultBaseUrl)
        val url = if (base.endsWith("/v1")) "$base/messages" else "$base/v1/messages"
        val bodyJson = buildAnthropicBody(request).toString()
        val reqBuilder = Request.Builder()
            .url(url)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .header("anthropic-version", "2023-06-01")
            .header("Accept", "text/event-stream")
        if (request.preset.apiKey.isNotBlank()) {
            reqBuilder.header("x-api-key", request.preset.apiKey.trim())
        }

        val startMs = System.currentTimeMillis()
        val textBuf = StringBuilder()
        val thoughtBuf = StringBuilder()
        val blocks = LinkedHashMap<Int, AnthropicBlockState>()
        var inputTokens = 0
        var outputTokens = 0
        var cachedTokens = 0
        var stopReason: String? = null

        return executeSse(request, reqBuilder.build(), url, bodyJson, startMs) { sseEvent ->
            val obj = runCatching { AgentJson.parseToJsonElement(sseEvent.data).jsonObject }.getOrNull() ?: return@executeSse
            val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: sseEvent.event.orEmpty()
            when (type) {
                "message_start" -> {
                    val u = obj["message"]?.jsonObject?.get("usage")?.jsonObject
                    inputTokens = u?.get("input_tokens")?.jsonPrimitive?.intOrNull ?: inputTokens
                    cachedTokens = u?.get("cache_read_input_tokens")?.jsonPrimitive?.intOrNull ?: cachedTokens
                }

                "content_block_start" -> {
                    val idx = obj["index"]?.jsonPrimitive?.intOrNull ?: blocks.size
                    val block = obj["content_block"]?.jsonObject ?: return@executeSse
                    val bType = block["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    blocks[idx] = AnthropicBlockState(
                        type = bType,
                        id = block["id"]?.jsonPrimitive?.contentOrNull,
                        name = block["name"]?.jsonPrimitive?.contentOrNull,
                    )
                }

                "content_block_delta" -> {
                    val idx = obj["index"]?.jsonPrimitive?.intOrNull ?: return@executeSse
                    val delta = obj["delta"]?.jsonObject ?: return@executeSse
                    val state = blocks[idx] ?: return@executeSse
                    when (delta["type"]?.jsonPrimitive?.contentOrNull) {
                        "text_delta" -> {
                            val t = delta["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            state.text.append(t)
                            textBuf.append(t)
                        }

                        "thinking_delta" -> {
                            val t = delta["thinking"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            state.text.append(t)
                            thoughtBuf.append(t)
                        }

                        "signature_delta" -> {
                            state.signature.append(delta["signature"]?.jsonPrimitive?.contentOrNull.orEmpty())
                        }

                        "input_json_delta" -> {
                            state.jsonBuf.append(delta["partial_json"]?.jsonPrimitive?.contentOrNull.orEmpty())
                        }
                    }
                }

                "message_delta" -> {
                    obj["delta"]?.jsonObject?.get("stop_reason")?.jsonPrimitive?.contentOrNull?.let { stopReason = it }
                    obj["usage"]?.jsonObject?.get("output_tokens")?.jsonPrimitive?.intOrNull?.let { outputTokens = it }
                }
            }

            val draftCalls = blocks.values.filter { it.type == "tool_use" && !it.name.isNullOrBlank() }.mapIndexed { i, b ->
                val id = b.id?.ifBlank { "claude_tool_$i" } ?: "claude_tool_$i"
                ToolCall(id = id, name = b.name.orEmpty(), argumentsJson = b.jsonBuf.toString().ifBlank { "{}" }, providerId = id)
            }
            onDraft(
                StreamDraft(
                    text = textBuf.toString(),
                    thoughts = thoughtBuf.toString().takeIf { it.isNotBlank() }?.let { listOf(ThoughtBlock("思考", it)) }.orEmpty(),
                    provisionalToolCalls = draftCalls,
                ),
            )
        }.let { outcome ->
            val usage = if (inputTokens > 0 || outputTokens > 0) TokenUsage(inputTokens, outputTokens, cachedTokens) else null
            val nativeBlocks = buildJsonArray {
                for (b in blocks.values) {
                    when (b.type) {
                        "thinking" -> add(
                            buildJsonObject {
                                put("type", JsonPrimitive("thinking"))
                                put("thinking", JsonPrimitive(b.text.toString()))
                                if (b.signature.isNotEmpty()) put("signature", JsonPrimitive(b.signature.toString()))
                            },
                        )

                        "text" -> add(
                            buildJsonObject {
                                put("type", JsonPrimitive("text"))
                                put("text", JsonPrimitive(b.text.toString()))
                            },
                        )

                        "tool_use" -> {
                            val inputElem = runCatching {
                                AgentJson.parseToJsonElement(b.jsonBuf.toString().ifBlank { "{}" })
                            }.getOrElse { buildJsonObject {} }
                            add(
                                buildJsonObject {
                                    put("type", JsonPrimitive("tool_use"))
                                    put("id", JsonPrimitive(b.id.orEmpty()))
                                    put("name", JsonPrimitive(b.name.orEmpty()))
                                    put("input", inputElem)
                                },
                            )
                        }
                    }
                }
            }
            val payloadJson = buildJsonObject { put("anthropicContent", nativeBlocks) }.toString()
            val finalCalls = blocks.values.filter { it.type == "tool_use" && !it.name.isNullOrBlank() }.mapIndexed { i, b ->
                val id = b.id?.ifBlank { "claude_tool_$i" } ?: "claude_tool_$i"
                ToolCall(id = id, name = b.name.orEmpty(), argumentsJson = b.jsonBuf.toString().ifBlank { "{}" }, providerId = id)
            }
            val completionState = when (stopReason) {
                "end_turn", "tool_use" -> CompletionState.COMPLETE
                "max_tokens" -> CompletionState.TRUNCATED
                else -> CompletionState.INCOMPLETE
            }
            LlmChatResult(
                text = textBuf.toString(),
                thoughts = thoughtBuf.toString().takeIf { it.isNotBlank() }?.let { listOf(ThoughtBlock("思考", it)) }.orEmpty(),
                toolCalls = finalCalls,
                providerPayloadJson = payloadJson,
                usage = usage,
                finishReason = stopReason,
                completionState = completionState,
                requestLog = outcome.toLog(usage, textBuf.toString()),
            )
        }
    }

    // -------------------------------------------------------------------------
    // 4. Google Gemini / Vertex Relay (streamGenerateContent?alt=sse)
    // -------------------------------------------------------------------------

    internal fun buildGoogleBody(request: LlmChatRequest): JsonObject {
        val projected = HistoryProjector.projectForModel(request.messages)
        return buildJsonObject {
            if (request.systemPrompt.isNotBlank()) {
                put(
                    "systemInstruction",
                    buildJsonObject {
                        put("parts", buildJsonArray { add(buildJsonObject { put("text", JsonPrimitive(request.systemPrompt)) }) })
                    },
                )
            }
            put(
                "generationConfig",
                buildJsonObject {
                    if (request.preset.maxOutputTokens > 0) {
                        put("maxOutputTokens", JsonPrimitive(request.preset.maxOutputTokens))
                    }
                    request.preset.temperature?.let { put("temperature", JsonPrimitive(it)) }
                    if (request.preset.supportsReasoning && request.reasoningLevel != ReasoningLevel.AUTO) {
                        val isGemini25 = request.preset.model.contains("2.5", ignoreCase = true)
                        put(
                            "thinkingConfig",
                            buildJsonObject {
                                put("includeThoughts", JsonPrimitive(request.reasoningLevel.isEnabled))
                                if (isGemini25) {
                                    val budget = when (request.reasoningLevel) {
                                        ReasoningLevel.OFF -> 0
                                        ReasoningLevel.LOW -> 2_048
                                        ReasoningLevel.MEDIUM -> 8_192
                                        ReasoningLevel.HIGH -> 16_384
                                        ReasoningLevel.XHIGH -> 24_576
                                        ReasoningLevel.AUTO -> -1
                                    }
                                    put("thinkingBudget", JsonPrimitive(budget))
                                } else if (request.reasoningLevel.isEnabled) {
                                    put("thinkingLevel", JsonPrimitive(request.reasoningLevel.name))
                                }
                            },
                        )
                    }
                },
            )
            put(
                "contents",
                buildJsonArray {
                    var i = 0
                    while (i < projected.size) {
                        val msg = projected[i]
                        when (msg.role) {
                            MessageRole.USER -> {
                                add(
                                    buildJsonObject {
                                        put("role", JsonPrimitive("user"))
                                        val expandedText = buildUserTextWithTextAttachments(msg)
                                        val imageAttachments = msg.attachments.filter { it.kind == AttachmentKind.IMAGE }
                                        put(
                                            "parts",
                                            buildJsonArray {
                                                if (expandedText.isNotEmpty() || imageAttachments.isEmpty()) {
                                                    add(buildJsonObject { put("text", JsonPrimitive(expandedText)) })
                                                }
                                                for (img in imageAttachments) {
                                                    encodeImageBase64(img).let { (mime, b64) ->
                                                        add(
                                                            buildJsonObject {
                                                                put(
                                                                    "inlineData",
                                                                    buildJsonObject {
                                                                        put("mimeType", JsonPrimitive(mime))
                                                                        put("data", JsonPrimitive(b64))
                                                                    },
                                                                )
                                                            },
                                                        )
                                                    }
                                                }
                                            },
                                        )
                                    },
                                )
                                i++
                            }

                            MessageRole.ASSISTANT -> {
                                val nativeContent = msg.providerPayloadJson?.let { raw ->
                                    runCatching { AgentJson.parseToJsonElement(raw).jsonObject["googleContent"]?.jsonObject }.getOrNull()
                                }
                                if (nativeContent != null) {
                                    add(nativeContent)
                                } else {
                                    add(
                                        buildJsonObject {
                                            put("role", JsonPrimitive("model"))
                                            put(
                                                "parts",
                                                buildJsonArray {
                                                    if (msg.hasVisibleText()) {
                                                        add(buildJsonObject { put("text", JsonPrimitive(msg.content)) })
                                                    }
                                                    for (call in msg.toolCalls) {
                                                        val argsObj = runCatching {
                                                            AgentJson.parseToJsonElement(call.argumentsJson)
                                                        }.getOrElse { buildJsonObject {} }
                                                        add(
                                                            buildJsonObject {
                                                                put(
                                                                    "functionCall",
                                                                    buildJsonObject {
                                                                        put("name", JsonPrimitive(call.name))
                                                                        put("args", argsObj)
                                                                    },
                                                                )
                                                            },
                                                        )
                                                    }
                                                },
                                            )
                                        },
                                    )
                                }
                                i++
                            }

                            MessageRole.TOOL -> {
                                val respParts = buildJsonArray {
                                    while (i < projected.size && projected[i].role == MessageRole.TOOL) {
                                        val t = projected[i]
                                        val parsed = runCatching { AgentJson.parseToJsonElement(t.content) }.getOrNull()
                                        val respObj = if (parsed is JsonObject) parsed else buildJsonObject { put("result", JsonPrimitive(t.content)) }
                                        add(
                                            buildJsonObject {
                                                put(
                                                    "functionResponse",
                                                    buildJsonObject {
                                                        put("name", JsonPrimitive(t.toolName.orEmpty()))
                                                        put("response", respObj)
                                                    },
                                                )
                                            },
                                        )
                                        i++
                                    }
                                }
                                add(
                                    buildJsonObject {
                                        put("role", JsonPrimitive("user"))
                                        put("parts", respParts)
                                    },
                                )
                            }

                            else -> i++
                        }
                    }
                },
            )
            if (request.tools.isNotEmpty()) {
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
                                                    put("parameters", tool.parametersSchema)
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

    private suspend fun streamGoogle(
        request: LlmChatRequest,
        onDraft: (StreamDraft) -> Unit,
    ): LlmChatResult {
        val base = normalizeBaseUrl(request.preset.baseUrl, ProviderType.GOOGLE.defaultBaseUrl)
        val prefix = if (Regex("""/v\d+(beta)?$""").containsMatchIn(base)) base else "$base/v1beta"
        val url = "$prefix/models/${request.preset.model}:streamGenerateContent?alt=sse"
        val bodyJson = buildGoogleBody(request).toString()
        val reqBuilder = Request.Builder()
            .url(url)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "text/event-stream")
        if (request.preset.apiKey.isNotBlank()) {
            reqBuilder.header("x-goog-api-key", request.preset.apiKey.trim())
        }

        val startMs = System.currentTimeMillis()
        val textBuf = StringBuilder()
        val thoughtBuf = StringBuilder()
        val collectedParts = ArrayList<JsonElement>()
        val toolCalls = ArrayList<ToolCall>()
        var usage: TokenUsage? = null
        var finishReason: String? = null

        return executeSse(request, reqBuilder.build(), url, bodyJson, startMs) { sseEvent ->
            val obj = runCatching { AgentJson.parseToJsonElement(sseEvent.data).jsonObject }.getOrNull() ?: return@executeSse
            obj["usageMetadata"]?.jsonObject?.let { u ->
                val prompt = u["promptTokenCount"]?.jsonPrimitive?.intOrNull ?: 0
                val completion = u["candidatesTokenCount"]?.jsonPrimitive?.intOrNull ?: 0
                val cached = u["cachedContentTokenCount"]?.jsonPrimitive?.intOrNull ?: 0
                val reasoning = u["thoughtsTokenCount"]?.jsonPrimitive?.intOrNull ?: 0
                usage = TokenUsage(prompt, completion, cached, reasoning)
            }
            val candidate = obj["candidates"]?.jsonArray?.firstOrNull()?.jsonObject ?: return@executeSse
            candidate["finishReason"]?.jsonPrimitive?.contentOrNull?.let { finishReason = it }
            val parts = candidate["content"]?.jsonObject?.get("parts")?.jsonArray ?: return@executeSse
            for (partElem in parts) {
                collectedParts.add(partElem)
                val partObj = partElem.jsonObject
                val isThought = partObj["thought"]?.jsonPrimitive?.contentOrNull == "true"
                val text = partObj["text"]?.jsonPrimitive?.contentOrNull
                if (!text.isNullOrEmpty()) {
                    if (isThought) thoughtBuf.append(text) else textBuf.append(text)
                }
                val fn = partObj["functionCall"]?.jsonObject
                if (fn != null) {
                    val name = fn["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val args = fn["args"]?.toString() ?: "{}"
                    val providerId = fn["id"]?.jsonPrimitive?.contentOrNull
                    val id = providerId?.ifBlank { null } ?: "gemini_call_${toolCalls.size + 1}"
                    toolCalls.add(ToolCall(id = id, name = name, argumentsJson = args, providerId = providerId))
                }
            }
            onDraft(
                StreamDraft(
                    text = textBuf.toString(),
                    thoughts = thoughtBuf.toString().takeIf { it.isNotBlank() }?.let { listOf(ThoughtBlock("思考", it)) }.orEmpty(),
                    provisionalToolCalls = toolCalls.toList(),
                ),
            )
        }.let { outcome ->
            val nativeContent = buildJsonObject {
                put(
                    "googleContent",
                    buildJsonObject {
                        put("role", JsonPrimitive("model"))
                        put("parts", JsonArray(collectedParts))
                    },
                )
            }.toString()
            val completionState = when (finishReason) {
                "STOP" -> CompletionState.COMPLETE
                "MAX_TOKENS" -> CompletionState.TRUNCATED
                else -> CompletionState.INCOMPLETE
            }
            LlmChatResult(
                text = textBuf.toString(),
                thoughts = thoughtBuf.toString().takeIf { it.isNotBlank() }?.let { listOf(ThoughtBlock("思考", it)) }.orEmpty(),
                toolCalls = toolCalls,
                providerPayloadJson = nativeContent,
                usage = usage,
                finishReason = finishReason,
                completionState = completionState,
                requestLog = outcome.toLog(usage, textBuf.toString()),
            )
        }
    }

    // -------------------------------------------------------------------------
    // Shared HTTP + SSE Execution Helper
    // -------------------------------------------------------------------------

    private data class SseOutcome(
        val request: LlmChatRequest,
        val url: String,
        val statusCode: Int,
        val durationMs: Long,
        val requestBody: String,
    ) {
        fun toLog(usage: TokenUsage?, responseText: String): RequestLogEntry = RequestLogEntry(
            conversationId = request.conversationId,
            provider = request.preset.provider,
            model = request.preset.model,
            url = RequestRedactor.redactUrl(url),
            statusCode = statusCode,
            durationMs = durationMs,
            usage = usage,
            requestBodyPreview = RequestRedactor.redact(requestBody),
            responsePreview = RequestRedactor.redact(responseText),
        )
    }

    private suspend fun executeSse(
        request: LlmChatRequest,
        httpRequest: Request,
        url: String,
        requestBody: String,
        startMs: Long,
        onEvent: suspend (SseParser.SseEvent) -> Unit,
    ): SseOutcome {
        val call = httpClient.newCall(httpRequest)
        try {
            call.execute().use { response ->
                val status = response.code
                if (!response.isSuccessful) {
                    val errText = response.body.string()
                    val log = RequestLogEntry(
                        conversationId = request.conversationId,
                        provider = request.preset.provider,
                        model = request.preset.model,
                        url = RequestRedactor.redactUrl(url),
                        statusCode = status,
                        durationMs = System.currentTimeMillis() - startMs,
                        requestBodyPreview = RequestRedactor.redact(requestBody),
                        responsePreview = RequestRedactor.redact(errText),
                        errorMessage = "HTTP $status: ${errText.take(300)}",
                    )
                    throw ProviderRequestException("请求失败 (HTTP $status): ${errText.take(240)}", log)
                }
                val body = response.body
                body.charStream().buffered().use { reader ->
                    SseParser.parse(reader, onEvent)
                }
                return SseOutcome(
                    request = request,
                    url = url,
                    statusCode = status,
                    durationMs = System.currentTimeMillis() - startMs,
                    requestBody = requestBody,
                )
            }
        } catch (e: ProviderRequestException) {
            throw e
        } catch (e: Throwable) {
            call.cancel()
            throw e
        }
    }

    private fun buildUserTextWithTextAttachments(msg: AgentMessage): String {
        val textDocs = msg.attachments.filter { it.kind == AttachmentKind.TEXT_DOCUMENT }
        val binaries = msg.attachments.filter { it.kind == AttachmentKind.BINARY }
        if (textDocs.isEmpty() && binaries.isEmpty()) return msg.content
        return buildString {
            if (msg.content.isNotBlank()) {
                append(msg.content.trimEnd())
                append("\n\n")
            }
            for (doc in textDocs) {
                val full = String(readAttachmentBytes(doc), Charsets.UTF_8)
                append("<attachment name=\"").append(doc.name).append("\" mime=\"").append(doc.mimeType).append("\">\n")
                if (full.length > MAX_TEXT_ATTACHMENT_CHARS) {
                    append(full.take(MAX_TEXT_ATTACHMENT_CHARS))
                    append("\n[truncated: showing first $MAX_TEXT_ATTACHMENT_CHARS of ${full.length} characters]")
                } else {
                    append(full)
                }
                append("\n</attachment>\n")
            }
            for (bin in binaries) {
                append("[attachment not readable as text: ").append(bin.name).append(" (").append(bin.mimeType).append(", ")
                    .append(bin.sizeBytes).append(" bytes)]\n")
            }
        }.trim()
    }

    private fun encodeImageBase64(attachment: MessageAttachment): Pair<String, String> =
        attachment.mimeType to java.util.Base64.getEncoder().encodeToString(readAttachmentBytes(attachment))

    private fun readAttachmentBytes(attachment: MessageAttachment): ByteArray {
        val file = java.io.File(attachment.localPath)
        if (!file.isFile) throw IllegalStateException("附件「${attachment.name}」的文件已不存在")
        return file.readBytes()
    }

    private data class MutableToolCall(
        var id: String,
        var providerId: String? = null,
        var name: String = "",
        val args: StringBuilder = StringBuilder(),
    ) {
        fun toToolCall(): ToolCall = ToolCall(
            id = id,
            name = name,
            argumentsJson = args.toString().ifBlank { "{}" },
            providerId = providerId,
        )
    }

    private data class AnthropicBlockState(
        val type: String,
        val id: String? = null,
        val name: String? = null,
        val text: StringBuilder = StringBuilder(),
        val signature: StringBuilder = StringBuilder(),
        val jsonBuf: StringBuilder = StringBuilder(),
    )
}

class ProviderRequestException(
    message: String,
    val requestLog: RequestLogEntry,
) : IOException(message)
