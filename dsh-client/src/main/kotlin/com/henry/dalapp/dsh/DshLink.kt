package com.henry.dalapp.dsh

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.io.IOException

/** 与一台 DSH 的连接状况。 */
sealed interface DshLinkStatus {
    data object Connecting : DshLinkStatus
    data object Connected : DshLinkStatus
    /** 物理连接断了，正在自动重连。 */
    data class Reconnecting(val cause: String) : DshLinkStatus
    /** Cookie 被拒（401/403），只能重新用登录地址登录。 */
    data object Unauthorized : DshLinkStatus
}

/**
 * 一台已登录 DSH 的长连接：一元调用走 [rpc]；流式订阅走 [stream]，物理连接断开后自动重连并重新订阅。
 *
 * 重新订阅时服务端会重发基线（`session/follow` 的 snapshot、`$events` 的 ready），
 * 调用方按基线整体替换，不靠本地拼接。
 */
class DshLink(
    private val client: OkHttpClient,
    val endpoint: DshEndpoint,
    val credential: DshCredential,
) {
    val rpc = DshRpc(DshHttp(client, endpoint), credential)

    private val muxLock = Mutex()
    private var mux: DshMux? = null
    private val _status = MutableStateFlow<DshLinkStatus>(DshLinkStatus.Connecting)
    val status: StateFlow<DshLinkStatus> = _status.asStateFlow()

    @Volatile private var closed = false

    private suspend fun openMux(): DshMux = muxLock.withLock {
        mux?.takeIf { it.closedReason == null }?.let { return it }
        val fresh = DshMux.connect(client, endpoint, credential)
        mux = fresh
        val opened = withTimeoutOrNull(OPEN_TIMEOUT_MS) { fresh.awaitOpen() }
        if (opened == null) {
            fresh.close()
            throw DshMuxClosed("连接超时")
        }
        fresh
    }

    /**
     * 订阅一条逻辑流。断线后按退避自动重连；服务端正常结束流时 Flow 结束；
     * 服务端返回业务错误时抛 [DshRemoteException]；凭据失效时抛 [DshHttpException] 并把状态置为 [DshLinkStatus.Unauthorized]。
     */
    fun stream(endpoint: String, args: JsonObject = JsonObject(emptyMap())): Flow<JsonElement> = flow {
        var attempt = 0
        while (true) {
            check(!closed) { "连接已关闭" }
            val failure: String = try {
                val current = openMux()
                _status.value = DshLinkStatus.Connected
                attempt = 0
                current.open(endpoint, args).collect { emit(it) }
                return@flow
            } catch (e: CancellationException) {
                throw e
            } catch (e: DshHttpException) {
                if (e.unauthorized || e.forbidden) {
                    _status.value = DshLinkStatus.Unauthorized
                    throw e
                }
                "HTTP ${e.status}"
            } catch (e: DshMuxClosed) {
                e.message ?: "连接中断"
            } catch (e: IOException) {
                e.message ?: "网络错误"
            }
            _status.value = DshLinkStatus.Reconnecting(failure)
            delay(reconnectDelayMs(attempt++))
        }
    }

    /** `session/follow`：快照 + 之后的事件与助手流帧。 */
    fun follow(sessionId: String, assistantStream: Boolean = true): Flow<JsonElement> =
        stream("session/follow", buildJsonObject {
            put("request", buildJsonObject {
                put("address", sessionAddress(sessionId))
                if (assistantStream) put("assistantStream", true)
            })
        })

    /** `$events`：首帧 ready，之后 emit / waterfall / cancel。重连后重新收到 ready 和仍在等待的请求。 */
    fun events(): Flow<JsonElement> = stream("\$events")

    fun close() {
        closed = true
        mux?.close()
    }

    companion object {
        private const val OPEN_TIMEOUT_MS = 15_000L

        /** 1、2、4、8 秒，之后每 15 秒一次。 */
        fun reconnectDelayMs(attempt: Int): Long = if (attempt >= 4) 15_000L else 1_000L shl attempt
    }
}

/**
 * 发送一条消息直到 DSH 确认收下。网络错误（结果未知）时用**同一个** requestId 重试，DSH 端去重，不会执行两次；
 * 业务错误直接抛出。
 */
suspend fun DshRpc.promptUntilAccepted(
    sessionId: String,
    text: String,
    requestId: String,
    retryDelayMs: (attempt: Int) -> Long = DshLink::reconnectDelayMs,
    onRetry: (IOException) -> Unit = {},
) {
    var attempt = 0
    while (true) {
        try {
            prompt(sessionId, text, requestId)
            return
        } catch (e: IOException) {
            onRetry(e)
            delay(retryDelayMs(attempt++))
        }
    }
}
