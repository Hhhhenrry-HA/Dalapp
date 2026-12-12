package com.henry.dalapp.dsh

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * `/api/remote.mux` 上的一条物理 WebSocket，承载多条逻辑流。
 *
 * - 只收发文本帧；服务端每 2 秒 ping，OkHttp 自动回 pong。
 * - 上行帧：`open` / `item` / `end` / `cancel`；下行帧：`item` / `error` / `end`。
 * - 物理连接断开时，所有逻辑流以 [DshMuxClosed] 结束。重连与重新订阅由上层负责：
 *   `session/follow` 重开后会先收到完整快照，按 seq 去重即可。
 */
class DshMux private constructor() {
    private val streams = ConcurrentHashMap<String, Channel<DshStreamFrame>>()
    private val opened = CompletableDeferred<Unit>()
    @Volatile private var socket: WebSocket? = null
    @Volatile var closedReason: Throwable? = null
        private set

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.complete(Unit)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = runCatching { DshJson.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
            val streamId = frame["streamId"]?.jsonPrimitive?.content ?: return
            val channel = streams[streamId] ?: return
            when (frame["type"]?.jsonPrimitive?.content) {
                "item" -> frame["value"]?.let { channel.trySend(DshStreamFrame.Item(it)) }
                "error" -> {
                    val error = frame["error"]?.jsonObject
                    channel.trySend(
                        DshStreamFrame.Error(
                            code = error?.get("code")?.jsonPrimitive?.content ?: "unknown",
                            message = error?.get("message")?.jsonPrimitive?.content ?: "",
                            details = error?.get("details") as? JsonObject,
                        ),
                    )
                    streams.remove(streamId)
                    channel.close()
                }
                "end" -> {
                    channel.trySend(DshStreamFrame.End)
                    streams.remove(streamId)
                    channel.close()
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            fail(DshMuxClosed("服务端关闭连接：$code $reason"))
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            fail(DshMuxClosed("连接已关闭：$code $reason"))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val status = response?.code
            fail(
                if (status != null && status != 101) DshHttpException(status, response.message)
                else DshMuxClosed("连接中断：${t.message}", t),
            )
        }
    }

    private fun fail(reason: Throwable) {
        if (closedReason == null) closedReason = reason
        opened.completeExceptionally(reason)
        val all = streams.values.toList()
        streams.clear()
        all.forEach { it.close(reason) }
    }

    val isOpen: Boolean get() = opened.isCompleted && closedReason == null

    /** 等到 WebSocket 握手完成；鉴权失败时抛 [DshHttpException]。 */
    suspend fun awaitOpen() = opened.await()

    /**
     * 打开一条逻辑流。收集 Flow 即订阅，取消收集即发 `cancel`。
     * 服务端发 `end` 时 Flow 正常结束；发 `error` 时抛 [DshRemoteException]；连接断开抛 [DshMuxClosed]。
     */
    fun open(endpoint: String, args: JsonObject = JsonObject(emptyMap())): Flow<JsonElement> = flow {
        awaitOpen()
        val streamId = UUID.randomUUID().toString()
        val channel = Channel<DshStreamFrame>(Channel.UNLIMITED)
        streams[streamId] = channel
        val sent = send(buildJsonObject {
            put("type", "open")
            put("streamId", streamId)
            put("endpoint", endpoint)
            put("payload", buildJsonObject { put("args", args) })
        })
        if (!sent) {
            streams.remove(streamId)
            throw closedReason ?: DshMuxClosed("连接不可用")
        }
        var finished = false
        try {
            for (frame in channel) {
                when (frame) {
                    is DshStreamFrame.Item -> emit(frame.value)
                    is DshStreamFrame.Error -> {
                        finished = true
                        throw DshRemoteException(frame.code, frame.message, frame.details)
                    }
                    DshStreamFrame.End -> {
                        finished = true
                        break
                    }
                }
            }
        } finally {
            if (!finished && streams.remove(streamId) != null) {
                send(buildJsonObject { put("type", "cancel"); put("streamId", streamId) })
            }
        }
    }

    private fun send(frame: JsonObject): Boolean = socket?.send(frame.toString()) ?: false

    fun close() {
        socket?.close(1000, "client closing")
        fail(DshMuxClosed("客户端关闭"))
    }

    companion object {
        fun connect(client: OkHttpClient, endpoint: DshEndpoint, credential: DshCredential): DshMux {
            val request = Request.Builder()
                .url(endpoint.wsMuxUrl)
                .header("Cookie", credential.header)
                .build()
            val mux = DshMux()
            mux.socket = client.newWebSocket(request, mux.listener)
            return mux
        }
    }
}

class DshMuxClosed(message: String, cause: Throwable? = null) : Exception(message, cause)
