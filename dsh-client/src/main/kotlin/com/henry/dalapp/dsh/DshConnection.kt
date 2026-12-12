package com.henry.dalapp.dsh

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * 一个已登录的 DSH 连接：HTTP RPC + 一条 mux WebSocket。
 * 只做协议到 Kotlin 的薄封装，不做 UI 状态；页面不直接依赖这里的 JSON 结构。
 */
class DshConnection(
    val http: DshHttp,
    val credential: DshCredential,
    val mux: DshMux,
) {
    suspend fun call(endpoint: String, args: JsonObject = JsonObject(emptyMap())): JsonElement? =
        http.call(credential, endpoint, args)

    // ---- 会话 ----

    suspend fun listSessions(): List<DshSessionSummary> {
        val value = call("session/list", buildJsonObject { put("_request", JsonObject(emptyMap())) })
        return value!!.jsonObject["items"]!!.jsonArray.map { DshSessionSummary.from(it.jsonObject) }
    }

    suspend fun createSession(workspaceId: String? = null): String {
        val value = call("session/create", buildJsonObject {
            put("request", buildJsonObject { workspaceId?.let { put("workspaceId", it) } })
        })
        return value!!.jsonObject["sessionId"]!!.jsonPrimitive.content
    }

    suspend fun selectModel(sessionId: String, provider: String, model: String) {
        call("session/selectModel", buildJsonObject {
            put("request", buildJsonObject {
                put("sessionId", sessionId); put("provider", provider); put("model", model)
            })
        })
    }

    /**
     * 发送一条文本消息。`requestId` 由客户端生成；网络中断结果未知时，用**同一个** requestId 重试，
     * DSH 会去重，不会执行两次。
     */
    suspend fun prompt(sessionId: String, text: String, requestId: String = UUID.randomUUID().toString()): String {
        call("session/prompt", buildJsonObject {
            put("request", buildJsonObject {
                put("requestId", requestId)
                put("sessionId", sessionId)
                put("mode", "queue")
                put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", text) }) })
            })
        })
        return requestId
    }

    suspend fun cancel(sessionId: String) {
        call("session/cancel", buildJsonObject { put("request", buildJsonObject { put("sessionId", sessionId) }) })
    }

    suspend fun sessionState(sessionId: String): JsonObject =
        call("session/state", buildJsonObject { put("request", buildJsonObject { put("sessionId", sessionId) }) })!!.jsonObject

    /** 跟随会话：先一个 snapshot，之后是无间隙的 event 与 assistant-stream 帧。 */
    fun follow(sessionId: String, assistantStream: Boolean = true): Flow<JsonElement> =
        mux.open("session/follow", buildJsonObject {
            put("request", buildJsonObject {
                put("address", buildJsonObject { put("kind", "session"); put("sessionId", sessionId) })
                if (assistantStream) put("assistantStream", true)
            })
        })

    // ---- 审批与提问 ----

    /** `$events` 流：第一帧 ready{clientId}，之后 emit / waterfall / cancel。需要 owner 身份。 */
    fun events(): Flow<JsonElement> = mux.open("\$events")

    suspend fun answerEvent(clientId: String, eventId: String, value: JsonElement) {
        call("\$events/result", buildJsonObject {
            put("clientId", clientId)
            put("eventId", eventId)
            put("outcome", buildJsonObject { put("kind", "result"); put("value", value) })
        })
    }

    fun close() = mux.close()

    companion object {
        /** 审批的四种回答。 */
        val APPROVE_ONCE = JsonPrimitive("allowed-once")
        val REJECT = JsonPrimitive("rejected")
    }
}

data class DshSessionSummary(
    val sessionId: String,
    val updatedAt: Long,
    val running: Boolean,
    val blank: Boolean,
    val title: String?,
    val cwd: String?,
) {
    companion object {
        fun from(o: JsonObject): DshSessionSummary {
            val values = o["projections"]?.jsonObject?.get("values") as? JsonObject
            return DshSessionSummary(
                sessionId = o["sessionId"]!!.jsonPrimitive.content,
                updatedAt = o["updatedAt"]?.jsonPrimitive?.long ?: 0,
                running = o["running"]?.jsonPrimitive?.content == "true",
                blank = o["blank"]?.jsonPrimitive?.content == "true",
                title = (values?.get("title") as? JsonPrimitive)?.takeIf { it.isString }?.content,
                cwd = o["cwd"]?.jsonPrimitive?.content,
            )
        }
    }
}

/** 从 follow 帧里取出事件（snapshot 的 records 与单独的 event 帧），按 seq 去重由调用方负责。 */
fun followEvents(frame: JsonObject): List<JsonObject> = when (frame["type"]?.jsonPrimitive?.content) {
    "snapshot" -> (frame["records"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("event") as? JsonObject }
    "event" -> listOfNotNull(frame["event"] as? JsonObject)
    else -> emptyList()
}
