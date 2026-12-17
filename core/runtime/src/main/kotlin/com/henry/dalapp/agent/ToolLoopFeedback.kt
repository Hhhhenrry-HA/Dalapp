package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** Per-run only. Hints belong to model context, never to the persisted execution receipt. */
internal class ToolLoopFeedback {
    private data class Streak(val tool: String, val status: ToolOutcomeStatus, val key: JsonElement)
    private var previous: Streak? = null
    private var lastWarnedError: Streak? = null
    private var count = 0

    fun forModel(call: ToolCall, receipt: AgentMessage): AgentMessage {
        var body: JsonElement? = null
        val streak = when (receipt.toolStatus) {
            ToolOutcomeStatus.SUCCEEDED -> {
                // JsonObject equality ignores key order, including nested objects, but not array order.
                val args = AgentJson.parseToJsonElement(call.argumentsJson.ifBlank { "{}" })
                Streak(call.name, ToolOutcomeStatus.SUCCEEDED, args)
            }
            ToolOutcomeStatus.FAILED -> {
                body = parseBody(receipt.content)
                Streak(call.name, ToolOutcomeStatus.FAILED, errorKey(body))
            }
            else -> {
                previous = null
                return receipt
            }
        }
        count = if (previous == streak) count + 1 else 1
        previous = streak
        val hint = when {
            streak.status == ToolOutcomeStatus.FAILED -> {
                if (count != 3 || streak == lastWarnedError) return receipt
                lastWarnedError = streak
                "同一工具已连续三次返回相同错误。请根据错误修正参数、缩小范围或换一种方法；缺少必要信息时向用户确认。"
            }
            count == 3 || count == 5 || count == 8 ->
                "同一工具已用相同参数连续成功调用 $count 次。请先核对已有结果，若仍缺信息，调整参数或改用其他方法。"
            else -> return receipt
        }
        val result = body ?: parseBody(receipt.content)
        val annotated = buildJsonObject {
            if (result is JsonObject) result.forEach { (key, value) -> put(key, value) }
            else put("result", result)
            put(if (result is JsonObject && "reminder" in result) "dalappReminder" else "reminder", JsonPrimitive(hint))
        }
        return receipt.copy(content = annotated.toString())
    }

    private fun parseBody(text: String): JsonElement = try {
        AgentJson.parseToJsonElement(text)
    } catch (_: IllegalArgumentException) {
        JsonPrimitive(text)
    }

    private fun errorKey(body: JsonElement): JsonElement {
        if (body !is JsonObject) return body
        val error = body["error"]
        if (error is JsonPrimitive && error.content.startsWith("Invalid JSON tool arguments:")) {
            return JsonPrimitive("invalid_tool_arguments")
        }
        return body["errorCode"] ?: error ?: body["stderr"] ?: body["message"] ?: body["exitCode"] ?: body
    }
}
