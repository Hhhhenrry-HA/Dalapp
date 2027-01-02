package com.henry.dalapp.mobile

import com.henry.dalapp.agent.*
import com.henry.dalapp.storage.CompressionPreference
import com.henry.dalapp.storage.PrivateChat
import com.henry.dalapp.storage.TurnRef
import com.henry.dalapp.feature.providers.ProvidersViewModel
import com.henry.dalapp.session.UiMessages
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.buffer
import okhttp3.ResponseBody.Companion.asResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

// Fixtures also inspect external provider traffic and archived wire samples.
internal fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
internal fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.long
internal fun JsonObject.flag(key: String) = getValue(key).jsonPrimitive.boolean

internal abstract class ResidentFixture {
    @get:Rule val folder = TemporaryFolder()
    protected val owner = ByteArray(32).also { SecureRandom().nextBytes(it) }
    protected val data = mutableMapOf<String, ByteArray>()
    protected var failWrite = false
    protected val calls = CopyOnWriteArrayList<Upload>()
    protected val routes = CopyOnWriteArrayList<String?>()

    protected class Upload(val url: String, val headers: String, val body: String)
    protected var bodyStream: okio.Pipe? = null
    protected var respond: ((Upload) -> String)? = null
    protected var responseCode = 200
    protected val resources = mutableMapOf<String, ByteArray>()
    protected var respondGet: ((Upload) -> String)? = null
    protected var sshChannel: () -> AndroidSsh = { error("Unexpected SSH connection") }

    // Intercept below the real Android transport, before DNS or socket creation.
    protected val http = AndroidHttp(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            request.body?.let {
                check(it.isOneShot())
                it.writeTo(buffer)
            }
            val upload = Upload(request.url.toString(), request.headers.joinToString(), buffer.readUtf8())
            calls.add(upload)
            val response = if (request.method == "GET") {
                respondGet?.invoke(upload) ?: """{"data":[{"id":"same"}]}"""
            } else respond?.invoke(upload) ?: run {
                """data: {"id":"one","choices":[{"index":0,"delta":{"content":"收到"},"finish_reason":"stop"}],"usage":{"prompt_tokens":2200,"completion_tokens":4}}

data: [DONE]

"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(responseCode)
                .message("OK").body(bodyStream?.source?.buffer()?.asResponseBody() ?: response.toResponseBody("application/json".toMediaType())).build()
        }.build())

    protected fun home(create: Boolean) = PhoneHome(
        File(folder.root, "home"), owner.copyOf(), create,
        ProfileSlots(
            { data[it.decodeToString()]?.copyOf() },
            { key, payload ->
                data[key.decodeToString()] = payload.copyOf()
                if (failWrite) throw IOException()
            },
            { data.remove(it.decodeToString()) },
            { id -> data.keys.removeAll { it.substringBefore('\u0000') == id } },
        ),
        object : ServiceConnections.Editable {
            override fun load(slot: ByteArray) = resources[slot.decodeToString()]?.copyOf()
            override fun save(slot: ByteArray, value: ByteArray) {
                if (failWrite) throw IOException()
                resources[slot.decodeToString()] = value.copyOf()
            }
            override fun forgetBoth(id: String) {
                resources.keys.removeAll { it.substringBefore('\u0000') == id }
            }
        }, object : HttpChannel by http {
            // Invoked by the same JNI entry as AndroidHttp. Never create a real socket.
            fun ssh(): AndroidSsh = sshChannel()

            override fun prepare(method: ByteArray, url: ByteArray, headers: ByteArray, body: ByteArray,
                proxy: ByteArray?): HttpChannel.Request {
                routes.add(proxy?.decodeToString())
                return http.prepare(method, url, headers, body, proxy)
            }
        },
    )

    protected fun frame(delta: JsonObject, finish: String): String =
        """data: {"id":"fixture","choices":[{"index":0,"delta":$delta,"finish_reason":"$finish"}]}

data: [DONE]

"""

    protected fun tool(name: String, arguments: JsonObject) = frame(buildJsonObject {
        putJsonArray("tool_calls") {
            addJsonObject {
                put("index", 0)
                put("id", "call-$name")
                put("type", "function")
                putJsonObject("function") {
                    put("name", name)
                    put("arguments", arguments.toString())
                }
            }
        }
    }, "tool_calls")

}
