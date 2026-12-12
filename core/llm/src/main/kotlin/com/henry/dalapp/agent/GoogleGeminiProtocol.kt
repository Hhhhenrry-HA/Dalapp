package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Google Gemini / Vertex 原生协议工具集。
 *
 * 重点保障：
 * 1. 流式 SSE 分片组装与清洗：合并连续 text/thought 分片，去除空终结符，
 *    将孤立 thoughtSignature 附着到关联的 functionCall / thought / text part，
 *    确保回放给 Gemini 的每个 Part 都拥有合法的 protobuf `data` oneof 字段，
 *    避免 `required oneof field 'data' must have one initialized field` (HTTP 400)。
 * 2. functionCall.id / functionResponse.id 严格对齐（原响应有 id 才回传，不编造）。
 * 3. 跨模型工具历史缺少 thoughtSignature 时，按 Google 文档注入 `skip_thought_signature_validator`。
 * 4. 工具返回 JSON 含 `$ref` 键时包裹为 `{ "output": ... }`，防止被误解析为多模态引用。
 * 5. 工具参数 JSON Schema 清洗（移除 Gemini 不支持的 `$schema` / `additionalProperties` 等）。
 */
object GoogleGeminiProtocol {
    const val SYNTHETIC_HISTORY_SIGNATURE: String = "skip_thought_signature_validator"

    private val DATA_ONEOF_KEYS = setOf(
        "text",
        "inlineData",
        "functionCall",
        "functionResponse",
        "fileData",
        "executableCode",
        "codeExecutionResult",
    )

    private val SAFETY_CATEGORIES = listOf(
        "HARM_CATEGORY_HARASSMENT",
        "HARM_CATEGORY_HATE_SPEECH",
        "HARM_CATEGORY_SEXUALLY_EXPLICIT",
        "HARM_CATEGORY_DANGEROUS_CONTENT",
        "HARM_CATEGORY_CIVIC_INTEGRITY",
    )

    fun buildSafetySettingsOff(): JsonArray = buildJsonArray {
        for (cat in SAFETY_CATEGORIES) {
            add(
                buildJsonObject {
                    put("category", JsonPrimitive(cat))
                    put("threshold", JsonPrimitive("OFF"))
                },
            )
        }
    }

    /** 判断单个 part JSON 是否初始化了合法的 protobuf `data` oneof 字段。 */
    fun hasInitializedDataField(part: JsonObject): Boolean =
        DATA_ONEOF_KEYS.any { key -> part.containsKey(key) && part[key] != null }

    /** 空流终结符（无签名、无函数调用、仅 text == "" 且可选 thought）。 */
    fun isEmptyTextTerminator(part: JsonObject): Boolean {
        val text = part["text"]?.jsonPrimitive?.contentOrNull
        if (text != "") return false
        return part.keys.all { it == "text" || it == "thought" }
    }

