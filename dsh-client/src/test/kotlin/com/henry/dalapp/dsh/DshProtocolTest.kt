package com.henry.dalapp.dsh

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** 不连真实 DSH 的协议单元测试；帧格式取自 2026-12-12 对 v0.3.0-alpha.1 的实测。 */
class DshProtocolTest {
    private lateinit var server: MockWebServer
    private val client = OkHttpClient()

    @Before fun setUp() { server = MockWebServer(); server.start() }
    @After fun tearDown() { server.close() }

    private fun endpoint() = DshEndpoint(server.url("/").toString().trimEnd('/'))

    @Test
    fun parseLoginUrl() {
        val (ep, token) = DshEndpoint.parseLoginUrl("http://192.168.1.6:47811/?token=abc-DEF_1")!!
        assertEquals("http://192.168.1.6:47811", ep.root)
        assertEquals("ws://192.168.1.6:47811/api/remote.mux", ep.wsMuxUrl)
        assertEquals("abc-DEF_1", token)
        assertEquals("wss://dsh.example/api/remote.mux", DshEndpoint.parseLoginUrl("https://dsh.example/?token=x")!!.first.wsMuxUrl)
        assertNull(DshEndpoint.parseLoginUrl("http://192.168.1.6:47811/"))
        assertNull(DshEndpoint.parseLoginUrl("not a url"))
    }

    @Test
    fun tokenLoginTakesCookieFrom303AndSendsDeviceHints() = runBlocking {
        server.enqueue(
            MockResponse.Builder().code(303)
                .addHeader("Location", "./")
                .addHeader("Set-Cookie", "other=1; Path=/")
                .addHeader("Set-Cookie", "dsh-auth-HASH=v1.payload.sig; Max-Age=2592000; Path=/; HttpOnly; SameSite=Strict")
                .build(),
        )
        val credential = DshHttp(client, endpoint()).loginWithToken("TOKEN", DshDeviceInfo(model = "Pixel 8"))
        assertEquals("dsh-auth-HASH", credential.cookieName)
        assertEquals("v1.payload.sig", credential.cookieValue)
        val request = server.takeRequest()
        assertEquals("/?token=TOKEN", request.target)
        assertEquals("\"Android\"", request.headers["Sec-CH-UA-Platform"])
        assertEquals("?1", request.headers["Sec-CH-UA-Mobile"])
        assertEquals("\"Pixel 8\"", request.headers["Sec-CH-UA-Model"])
        assertNull("不能发 Origin，否则会被来源检查拒绝", request.headers["Origin"])
    }

    @Test
    fun tokenLoginRejectedReportsHttpStatus() = runBlocking {
        server.enqueue(MockResponse.Builder().code(401).body("unauthorized").build())
        try {
            DshHttp(client, endpoint()).loginWithToken("BAD", DshDeviceInfo(model = "x"))
            fail()
        } catch (e: DshHttpException) {
            assertTrue(e.unauthorized)
        }
    }

    @Test
    fun rpcEnvelopeAndResult() = runBlocking {
        server.enqueue(MockResponse.Builder().code(200).body("""{"type":"server-response","rpcId":"r","result":{"ok":true,"value":{"items":[]}}}""").build())
        val http = DshHttp(client, endpoint())
        val value = http.call(DshCredential("dsh-auth-x", "v"), "session/list", buildJsonObject { put("_request", buildJsonObject {}) })
        assertEquals("[]", value!!.jsonObject["items"].toString())
        val request = server.takeRequest()
        assertEquals("/api/session/list", request.target)
        assertEquals("dsh-auth-x=v", request.headers["Cookie"])
        assertTrue(request.headers["Content-Type"]!!.startsWith("application/json"))
        val body = DshJson.parseToJsonElement(request.body!!.utf8()).jsonObject
        assertEquals("client-request", body["type"]!!.jsonPrimitive.content)
        assertEquals("session/list", body["method"]!!.jsonPrimitive.content)
        assertEquals("""{"args":{"_request":{}}}""", body["payload"].toString())
    }

    @Test
    fun rpcBusinessErrorAndMissingEndpoint() = runBlocking {
        server.enqueue(MockResponse.Builder().code(200).body("""{"type":"server-response","rpcId":"r","result":{"ok":false,"error":{"code":"gateway/arguments-invalid","message":"bad","details":{}}}}""").build())
        server.enqueue(MockResponse.Builder().code(404).body("not found").build())
        val http = DshHttp(client, endpoint())
        val cred = DshCredential("a", "b")
        try { http.call(cred, "schedule/create"); fail() } catch (e: DshRemoteException) { assertEquals("gateway/arguments-invalid", e.code) }
        try { http.call(cred, "workspaceFiles/write"); fail() } catch (e: DshHttpException) { assertTrue(e.endpointMissing) }
    }

