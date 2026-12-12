package com.henry.dalapp.dsh

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal val DshJson = Json { ignoreUnknownKeys = true; explicitNulls = false }
private val JSON_TYPE = "application/json".toMediaType()

/**
 * DSH Remote API 的 HTTP 部分：登录与一元 RPC。
 *
 * 协议依据见 docs/dev/dsh-protocol-notes.md。要点：
 * - 不发 `Origin`，不发 `Sec-Fetch-Site: cross-site`；
 * - RPC 一律 `POST /api/<endpoint>`，`Content-Type: application/json`；
 * - 业务结果总是 HTTP 200，看 `result.ok`。
 */
class DshHttp(
    private val client: OkHttpClient,
    val endpoint: DshEndpoint,
) {
    /** 登录要拿 303 里的 Set-Cookie，必须关掉自动重定向。 */
    private val noRedirect: OkHttpClient = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

    /**
     * 用启动令牌换 30 天 Cookie（`GET /?token=`）。DSH 重启后 Cookie 仍有效，令牌则会变。
     */
    suspend fun loginWithToken(token: String, device: DshDeviceInfo): DshCredential {
        val request = Request.Builder()
            .url("${endpoint.root}/?token=$token")
            .get()
            .header("Sec-CH-UA-Platform", "\"${device.platform}\"")
            .header("Sec-CH-UA-Mobile", "?1")
            .header("Sec-CH-UA-Model", "\"${device.model}\"")
            .apply { device.platformVersion?.let { header("Sec-CH-UA-Platform-Version", "\"$it\"") } }
            .build()
        noRedirect.newCall(request).await().use { response ->
            if (response.code != 303) throw DshHttpException(response.code, response.body.string())
            return response.authCookie("dsh-auth-") ?: throw DshHttpException(response.code, "登录成功但没有下发 Cookie")
        }
    }

    /**
     * 调一个一元 RPC。
     * @param endpoint 例如 `session/list`。
     * @param args 键名必须与 DSH 源码的参数名一致（例如 `session/list` 是 `_request`）。
     * @return `result.value`；无返回值的方法返回 null。
     */
    suspend fun call(credential: DshCredential, endpoint: String, args: JsonObject = JsonObject(emptyMap())): JsonElement? {
        val body = buildJsonObject {
            put("type", "client-request")
            put("rpcId", UUID.randomUUID().toString())
            put("method", endpoint)
            put("payload", buildJsonObject { put("args", args) })
        }.toString()
        val request = Request.Builder()
            .url("${this.endpoint.root}/api/$endpoint")
            .post(body.toRequestBody(JSON_TYPE))
            .header("Cookie", credential.header)
            .build()
        val text = client.newCall(request).await().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) throw DshHttpException(response.code, text)
            text
        }
        return parseRpcResult(text)
    }

    companion object {
        /** 解析 `{"type":"server-response","result":{"ok":..}}`。 */
        fun parseRpcResult(text: String): JsonElement? {
            val root = DshJson.parseToJsonElement(text).jsonObject
            val result = root["result"]?.jsonObject ?: throw DshRemoteException("client/bad-response", text.take(200))
            val ok = (result["ok"] as? JsonPrimitive)?.content == "true"
            if (!ok) {
                val error = result["error"]?.jsonObject
                throw DshRemoteException(
                    code = error?.get("code")?.jsonPrimitive?.content ?: "unknown",
                    message = error?.get("message")?.jsonPrimitive?.content ?: "",
                    details = error?.get("details"),
                )
            }
            return result["value"]
        }
    }
}

private fun Response.authCookie(prefix: String): DshCredential? =
    headers("Set-Cookie").firstNotNullOfOrNull { line ->
        val pair = line.substringBefore(';')
        val name = pair.substringBefore('=')
        if (name.startsWith(prefix)) DshCredential(name, pair.substringAfter('=')) else null
    }

internal suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
        override fun onResponse(call: Call, response: Response) = cont.resume(response)
    })
}

internal suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }
