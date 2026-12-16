package com.henry.dalapp.dsh

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.File
import java.net.Proxy
import java.util.Collections
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * 连真实 DSH 实例的验证（DSH_REMOTE.md 第 3 节）。默认跳过。
 *
 * 环境变量：
 * - DSH_VERIFY_URL：`dsh web` 打印的 `http://host:port/?token=XXX`，或只有 `http://host:port`（此时必须给 COOKIE）
 * - DSH_VERIFY_COOKIE：可选，已有的 `name=value`
 * - DSH_VERIFY_MODEL：可选，`provider/model`，给新会话选模型
 * - DSH_VERIFY_OUT：可选，结果日志文件
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class LiveDshVerificationTest {
    private val rawUrl = System.getenv("DSH_VERIFY_URL")
    private val log = Collections.synchronizedList(mutableListOf<String>())

    private val client = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private fun note(line: String) {
        println(line)
        log += line
    }

    private fun flushLog(name: String) {
        val out = System.getenv("DSH_VERIFY_OUT") ?: return
        File(out).appendText("\n## $name\n" + log.joinToString("\n") + "\n", Charsets.UTF_8)
        log.clear()
    }

    private fun connect(): LiveConn = runBlocking {
        val parsed = DshEndpoint.parseLoginUrl(rawUrl!!)
        val endpoint = parsed?.first ?: DshEndpoint(rawUrl.trimEnd('/'))
        val http = DshHttp(client, endpoint)
        val credential = System.getenv("DSH_VERIFY_COOKIE")?.let {
            DshCredential(it.substringBefore('='), it.substringAfter('='))
        } ?: http.loginWithToken(parsed!!.second, DshDeviceInfo(model = "Dalapp Verify"))
        val mux = DshMux.connect(client, endpoint, credential)
        withTimeout(10_000) { mux.awaitOpen() }
        LiveConn(DshRpc(http, credential), mux)
    }

    private suspend fun LiveConn.newSessionWithModel(): String {
        val id = createSession()
        System.getenv("DSH_VERIFY_MODEL")?.let { rpc.selectModel(id, DshModelRef(it.substringBefore('/'), it.substringAfter('/'))) }
        return id
    }

    /** 收集 follow 流，直到本次跟随期间实时收到 `turn/end`。 */
    private suspend fun LiveConn.collectTurn(
        sessionId: String,
        timeoutMs: Long = 60_000,
        onFrame: suspend (JsonObject) -> Unit = {},
    ): FollowResult {
        val result = FollowResult()
        withTimeout(timeoutMs) {
            follow(sessionId).takeWhile { frame ->
                val o = frame.jsonObject
                result.accept(o)
                onFrame(o)
                !result.turnEndedLive
            }.collect {}
        }
        return result
    }

    @Test
    fun t1_tokenLoginAndCookie() = runBlocking {
        assumeTrue("未设置 DSH_VERIFY_URL，跳过真实实例验证", rawUrl != null)
        val conn = connect()
        note("登录：cookie=${conn.credential.cookieName.take(24)}…")
        val sessions = conn.listSessions()
        note("鉴权验证：session/list 返回 ${sessions.size} 个会话")
        runCatching { conn.call("deviceHub/list")!!.jsonObject }.onSuccess { devices ->
            note("deviceHub/list: ${devices["devices"]!!.jsonArray.size} 台设备; 本机 kind=" +
                devices["devices"]!!.jsonArray.joinToString { it.jsonObject["kind"]!!.jsonPrimitive.content })
        }.onFailure { e ->
            if (e !is DshHttpException || !e.endpointMissing) throw e
            note("deviceHub/list: 不存在（0.2.x）")
        }
        conn.close()
        flushLog("1 登录")
    }

    @Test
    fun t2_listWorkspacesAndSessions() = runBlocking {
        assumeTrue(rawUrl != null)
        val conn = connect()
        val sessions = conn.listSessions()
        note("session/list: ${sessions.size} 个会话")
        val baseline = withTimeout(10_000) { conn.mux.open("workspace/follow").first() }.jsonObject
        note("workspace/follow 首帧 type=${baseline["type"]!!.jsonPrimitive.content}, 工作区数=" +
            (baseline["value"]?.jsonObject?.get("workspaces")?.let { (it as? JsonObject)?.size ?: it.jsonArray.size } ?: "?"))
        assertEquals("baseline", baseline["type"]!!.jsonPrimitive.content)
        conn.close()
        flushLog("2 工作区与会话列表")
    }

    @Test
    fun t3_promptAndStream() = runBlocking {
        assumeTrue(rawUrl != null)
        val conn = connect()
        val sid = conn.newSessionWithModel()
        val scope = CoroutineScope(Dispatchers.IO)
        val follower = scope.async { conn.collectTurn(sid) }
        delay(500)
        val requestId = conn.prompt(sid, "hello from dalapp verify")
        val result = follower.await()
        note("会话 $sid requestId=$requestId")
        note("assistant-stream 帧：start=${result.streamStarts} chunk=${result.streamChunks} end=${result.streamEnds}")
        note("事件类型：${result.eventTypes.distinct()}")
        note("助手文本：${result.assistantText.take(200)}")
        note("示例 chunk：${result.sampleChunk}")
        assertTrue("应收到流式 chunk", result.streamChunks > 0)
        conn.close()
        flushLog("3 发消息与流式回复")
    }

    @Test
    fun t4_twoClientsSeeEachOther() = runBlocking {
        assumeTrue(rawUrl != null)
        val a = connect()
        val b = connect()
        val sid = a.newSessionWithModel()
        val scope = CoroutineScope(Dispatchers.IO)
        val bSeen = scope.async { b.collectTurn(sid) }
        delay(500)
        a.prompt(sid, "message from client A")
        val bResult = bSeen.await()
        note("B 看到 A 的用户消息：${bResult.userTexts}")
        note("B 看到助手回复：${bResult.assistantText.take(80)}")
        val aSeen = scope.async { a.collectTurn(sid) }
        delay(500)
        b.prompt(sid, "message from client B")
        val aResult = aSeen.await()
        note("A 看到的用户消息：${aResult.userTexts}")
        assertTrue(bResult.userTexts.any { "client A" in it })
        assertTrue(aResult.userTexts.any { "client B" in it })
        a.close(); b.close()
        flushLog("4 两个客户端互相可见")
    }

    @Test
    fun t5_approvalAndQuestion() = runBlocking {
        assumeTrue(rawUrl != null)
        val conn = connect()
        val other = connect()
        val scope = CoroutineScope(Dispatchers.IO)
        val waterfalls = Collections.synchronizedList(mutableListOf<JsonObject>())
        val cancels = Collections.synchronizedList(mutableListOf<String>())
        var clientId = ""
        var otherClientId = ""
        val otherWaterfalls = Collections.synchronizedList(mutableListOf<JsonObject>())
        val otherCancels = Collections.synchronizedList(mutableListOf<String>())
        val ev = scope.launch {
            conn.events().collect { item ->
                val o = item.jsonObject
                when (o["type"]!!.jsonPrimitive.content) {
                    "ready" -> clientId = o["clientId"]!!.jsonPrimitive.content
                    "waterfall" -> {
                        waterfalls += o
                        val event = o["event"]!!.jsonPrimitive.content
                        val eventId = o["eventId"]!!.jsonPrimitive.content
                        note("A 收到 waterfall $event request=${o["request"].toString().take(300)}")
                        val answer: JsonElement = if (event == "approval/request") approvalAnswer(true) else {
                            val q = o["request"]!!.jsonObject["questions"]!!.jsonArray.first().jsonObject
                            val label = q["options"]!!.jsonArray.first().jsonObject["label"]!!.jsonPrimitive.content
                            note("提问结构：${q.toString().take(300)}")
                            buildJsonObject {
                                put("answers", buildJsonArray {
                                    add(buildJsonObject {
                                        put("id", q["id"]!!)
                                        put("selected", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(label)) })
                                    })
                                })
                            }
                        }
                        // 手机端稍等一下再答，让另一个客户端也收到同一请求
                        delay(300)
                        conn.answerEvent(clientId, eventId, answer)
                        note("A 已回答 $eventId -> $answer")
                    }
                    "cancel" -> cancels += o["eventId"]!!.jsonPrimitive.content
                }
            }
        }
        val ev2 = scope.launch {
            other.events().collect { item ->
                val o = item.jsonObject
                when (o["type"]!!.jsonPrimitive.content) {
                    "ready" -> otherClientId = o["clientId"]!!.jsonPrimitive.content
                    "waterfall" -> otherWaterfalls += o
                    "cancel" -> otherCancels += o["eventId"]!!.jsonPrimitive.content
                }
            }
        }
        delay(800)
        note("A clientId=$clientId, B clientId=$otherClientId")

        val sid = conn.newSessionWithModel()
        val follower = scope.async { conn.collectTurn(sid, timeoutMs = 90_000) }
        delay(300)
        conn.prompt(sid, "RUN_TOOL please")
        val r1 = follower.await()
        note("审批回合事件类型：${r1.eventTypes.distinct()}")
        note("审批回合助手文本：${r1.assistantText.take(120)}")

        val follower2 = scope.async { conn.collectTurn(sid, timeoutMs = 90_000) }
        delay(300)
        conn.prompt(sid, "ASK_USER please")
        val r2 = follower2.await()
        note("提问回合事件类型：${r2.eventTypes.distinct()}")
        note("A waterfall 数=${waterfalls.size}, A cancel 数=${cancels.size}; B waterfall 数=${otherWaterfalls.size}, B cancel 数=${otherCancels.size}")
        note("B 收到的请求 id 与 A 相同：${otherWaterfalls.map { it["eventId"] } == waterfalls.map { it["eventId"] }}")
        note("B 收到的 cancel（因 A 已答）：${otherCancels.size}")
        // 迟到回答：B 再回答 A 已答过的请求
        waterfalls.firstOrNull()?.let { w ->
            val late = runCatching { other.answerEvent(otherClientId, w["eventId"]!!.jsonPrimitive.content, approvalAnswer(false)) }
            note("B 迟到回答：${late.exceptionOrNull()?.message ?: "接受但不生效（无报错）"}")
        }
        ev.cancelAndJoin(); ev2.cancelAndJoin()
        conn.close(); other.close()
        flushLog("5 审批与提问")
        assertTrue("应收到审批请求", waterfalls.any { it["event"]!!.jsonPrimitive.content == "approval/request" })
    }

    @Test
    fun t6_disconnectAndRecover() = runBlocking {
        assumeTrue(rawUrl != null)
        val conn = connect()
        val sid = conn.newSessionWithModel()
        val requestId = UUID.randomUUID().toString()
        val scope = CoroutineScope(Dispatchers.IO)
        val partial = FollowResult()
        val job = scope.launch {
            runCatching { conn.follow(sid).collect { partial.accept(it.jsonObject) } }
        }
        delay(300)
        conn.prompt(sid, "SLOW please", requestId)
        delay(4_000)
        note("断开前已收到 chunk=${partial.streamChunks}")
        // 模拟手机断网 / App 被杀：直接关掉物理连接
        conn.mux.close()
        job.cancelAndJoin()
        // 同一个 requestId 重发一次，模拟"结果未知时的重试"
        val retry = runCatching { conn.prompt(sid, "SLOW please", requestId) }
        note("同 requestId 重试：${retry.exceptionOrNull()?.message ?: "accepted"}")
        delay(8_000)
        val stillRunning = conn.listSessions().first { it.sessionId == sid }.running
        note("断开 8 秒后 DSH 仍在执行：$stillRunning")

        // 重新连接，重新 follow：应先收到完整快照
        val again = connect()
        var snapshotRecords = 0
        var snapshotStreamChunks = 0
        val resumed = again.collectTurn(sid, timeoutMs = 60_000) { frame ->
            if (frame["type"]?.jsonPrimitive?.content == "snapshot") {
                snapshotRecords = (frame["records"]?.jsonArray?.size ?: 0)
                snapshotStreamChunks = frame["assistantStream"]?.jsonObject?.get("activeAttempt")
                    ?.jsonObject?.get("stream")?.jsonArray?.size ?: 0
            }
        }
        note("重连快照：records=$snapshotRecords, 进行中流的已有片段=$snapshotStreamChunks")
        note("恢复后助手全文：${resumed.assistantText.take(400)}")
        val userMessages = resumed.userTexts.count { "SLOW" in it }
        note("同 requestId 的用户消息条数：$userMessages")
        assertEquals("同一 requestId 不应产生两条用户消息", 1, userMessages)
        assertTrue("恢复后应拿到完整回复", "part40" in resumed.assistantText)
        again.close()
        flushLog("6 断线与恢复")
    }

    @Test
    fun t7_capabilityProbe() = runBlocking {
        assumeTrue(rawUrl != null)
        val conn = connect()
        val probes = listOf(
            "schedule/create", "schedule/list", "goals/create", "fileUploads/upload", "workspaceFiles/read",
            "workspaceFiles/write", "notifications/register", "approval/list", "permissionPresets/set",
            "deviceHub/list", "remoteConnection/create", "terminal/list", "job/kill",
        )
        for (p in probes) {
            val r = runCatching { conn.call(p, JsonObject(emptyMap())) }
            val e = r.exceptionOrNull()
            val verdict = when {
                e is DshHttpException && e.endpointMissing -> "不存在(404)"
                e is DshRemoteException -> "存在（${e.code}）"
                e != null -> "存在？${e.message?.take(60)}"
                else -> "存在（调用成功）"
            }
            note("$p: $verdict")
        }
        conn.close()
        flushLog("7 能力探测")
    }

    /** App 用到、且不同 DSH 版本接口名不同的两处：模型列表、向前翻历史。 */
    @Test
    fun t8_modelCatalogAndOlderHistory() = runBlocking {
        assumeTrue(rawUrl != null)
        val conn = connect()
        val catalog = conn.rpc.modelCatalog()
        note("模型列表：${catalog.groups.sumOf { it.models.size }} 个模型，默认 ${catalog.default}")
        assertTrue("应至少有一个模型", catalog.groups.any { it.models.isNotEmpty() })

        val sid = conn.newSessionWithModel()
        repeat(2) { i ->
            val scope = CoroutineScope(Dispatchers.IO)
            val turn = scope.async { conn.collectTurn(sid) }
            delay(500)
            conn.prompt(sid, "history page $i")
            turn.await()
        }
        val snapshot = withTimeout(10_000) { conn.follow(sid).first() }.jsonObject
        val newest = recordEvents(snapshot["records"]).last()["seq"]!!.jsonPrimitive.long
        val page = conn.rpc.historyPage(sid, beforeSeq = newest, maxMessages = 1)
        val seqs = page.records.map { it["seq"]!!.jsonPrimitive.long }
        note("从 seq=$newest 往前翻一页：${seqs.size} 个事件（${seqs.firstOrNull()}..${seqs.lastOrNull()}），hasMore=${page.hasMore}")
        assertTrue("应翻到更早的事件", seqs.isNotEmpty() && seqs.all { it < newest })
        assertTrue("只要一条消息时应还有更早的", page.hasMore)
        conn.close()
        flushLog("8 模型列表与翻页")
    }
}