    /**
     * 清洗并合并流式或历史 `parts` 数组，确保用于下一轮回放时：
     * - 合并连续同类 text / thought 文本块，不产生碎片；
     * - 保留所有 thoughtSignature（孤立签名优先合并到关联的 functionCall 或前置/后置有效 part，
     *   若彻底孤立则补 `text: ""` 初始化 `data` oneof，绝不丢弃签名也不发非法裸对象）；
     * - 过滤掉没有任何 data 且没有签名的空壳对象（如 `{"thought": true}` 或 `{}`）。
     */
    fun sanitizeReplayParts(rawParts: List<JsonElement>): JsonArray {
        val result = ArrayList<JsonObject>()
        var pendingSignature: String? = null

        fun attachSignatureTo(part: JsonObject, sig: String): JsonObject {
            if (part["thoughtSignature"]?.jsonPrimitive?.contentOrNull?.isNotBlank() == true) {
                return part
            }
            return buildJsonObject {
                part.forEach { (k, v) -> put(k, v) }
                put("thoughtSignature", JsonPrimitive(sig))
            }
        }

        for (elem in rawParts) {
            val part = runCatching { elem.jsonObject }.getOrNull() ?: continue
            if (isEmptyTextTerminator(part)) continue

            val sig = part["thoughtSignature"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

            if (!hasInitializedDataField(part)) {
                // 没有任何 data oneof 字段：若带签名，先挂到前一个未签名的 part，或暂存给下一个 part
                if (sig != null) {
                    val lastIdx = result.lastIndex
                    if (lastIdx >= 0 && result[lastIdx]["thoughtSignature"] == null) {
                        result[lastIdx] = attachSignatureTo(result[lastIdx], sig)
                    } else {
                        pendingSignature = sig
                    }
                }
                continue
            }

            // 当前 part 有合法 data 字段；如果有暂存签名，优先附着到当前 part
            val withSig = if (pendingSignature != null && sig == null) {
                val attached = attachSignatureTo(part, pendingSignature)
                pendingSignature = null
                attached
            } else {
                part
            }

            // 若是纯 text / thought 块，尝试与前一个同类块合并（避免几百个碎片）
            val isPureTextBlock = withSig.containsKey("text") &&
                withSig.keys.all { it == "text" || it == "thought" || it == "thoughtSignature" }
            if (isPureTextBlock && result.isNotEmpty()) {
                val prev = result.last()
                val prevIsPureText = prev.containsKey("text") &&
                    prev.keys.all { it == "text" || it == "thought" || it == "thoughtSignature" }
                val prevThought = prev["thought"]?.jsonPrimitive?.booleanOrNull == true
                val curThought = withSig["thought"]?.jsonPrimitive?.booleanOrNull == true
                val prevSig = prev["thoughtSignature"]?.jsonPrimitive?.contentOrNull
                val curSig = withSig["thoughtSignature"]?.jsonPrimitive?.contentOrNull
                if (prevIsPureText && prevThought == curThought && (prevSig == null || curSig == null || prevSig == curSig)) {
                    val mergedText = prev["text"]?.jsonPrimitive?.contentOrNull.orEmpty() +
                        withSig["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val mergedSig = curSig ?: prevSig
                    result[result.lastIndex] = buildJsonObject {
                        if (curThought) put("thought", JsonPrimitive(true))
                        put("text", JsonPrimitive(mergedText))
                        if (!mergedSig.isNullOrBlank()) put("thoughtSignature", JsonPrimitive(mergedSig))
                    }
                    continue
                }
            }

            // 若是同 id 的重复 functionCall 分片，合并 args 并保留签名
            val fnCall = withSig["functionCall"]?.jsonObject
            if (fnCall != null) {
                val fnId = fnCall["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                if (fnId != null) {
                    val existingIdx = result.indexOfLast {
                        it["functionCall"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull == fnId
                    }
                    if (existingIdx >= 0) {
                        result[existingIdx] = mergeFunctionCallPart(result[existingIdx], withSig)
                        continue
                    }
                }
            }

            result.add(withSig)
        }

        // 若流末尾仍有未消耗的孤立签名：挂到最后一个未签名 part，或以合法的空 text part 保留签名
        if (pendingSignature != null) {
            val targetIdx = result.indexOfLast { it["thoughtSignature"] == null }
            if (targetIdx >= 0) {
                result[targetIdx] = attachSignatureTo(result[targetIdx], pendingSignature)
            } else {
                result.add(
                    buildJsonObject {
                        put("text", JsonPrimitive(""))
                        put("thoughtSignature", JsonPrimitive(pendingSignature))
                    },
                )
            }
        }

        return JsonArray(result)
    }

    /** 确保带 functionCall 的 model content 至少具备 thoughtSignature（跨模型回放时注入官方占位签名）。 */
    fun ensureFunctionCallSignatures(parts: JsonArray): JsonArray {
        val list = parts.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
        val hasFnCall = list.any { it.containsKey("functionCall") }
        if (!hasFnCall) return parts
        val hasAnySig = list.any { !it["thoughtSignature"]?.jsonPrimitive?.contentOrNull.isNullOrBlank() }
        if (hasAnySig) return parts

        var patchedFirst = false
        return buildJsonArray {
            for (part in list) {
                if (!patchedFirst && part.containsKey("functionCall")) {
                    patchedFirst = true
                    add(
                        buildJsonObject {
                            part.forEach { (k, v) -> put(k, v) }
                            put("thoughtSignature", JsonPrimitive(SYNTHETIC_HISTORY_SIGNATURE))
                        },
                    )
                } else {
                    add(part)
                }
            }
        }
    }

    /** 合并同一 id 的 functionCall 分片，保留较完整的 args 与 thoughtSignature。 */
    private fun mergeFunctionCallPart(current: JsonObject, incoming: JsonObject): JsonObject {
        val curFn = current["functionCall"]?.jsonObject ?: buildJsonObject {}
        val incFn = incoming["functionCall"]?.jsonObject ?: buildJsonObject {}
        val curArgs = curFn["args"] as? JsonObject ?: buildJsonObject {}
        val incArgs = incFn["args"] as? JsonObject ?: buildJsonObject {}
        val mergedArgs = buildJsonObject {
            curArgs.forEach { (k, v) -> put(k, v) }
            incArgs.forEach { (k, v) -> put(k, v) }
        }
        val mergedFn = buildJsonObject {
            curFn.forEach { (k, v) -> put(k, v) }
            incFn.forEach { (k, v) -> put(k, v) }
            put("args", mergedArgs)
        }
        val sig = incoming["thoughtSignature"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: current["thoughtSignature"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        return buildJsonObject {
            current.forEach { (k, v) -> put(k, v) }
            incoming.forEach { (k, v) -> put(k, v) }
            put("functionCall", mergedFn)
            if (sig != null) put("thoughtSignature", JsonPrimitive(sig))
        }
    }

    /**
     * Gemini 会把结构化工具响应里的 `$ref` 键当成多模态 part 引用。
     * 参照小白助手 `encodeGeminiToolResponse`：检测到 `$ref` 时转为 `{ "output": rawText }`。
     */
    fun encodeToolResponseObject(rawText: String): JsonObject {
        val parsed = runCatching { AgentJson.parseToJsonElement(rawText) }.getOrNull()
        return if (parsed is JsonObject && !containsRefKey(parsed)) {
            parsed
        } else {
            buildJsonObject { put("output", JsonPrimitive(rawText)) }
        }
    }

    private fun containsRefKey(element: JsonElement): Boolean = when (element) {
        is JsonObject -> element.containsKey("\$ref") || element.values.any { containsRefKey(it) }
        is JsonArray -> element.any { containsRefKey(it) }
        else -> false
    }

    /**
     * 清洗工具参数的 JSON Schema，移除 Gemini FunctionDeclaration 不支持的字段（如 `$schema`、`additionalProperties`）。
     */
    fun sanitizeToolSchema(schema: JsonObject): JsonObject {
        val stripped = sanitizeElement(schema)
        return stripped as? JsonObject ?: buildJsonObject { put("type", JsonPrimitive("object")) }
    }

    private fun sanitizeElement(elem: JsonElement): JsonElement = when (elem) {
        is JsonObject -> buildJsonObject {
            for ((k, v) in elem) {
                if (k == "\$schema" || k == "additionalProperties" || k == "\$defs" || k == "definitions") continue
                put(k, sanitizeElement(v))
            }
        }

        is JsonArray -> buildJsonArray {
            for (item in elem) add(sanitizeElement(item))
        }

        else -> elem
    }
}
