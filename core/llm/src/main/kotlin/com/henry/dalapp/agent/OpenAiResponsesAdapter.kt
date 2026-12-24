package com.henry.dalapp.agent

import com.henry.dalapp.agent.ProviderProtocolRules.ReasoningMode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.TreeMap

/**
 * OpenAI Responses 协议（/responses）。参照小白助手 adapters/openai-responses.js：
 * - 终态 response.output 整体存为 `openAIResponseOutput` 原样回放，包含 reasoning item 与 encrypted_content；
 * - 请求 `include: ["reasoning.encrypted_content"]`，使回放的 reasoning item 携带加密推理，保持多轮推理链；
 * - failed / error / 拒答作为错误抛出，只有 max_output_tokens 原因的 incomplete 才算截断。
 */
internal object OpenAiResponsesAdapter : ProviderAdapter {

    const val PAYLOAD_KEY = "openAIResponseOutput"

    override fun httpRequest(request: LlmChatRequest, body: String): Request =
        Request.Builder()
            .url("${ProviderEndpoints.openAiBase(request.preset.baseUrl)}/responses")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "text/event-stream")
            .providerAuth(request.preset.provider, request.preset.apiKey)
            .build()

    override fun newAccumulator(request: LlmChatRequest): StreamAccumulator = Accumulator()

    override fun buildBody(request: LlmChatRequest): JsonObject {
        val preset = request.preset
        val mode = ProviderProtocolRules.mode(preset, request.reasoningLevel)
        val tools = if (preset.supportsTools) request.tools else emptyList()
        return buildJsonObject {
            put("model", JsonPrimitive(preset.model))
            put("stream", JsonPrimitive(true))
            if (request.systemPrompt.isNotBlank()) put("instructions", JsonPrimitive(request.systemPrompt))
            if (preset.maxOutputTokens > 0) put("max_output_tokens", JsonPrimitive(preset.maxOutputTokens))
            if (!ProviderProtocolRules.omitTemperatureResponses(mode, preset.supportsReasoning)) {
                preset.temperature?.let { put("temperature", JsonPrimitive(it)) }
            }
            when (mode) {
                ReasoningMode.OFF -> put("reasoning", buildJsonObject { put("effort", JsonPrimitive("none")) })
                ReasoningMode.ON -> put(
                    "reasoning",
                    buildJsonObject {
                        put("effort", JsonPrimitive(ProviderProtocolRules.effort(request.reasoningLevel, ProviderProtocolRules.RESPONSES_EFFORTS)))
                        put("summary", JsonPrimitive("auto"))
                    },
                )
                ReasoningMode.INHERIT -> if (preset.supportsReasoning) put("reasoning", buildJsonObject { put("summary", JsonPrimitive("auto")) })
            }
            if (preset.supportsReasoning && mode != ReasoningMode.OFF) {
                put("include", buildJsonArray { add(JsonPrimitive("reasoning.encrypted_content")) })
            }
            put("input", buildInput(request))
            if (tools.isNotEmpty()) {
                put(
                    "tools",
                    buildJsonArray {
                        for (tool in tools) {
                            add(
                                buildJsonObject {
                                    put("type", JsonPrimitive("function"))
                                    put("name", JsonPrimitive(tool.name))
                                    put("description", JsonPrimitive(tool.description))
                                    put("parameters", tool.parametersSchema)
                                    // 否则 Responses 规范化 strict schema 时会把可选字段变成必填。
                                    put("strict", JsonPrimitive(false))
                                },
                            )
                        }
                    },
                )
                put("tool_choice", JsonPrimitive("auto"))
            }
        }
    }

    private fun buildInput(request: LlmChatRequest): JsonArray {
        val projected = HistoryProjector.projectForModel(request.messages)
        val supportsVision = request.preset.supportsVision
        val replay = RequestImages(projected, supportsVision)
        return buildJsonArray {
            projected.forEachIndexed { index, msg ->
                when (msg.role) {
                    MessageRole.USER -> add(
                        buildJsonObject {
                            put("role", JsonPrimitive("user"))
                            val text = replay.userText(index)
                            val images = replay.userImages(index)
                            if (images.isEmpty()) {
                                put("content", JsonPrimitive(text))
                            } else {
                                put(
                                    "content",
                                    buildJsonArray {
                                        if (text.isNotEmpty()) add(inputText(text))
                                        images.forEach { add(inputImage(it.encode())) }
                                    },
                                )
                            }
                        },
                    )

                    MessageRole.ASSISTANT -> {
                        val (assistantText, images) = replay.assistant(index)
                        val output = msg.nativePayload(PAYLOAD_KEY).arr()
                        if (!output.isNullOrEmpty()) {
                            output.forEach { add(it) }
                        }
                        val text = if (output.isNullOrEmpty()) assistantText.rebuilt else assistantText.afterNative
                        if (text.isNotBlank()) {
                            add(buildJsonObject {
                                put("role", JsonPrimitive("assistant"))
                                put("content", JsonPrimitive(text))
                            })
                        }
                        if (output.isNullOrEmpty()) {
                            for (call in msg.toolCalls) {
                                add(
                                    buildJsonObject {
                                        put("type", JsonPrimitive("function_call"))
                                        put("call_id", JsonPrimitive(call.wireId()))
                                        put("name", JsonPrimitive(call.name))
                                        put("arguments", JsonPrimitive(call.argumentsJson))
                                        put("status", JsonPrimitive("completed"))
                                    },
                                )
                            }
                        }
                        if (images.isNotEmpty()) add(buildJsonObject {
                            put("role", JsonPrimitive("user"))
                            put("content", buildJsonArray {
                                add(inputText(ImageReplayPlan.ASSISTANT_IMAGES_HEADER))
                                for ((label, image) in images) {
                                    add(inputText(label))
                                    add(inputImage(image))
                                }
                            })
                        })
                    }

                    MessageRole.TOOL -> {
                        add(
                            buildJsonObject {
                                put("type", JsonPrimitive("function_call_output"))
                                put("call_id", JsonPrimitive(msg.toolCallId.orEmpty()))
                                put("output", JsonPrimitive(msg.content))
                            },
                        )
                        if (projected.getOrNull(index + 1)?.role != MessageRole.TOOL) {
                            var start = index
                            while (start > 0 && projected[start - 1].role == MessageRole.TOOL) start--
                            val images = replay.toolImages(start, index + 1)
                            if (images.isNotEmpty()) {
                                add(
                                    buildJsonObject {
                                        put("role", JsonPrimitive("user"))
                                        put(
                                            "content",
                                            buildJsonArray {
                                                add(inputText(ProviderContent.TOOL_IMAGES_HEADER))
                                                for (image in images) {
                                                    add(inputText(image.text))
                                                    image.encoded?.let { add(inputImage(it)) }
                                                }
                                            },
                                        )
                                    },
                                )
                            }
                        }
                    }

                    MessageRole.NOTICE, MessageRole.CHECKPOINT -> Unit
                }
            }
        }
    }

    private fun inputText(text: String) = buildJsonObject {
        put("type", JsonPrimitive("input_text"))
        put("text", JsonPrimitive(text))
    }

    private fun inputImage(image: ProviderContent.EncodedImage) = buildJsonObject {
        val (mime, b64) = image
        put("type", JsonPrimitive("input_image"))
        put("image_url", JsonPrimitive("data:$mime;base64,$b64"))
    }

    private data class PartKey(val output: Int, val part: Int) : Comparable<PartKey> {
        override fun compareTo(other: PartKey): Int = compareValuesBy(this, other, { it.output }, { it.part })
    }

    private class CallState(var callId: String, var name: String, val args: StringBuilder = StringBuilder())

    internal class Accumulator : StreamAccumulator {
        private val textByPart = TreeMap<PartKey, StringBuilder>()
        private val reasoningByPart = TreeMap<PartKey, StringBuilder>()
        private val summaryByPart = TreeMap<PartKey, StringBuilder>()
        private val callsByOutput = TreeMap<Int, CallState>()
        private var refused = false
        private var terminal: JsonObject? = null

        override fun accept(event: SseParser.SseEvent) {
            val obj = parseJsonObject(event.data) ?: return
            val type = obj["type"].str() ?: event.event.orEmpty()
            val outputIndex = obj["output_index"].int() ?: 0
            when (type) {
                "response.output_text.delta" -> append(textByPart, PartKey(outputIndex, obj["content_index"].int() ?: 0), obj)
                "response.reasoning_text.delta" -> append(reasoningByPart, PartKey(outputIndex, obj["content_index"].int() ?: 0), obj)
                "response.reasoning_summary_text.delta" -> append(summaryByPart, PartKey(outputIndex, obj["summary_index"].int() ?: 0), obj)
                "response.refusal.delta", "response.refusal.done" -> refused = true
                "response.output_item.added", "response.output_item.done" -> {
                    val item = obj["item"].obj() ?: return
                    if (item["type"].str() != "function_call") return
                    val state = callsByOutput.getOrPut(outputIndex) { CallState(callId = "", name = "") }
                    item["call_id"].str()?.takeIf { it.isNotEmpty() }?.let { state.callId = it }
                    item["name"].str()?.takeIf { it.isNotEmpty() }?.let { state.name = it }
                    if (type == "response.output_item.done") {
                        item["arguments"].str()?.let { state.args.setLength(0); state.args.append(it) }
                    }
                }
                "response.function_call_arguments.delta" ->
                    callsByOutput[outputIndex]?.args?.append(obj["delta"].str().orEmpty())
                "response.function_call_arguments.done" -> callsByOutput[outputIndex]?.let { state ->
                    obj["arguments"].str()?.let { state.args.setLength(0); state.args.append(it) }
                }
                "response.completed", "response.incomplete" -> terminal = obj["response"].obj()
                "response.failed" -> {
                    val err = obj["response"].obj()?.get("error").obj()
                    throw streamFailure(err)
                }
                "error" -> throw streamFailure(obj["error"].obj() ?: obj)
            }
        }

        private fun append(map: TreeMap<PartKey, StringBuilder>, key: PartKey, obj: JsonObject) {
            val delta = obj["delta"].str()
            if (!delta.isNullOrEmpty()) map.getOrPut(key) { StringBuilder() }.append(delta)
        }

        private fun text(): String = textByPart.values.joinToString("\n") { it.toString() }.trim()

        private fun thoughts(): List<ThoughtBlock> =
            (reasoningByPart.values.map { ThoughtBlock("推理文本", it.toString().trim()) } +
                summaryByPart.values.map { ThoughtBlock("推理摘要", it.toString().trim()) }).filter { it.text.isNotEmpty() }

        private fun toolCalls(): List<ToolCall> = callsByOutput.entries.filter { it.value.name.isNotBlank() }.map { (index, state) ->
            val id = state.callId.ifEmpty { "response-tool-${index + 1}" }
            ToolCall(id = id, name = state.name, argumentsJson = state.args.toString().ifBlank { "{}" }, providerId = id)
        }

        override fun draft(): StreamDraft = StreamDraft(text = text(), thoughts = thoughts(), provisionalToolCalls = toolCalls())

        override fun finish(): LlmTurn {
            val response = terminal
            val output = response?.get("output").arr()
            val refusedInOutput = output?.any { item ->
                item.obj()?.get("content").arr()?.any { it.obj()?.get("type").str() == "refusal" } == true
            } == true
            val reason = response?.get("incomplete_details").obj()?.get("reason").str() ?: response?.get("status").str()
            val completion = ProviderProtocolRules.completion(ProviderProtocolRules.Protocol.RESPONSES, reason, refused || refusedInOutput)
            val usage = response?.get("usage").obj()?.let(ProviderUsage::responses)
            return LlmTurn(
                text = text(),
                thoughts = thoughts(),
                toolCalls = toolCalls(),
                providerPayloadJson = output?.takeIf { it.isNotEmpty() }?.let { buildJsonObject { put(PAYLOAD_KEY, it) }.toString() },
                usage = usage,
                finishReason = reason,
                completionState = completion,
            )
        }
    }
}