/** 验证用的原始连接：直接用一条 mux，方便模拟「关掉物理连接」。App 里用的是会自动重连的 [DshLink]。 */
class LiveConn(val rpc: DshRpc, val mux: DshMux) {
    val credential get() = rpc.credential
    suspend fun call(endpoint: String, args: JsonObject = JsonObject(emptyMap())) = rpc.call(endpoint, args)
    suspend fun listSessions() = rpc.listSessions()
    suspend fun createSession() = rpc.createSession()
    suspend fun prompt(sessionId: String, text: String, requestId: String = UUID.randomUUID().toString()) =
        rpc.prompt(sessionId, text, requestId)
    suspend fun answerEvent(clientId: String, eventId: String, value: JsonElement) = rpc.answerEvent(clientId, eventId, value)
    fun follow(sessionId: String) = mux.open("session/follow", buildJsonObject {
        put("request", buildJsonObject {
            put("address", sessionAddress(sessionId)); put("assistantStream", true)
        })
    })
    fun events() = mux.open("\$events")
    fun close() = mux.close()
}

/** follow 帧里的持久事件（快照 records 与单独的 event 帧）。 */
private fun followEvents(frame: JsonObject): List<JsonObject> = when (frame["type"]?.jsonPrimitive?.content) {
    "snapshot" -> recordEvents(frame["records"])
    "event" -> listOfNotNull(frame["event"] as? JsonObject)
    else -> emptyList()
}

