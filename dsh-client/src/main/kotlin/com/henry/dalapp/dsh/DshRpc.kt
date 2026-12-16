package com.henry.dalapp.dsh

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
 * DSH 的一元 RPC（HTTP）。不依赖 WebSocket，断流时照样可用。
 * 参数名与 DSH 源码一致，见 docs/dev/dsh-protocol-notes.md。
 */
class DshRpc(
    val http: DshHttp,
    val credential: DshCredential,
) {
    suspend fun call(endpoint: String, args: JsonObject = JsonObject(emptyMap())): JsonElement? =
        http.call(credential, endpoint, args)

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

    suspend fun selectModel(sessionId: String, model: DshModelRef) {
        call("session/selectModel", buildJsonObject {
            put("request", buildJsonObject {
                put("sessionId", sessionId); put("provider", model.provider); put("model", model.model)
            })
        })
    }

    /**
     * 发送一条文本消息。`requestId` 由客户端生成；结果未知时用**同一个** requestId 重试，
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

    /**
     * 向前翻一页历史：`beforeSeq` 之前、消息对齐的一段事件。
     * 用 `session/page`（0.2.20 与 0.3.0 都有，参数相同）。`throughSeq` 是这次读取的日志截止点，
     * 取 `beforeSeq - 1` 即可：页只含 `beforeSeq` 之前的事件，且客户端已持有 `beforeSeq`，它一定不超过服务端游标。
     */
    suspend fun historyPage(sessionId: String, beforeSeq: Long, maxMessages: Int): DshHistoryPage {
        require(beforeSeq > 0) { "beforeSeq 为 0 时没有更早的历史" }
        val value = call("session/page", buildJsonObject {
            put("request", buildJsonObject {
                put("address", sessionAddress(sessionId))
                put("throughSeq", beforeSeq - 1)
                put("beforeSeq", beforeSeq)
                put("maxMessages", maxMessages)
            })
        })!!.jsonObject
        return DshHistoryPage(
            records = recordEvents(value["records"]),
            hasMore = value["hasMore"]?.jsonPrimitive?.content == "true",
        )
    }

    /**
     * DSH 当前可用的模型。0.3.0 起是 `models/catalog`；0.2.x（DeepSeek Harness 桌面版自带）
     * 是 `session/modelCatalog`，返回结构相同。
     * 兼容对象：DSH 0.2.x。退出条件：不再支持 0.2.x 时删掉回退分支。
     */
    suspend fun modelCatalog(): DshModelCatalog {
        val value = try {
            call("models/catalog")
        } catch (e: DshHttpException) {
            if (!e.endpointMissing) throw e
            call("session/modelCatalog")
        }
        return DshModelCatalog.from(value!!.jsonObject)
    }

    /** 回答 `$events` 上的一个 waterfall（审批或提问）。`clientId` 来自同一条 `$events` 流的 ready 帧。 */
    suspend fun answerEvent(clientId: String, eventId: String, value: JsonElement) {
        call("\$events/result", buildJsonObject {
            put("clientId", clientId)
            put("eventId", eventId)
            put("outcome", buildJsonObject { put("kind", "result"); put("value", value) })
        })
    }
}

internal fun sessionAddress(sessionId: String): JsonObject =
    buildJsonObject { put("kind", "session"); put("sessionId", sessionId) }

/** 从 `records`（snapshot 或分页）里取出事件本体。 */
internal fun recordEvents(records: JsonElement?): List<JsonObject> =
    (records as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("event") as? JsonObject }

data class DshHistoryPage(val records: List<JsonObject>, val hasMore: Boolean)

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

/** DSH 上的一个模型：路由名 + 模型 id。 */
data class DshModelRef(val provider: String, val model: String) {
    companion object {
        fun from(o: JsonObject?): DshModelRef? {
            val provider = o?.get("provider")?.jsonPrimitive?.content ?: return null
            val model = o["model"]?.jsonPrimitive?.content ?: return null
            return DshModelRef(provider, model)
        }
    }
}

data class DshModelOption(val ref: DshModelRef, val name: String)

data class DshModelGroup(val name: String, val models: List<DshModelOption>)

/** `models/catalog`：DSH 当前可用的模型，按供应商分组。 */
data class DshModelCatalog(val default: DshModelRef?, val groups: List<DshModelGroup>) {
    fun nameOf(ref: DshModelRef): String =
        groups.firstNotNullOfOrNull { g -> g.models.firstOrNull { it.ref == ref }?.name } ?: ref.model

    companion object {
        fun from(o: JsonObject) = DshModelCatalog(
            default = DshModelRef.from(o["default"] as? JsonObject),
            groups = (o["groups"] as? JsonArray).orEmpty().map { g ->
                val group = g.jsonObject
                val provider = group["id"]!!.jsonPrimitive.content
                DshModelGroup(
                    name = group["name"]?.jsonPrimitive?.content ?: provider,
                    models = (group["models"] as? JsonArray).orEmpty().map { m ->
                        val model = m.jsonObject
                        val id = model["id"]!!.jsonPrimitive.content
                        DshModelOption(DshModelRef(provider, id), model["name"]?.jsonPrimitive?.content ?: id)
                    },
                )
            },
        )
    }
}