    @Test
    fun muxOpensStreamAndReceivesItemsUntilEnd() = runBlocking {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = DshJson.parseToJsonElement(text).jsonObject
                if (frame["type"]!!.jsonPrimitive.content != "open") return
                val id = frame["streamId"]!!.jsonPrimitive.content
                webSocket.send("""{"type":"item","streamId":"$id","value":{"type":"ready","clientId":"c1"}}""")
                webSocket.send("""{"type":"item","streamId":"other","value":1}""")
                webSocket.send("""{"type":"end","streamId":"$id"}""")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }).build())
        val mux = DshMux.connect(client, endpoint(), DshCredential("a", "b"))
        val items = withTimeout(5_000) { mux.open("\$events").toList() }
        assertEquals(1, items.size)
        assertEquals("c1", items[0].jsonObject["clientId"]!!.jsonPrimitive.content)
        mux.close()
    }

    @Test
    fun muxErrorFrameThrowsRemoteException() = runBlocking {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val id = DshJson.parseToJsonElement(text).jsonObject["streamId"]!!.jsonPrimitive.content
                webSocket.send("""{"type":"error","streamId":"$id","error":{"code":"session/not-found","message":"gone"}}""")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }).build())
        val mux = DshMux.connect(client, endpoint(), DshCredential("a", "b"))
        try {
            withTimeout(5_000) { mux.open("session/follow").toList() }
            fail()
        } catch (e: DshRemoteException) {
            assertEquals("session/not-found", e.code)
        }
        mux.close()
    }

    /** 物理连接断开后，DshLink 自动重连并重新打开同一条逻辑流。 */
    @Test
    fun linkReopensStreamAfterSocketDrops() = runBlocking {
        fun upgrade(value: Int, thenEnd: Boolean) = MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val id = DshJson.parseToJsonElement(text).jsonObject["streamId"]!!.jsonPrimitive.content
                webSocket.send("""{"type":"item","streamId":"$id","value":$value}""")
                if (thenEnd) webSocket.send("""{"type":"end","streamId":"$id"}""") else webSocket.close(1001, "going away")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }).build()
        server.enqueue(upgrade(1, thenEnd = false))
        server.enqueue(upgrade(2, thenEnd = true))
        val link = DshLink(client, endpoint(), DshCredential("a", "b"))
        val items = withTimeout(10_000) { link.stream("\$events").toList() }
        assertEquals(listOf("1", "2"), items.map { it.jsonPrimitive.content })
        assertEquals(DshLinkStatus.Connected, link.status.value)
        link.close()
    }

    /** 凭据被拒时不无限重连，状态变成需要重新登录。 */
    @Test
    fun linkStopsOnUnauthorized() = runBlocking {
        server.enqueue(MockResponse.Builder().code(401).body("unauthorized").build())
        val link = DshLink(client, endpoint(), DshCredential("a", "b"))
        try {
            withTimeout(10_000) { link.stream("\$events").toList() }
            fail()
        } catch (e: DshHttpException) {
            assertTrue(e.unauthorized)
        }
        assertEquals(DshLinkStatus.Unauthorized, link.status.value)
        link.close()
    }

    /** 发送结果未知（网络错误）时重试必须复用同一个 requestId，DSH 才能去重。 */
    @Test
    fun promptRetryReusesRequestId() = runBlocking {
        server.enqueue(MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.ShutdownConnection).build())
        server.enqueue(MockResponse.Builder().code(200).body("""{"type":"server-response","rpcId":"r","result":{"ok":true,"value":{"accepted":true}}}""").build())
        val rpc = DshRpc(DshHttp(client.newBuilder().retryOnConnectionFailure(false).build(), endpoint()), DshCredential("a", "b"))
        var retries = 0
        rpc.promptUntilAccepted("s1", "hi", "REQ-1", retryDelayMs = { 0 }, onRetry = { retries++ })
        assertEquals(1, retries)
        val ids = (0 until 2).map {
            val body = DshJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
            body["payload"]!!.jsonObject["args"]!!.jsonObject["request"]!!.jsonObject["requestId"]!!.jsonPrimitive.content
        }
        assertEquals(listOf("REQ-1", "REQ-1"), ids)
    }
}
