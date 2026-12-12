package com.henry.dalapp.dsh

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 一个 DSH 实例的地址。Cookie 绑定请求的 Host（`host:port`），换 IP 或主机名就失效，
 * 所以地址和 Cookie 必须一起保存。
 */
data class DshEndpoint(
    /** 例如 `http://192.168.1.6:47811`，不带结尾斜杠。 */
    val baseUrl: String,
) {
    init {
        require(baseUrl.startsWith("http://") || baseUrl.startsWith("https://")) { "只支持 http(s) 地址：$baseUrl" }
    }

    val root: String get() = baseUrl.trimEnd('/')
    val wsMuxUrl: String get() = root.replaceFirst("http", "ws") + MUX_PATH

    companion object {
        const val MUX_PATH = "/api/remote.mux"

        /**
         * 解析 `dsh web` 打印的登录地址 `http://host:port/?token=XXX`。
         * @return 地址与启动令牌；不是这种格式时返回 null。
         */
        fun parseLoginUrl(url: String): Pair<DshEndpoint, String>? {
            val parsed = url.trim().toHttpUrlOrNull() ?: return null
            val token = parsed.queryParameter("token")?.takeIf { it.isNotBlank() } ?: return null
            val port = if (parsed.port == defaultPort(parsed.scheme)) "" else ":${parsed.port}"
            val host = if (parsed.host.contains(':')) "[${parsed.host}]" else parsed.host
            return DshEndpoint("${parsed.scheme}://$host$port") to token
        }

        private fun defaultPort(scheme: String) = if (scheme == "https") 443 else 80
    }
}

/** 登录后得到的凭据：一个 Cookie 键值对。 */
data class DshCredential(val cookieName: String, val cookieValue: String) {
    val header: String get() = "$cookieName=$cookieValue"
}

/** 手机端登录时上报的设备信息，DSH 用它在设备列表里显示为手机和型号。 */
data class DshDeviceInfo(
    val model: String,
    val platform: String = "Android",
    val platformVersion: String? = null,
)

/** DSH 业务错误：HTTP 200 但 `ok:false`。 */
class DshRemoteException(
    val code: String,
    override val message: String,
    val details: JsonElement? = null,
) : Exception("$code: $message")

/** HTTP 层错误（401/403/404/415 等）。 */
class DshHttpException(val status: Int, val body: String) : Exception("HTTP $status: $body") {
    /** 404 表示对方没有这个接口，可用来判断能力。 */
    val endpointMissing: Boolean get() = status == 404
    val unauthorized: Boolean get() = status == 401
    /** 403：Host 不受信任，或带了跨站请求头。 */
    val forbidden: Boolean get() = status == 403
}

/** mux 上一条逻辑流收到的一帧。 */
sealed interface DshStreamFrame {
    data class Item(val value: JsonElement) : DshStreamFrame
    data class Error(val code: String, val message: String, val details: JsonObject?) : DshStreamFrame
    data object End : DshStreamFrame
}