/** 从 follow 帧里累计出验证所需的信息。 */
class FollowResult {
    val seenSeqs = mutableSetOf<Long>()
    val eventTypes = mutableListOf<String>()
    val userTexts = mutableListOf<String>()
    var assistantText = ""
    var streamStarts = 0
    var streamChunks = 0
    var streamEnds = 0
    var sampleChunk: String? = null
    var turnEndedLive = false
    private var sawSnapshot = false

    fun accept(frame: JsonObject) {
        val live = frame["type"]?.jsonPrimitive?.content == "event"
        when (frame["type"]?.jsonPrimitive?.content) {
            "snapshot" -> sawSnapshot = true
            "assistant-stream" -> {
                val f = frame["frame"]!!.jsonObject
                when (f["type"]!!.jsonPrimitive.content) {
                    "start" -> streamStarts++
                    "chunk" -> { streamChunks++; if (sampleChunk == null) sampleChunk = f["chunk"].toString().take(300) }
                    "end" -> streamEnds++
                }
            }
        }
        for (event in followEvents(frame)) {
            val seq = event["seq"]!!.jsonPrimitive.long
            if (!seenSeqs.add(seq)) continue
            val type = event["type"]!!.jsonPrimitive.content
            eventTypes += type
            val data = event["data"] as? JsonObject
            when (type) {
                // 只算真正来自用户（RPC）的消息，系统提醒也是 user/message 但 source 不是 user
                "user/message" -> if ((data?.get("source") as? JsonObject)?.get("kind")?.jsonPrimitive?.content == "user") {
                    userTexts += collectText(data["content"])
                }
                "assistant/message" -> assistantText += collectText((data?.get("message") as? JsonObject)?.get("content"))
                "turn/end" -> if (live) turnEndedLive = true
            }
        }
    }

    private fun collectText(e: JsonElement?): String = when (e) {
        null -> ""
        is JsonObject -> {
            val t = e["text"]
            if (t is kotlinx.serialization.json.JsonPrimitive && t.isString && e["type"]?.jsonPrimitive?.content in setOf("text", null)) t.content
            else e.entries.filter { it.key != "thinking" && it.key != "signature" }.joinToString("") { collectText(it.value) }
        }
        is kotlinx.serialization.json.JsonArray -> e.joinToString("") { collectText(it) }
        else -> ""
    }
}
