package com.henry.dalapp.dsh

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** DSH 等待手机端回答的一个请求（`$events` 上的 waterfall）。 */
sealed interface DshPending {
    val eventId: String
    /** 所属会话。 */
    val sessionId: String

    data class Approval(
        override val eventId: String,
        override val sessionId: String,
        val toolName: String,
        val callId: String?,
        /** 已按语言挑好的说明。 */
        val reason: String,
    ) : DshPending

    data class Questions(
        override val eventId: String,
        override val sessionId: String,
        val questions: List<DshQuestion>,
    ) : DshPending
}

data class DshQuestion(
    val id: String,
    val question: String,
    val detail: String?,
    val header: String?,
    val options: List<DshQuestionOption>,
    val multiSelect: Boolean,
)

data class DshQuestionOption(val label: String, val description: String?)

data class DshQuestionAnswer(val id: String, val selected: List<String>, val custom: String?)

/** 当前这条 `$events` 流的状态。重连后服务端发新的 ready 并补发仍在等待的请求。 */
data class DshEventsState(
    val clientId: String? = null,
    val pending: List<DshPending> = emptyList(),
    /**
     * 本代连接里收到的会话运行状态变化（`api-session/status`）。只是对 `session/list` 基线的增量：
     * 状态变化不会补发，所以断线期间的变化只能靠重连后重新拉列表得到。
     */
    val running: Map<String, Boolean> = emptyMap(),
)

/** 把 `$events` 帧归并成 [DshEventsState]。`locale` 用来从多语言说明里挑一种。 */
fun DshEventsState.reduce(frame: JsonObject, locale: String): DshEventsState = when (frame.str("type")) {
    // 新的 ready = 新的一代连接：旧的 clientId、待处理请求、运行状态都作废。
    // 服务端会补发仍在等待的请求；运行状态以重新拉取的 session/list 为准。
    "ready" -> DshEventsState(clientId = frame.str("clientId"))
    "waterfall" -> parsePending(frame, locale)?.let { p ->
        copy(pending = pending.filterNot { it.eventId == p.eventId } + p)
    } ?: this
    "cancel" -> copy(pending = pending.filterNot { it.eventId == frame.str("eventId") })
    "emit" -> if (frame.str("event") == "api-session/status") {
        val args = frame["args"] as? JsonArray
        val sessionId = (args?.getOrNull(0) as? JsonPrimitive)?.content
        val isRunning = (args?.getOrNull(1) as? JsonPrimitive)?.content == "true"
        if (sessionId != null) copy(running = running + (sessionId to isRunning)) else this
    } else this
    else -> this
}

private fun parsePending(frame: JsonObject, locale: String): DshPending? {
    val eventId = frame.str("eventId") ?: return null
    val sessionId = frame.str("agentId") ?: return null
    val request = frame["request"] as? JsonObject ?: return null
    return when (frame.str("event")) {
        "approval/request" -> DshPending.Approval(
            eventId = eventId,
            sessionId = sessionId,
            toolName = request.str("toolName").orEmpty(),
            callId = request.str("callId"),
            reason = localized(request["displayReason"], locale) ?: request.str("reason").orEmpty(),
        )
        "user-questions/request" -> DshPending.Questions(
            eventId = eventId,
            sessionId = sessionId,
            questions = (request["questions"] as? JsonArray).orEmpty().mapNotNull { q ->
                val o = q as? JsonObject ?: return@mapNotNull null
                DshQuestion(
                    id = o.str("id") ?: return@mapNotNull null,
                    question = o.str("question").orEmpty(),
                    detail = o.str("detail"),
                    header = o.str("header"),
                    options = (o["options"] as? JsonArray).orEmpty().mapNotNull { opt ->
                        val oo = opt as? JsonObject ?: return@mapNotNull null
                        DshQuestionOption(oo.str("label") ?: return@mapNotNull null, oo.str("description"))
                    },
                    multiSelect = o["multiSelect"]?.jsonPrimitive?.content == "true",
                )
            },
        )
        else -> null
    }
}

/** `{en: "...", zh: "..."}` 里挑当前语言，没有则用英文。 */
private fun localized(value: JsonElement?, locale: String): String? {
    val map = value as? JsonObject ?: return null
    return map.str(locale) ?: map.str(locale.substringBefore('-')) ?: map.str("en")
}

/** 审批的回答。 */
fun approvalAnswer(allow: Boolean): JsonElement = JsonPrimitive(if (allow) "allowed-once" else "rejected")

/** 提问的回答：`{answers:[{id, selected, custom?}]}`。 */
fun questionsAnswer(answers: List<DshQuestionAnswer>): JsonElement = buildJsonObject {
    put("answers", buildJsonArray {
        answers.forEach { a ->
            add(buildJsonObject {
                put("id", a.id)
                put("selected", buildJsonArray { a.selected.forEach { add(JsonPrimitive(it)) } })
                a.custom?.takeIf { it.isNotBlank() }?.let { put("custom", it) }
            })
        }
    })
}
