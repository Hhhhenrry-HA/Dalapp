package com.henry.dalapp.dsh

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 会话记录与待回答请求的归并。帧取自 2026-12-12 对 DSH v0.3.0-alpha.1 的实测（字段原样，内容精简）。 */
class DshTranscriptTest {
    private fun obj(text: String): JsonObject = DshJson.parseToJsonElement(text).jsonObject

    private fun event(json: String) = obj("""{"type":"event","event":$json}""")

    private val userHello = """{"type":"user/message","seq":9,"time":1,"data":{"content":[{"type":"text","text":"hello"}],"source":{"kind":"user","rpcId":"REQ-1"},"role":"user","id":"u1"},"surfaceOp":"append"}"""
    private val systemReminder = """{"type":"user/message","seq":8,"time":1,"data":{"content":[{"type":"text","text":"<time>"}],"source":{"kind":"time-context"},"role":"user","id":"u0"},"surfaceOp":"append"}"""
    private val assistantHello = """{"type":"assistant/message","seq":17,"time":2,"data":{"turn":1,"step":1,"message":{"role":"assistant","content":[{"type":"reasoning","text":"think"},{"type":"text","text":"Hello from mock model: hello"}],"source":{"kind":"model","provider":"mock","model":"mock-1"},"id":"a1"}},"surfaceOp":"append"}"""

    private fun snapshot(records: String, hasMore: Boolean = false, extra: String = "") = obj(
        """{"type":"snapshot","header":{"id":"s1"},"cursor":20,"hasMore":$hasMore,"records":[$records],
           "projections":{"asOfSeq":3,"values":{"title":"Greeting","modelSelection":{"lastUsed":null,"next":{"provider":"mock","model":"mock-1"}}}}$extra}""",
    )

    @Test
    fun snapshotKeepsOnlyUserVisibleMessages() {
        val t = DshTranscript()
        t.apply(snapshot("""{"type":"event","event":$systemReminder},{"type":"event","event":$userHello},{"type":"event","event":$assistantHello}"""))
        val view = t.view()
        assertTrue(view.loaded)
        assertEquals("Greeting", view.title)
        assertEquals(DshModelRef("mock", "mock-1"), view.nextModel)
        val (user, assistant) = view.entries
        assertEquals(DshEntry.User(9, "hello", "REQ-1"), user)
        assistant as DshEntry.Assistant
        assertEquals("Hello from mock model: hello", assistant.text)
        assertEquals("think", assistant.reasoning)
        assertEquals("mock-1", assistant.model)
        assertEquals(setOf("REQ-1"), view.seenRequestIds)
    }

    @Test
    fun duplicateEventsAfterResubscribeAreIgnored() {
        val t = DshTranscript()
        t.apply(snapshot("""{"type":"event","event":$userHello}"""))
        assertFalse("快照里已有的事件再来一次不改变视图", t.apply(event(userHello)))
        assertTrue(t.apply(event(assistantHello)))
        // 重连：新快照同时包含两条
        t.apply(snapshot("""{"type":"event","event":$userHello},{"type":"event","event":$assistantHello}"""))
        assertEquals(2, t.view().entries.size)
    }

    @Test
    fun liveStreamIsReplacedByCommittedMessage() {
        val t = DshTranscript()
        t.apply(snapshot("""{"type":"event","event":$userHello}"""))
        t.apply(obj("""{"type":"assistant-stream","frame":{"type":"start","attemptId":"A1","revision":1,"turn":1,"step":1,"startedAfterSeq":14}}"""))
        t.apply(obj("""{"type":"assistant-stream","frame":{"type":"chunk","attemptId":"A1","revision":2,"index":0,"time":1,"chunk":{"type":"block-start","index":0,"blockType":"text"}}}"""))
        t.apply(obj("""{"type":"assistant-stream","frame":{"type":"chunk","attemptId":"A1","revision":3,"index":1,"time":1,"chunk":{"type":"text-delta","index":0,"text":"Hello "}}}"""))
        // 重复帧（同 index）丢弃
        t.apply(obj("""{"type":"assistant-stream","frame":{"type":"chunk","attemptId":"A1","revision":3,"index":1,"time":1,"chunk":{"type":"text-delta","index":0,"text":"Hello "}}}"""))
        t.apply(obj("""{"type":"assistant-stream","frame":{"type":"chunk","attemptId":"A1","revision":4,"index":2,"time":1,"chunk":{"type":"text-delta","index":0,"text":"from"}}}"""))
        val live = t.view().entries.last() as DshEntry.Assistant
        assertTrue(live.live)
        assertEquals("Hello from", live.text)

        t.apply(event(assistantHello))
        val entries = t.view().entries
        assertEquals(2, entries.size)
        assertFalse((entries.last() as DshEntry.Assistant).live)
    }

    @Test
    fun reconnectSnapshotRestoresInProgressStream() {
        val t = DshTranscript()
        t.apply(snapshot(
            """{"type":"event","event":$userHello}""",
            extra = ""","assistantStream":{"revision":7,"activeAttempt":{"attemptId":"A1","startedAfterSeq":14,"turn":1,"step":1,"nextIndex":3,
                "stream":[{"type":"chunk","time":1,"chunk":{"type":"block-start","index":0,"blockType":"text"}},{"type":"text-chunks","time0":1,"index":0,"dt":[1],"texts":["part1 ","part2 "]}]}}""",
        ))
        assertEquals("part1 part2 ", (t.view().entries.last() as DshEntry.Assistant).text)
        t.apply(obj("""{"type":"assistant-stream","frame":{"type":"chunk","attemptId":"A1","revision":8,"index":3,"time":1,"chunk":{"type":"text-delta","index":0,"text":"part3"}}}"""))
        assertEquals("part1 part2 part3", (t.view().entries.last() as DshEntry.Assistant).text)
    }

    @Test
    fun toolCallResultAndApprovalAreLinked() {
        val t = DshTranscript()
        t.apply(snapshot(""))
        t.apply(event("""{"type":"assistant/message","seq":26,"time":1,"data":{"message":{"role":"assistant","content":[{"type":"tool-call","id":"call_5","name":"pwsh","arguments":"{}"}],"source":{"kind":"model","provider":"mock","model":"mock-1"},"id":"a2"}},"surfaceOp":"append"}"""))
        t.apply(event("""{"type":"approval/asked","seq":28,"time":1,"data":{"id":"ap1","toolName":"pwsh","callId":"call_5","reason":"x"}}"""))
        assertEquals(DshApproval.ASKED, t.view().approvals["call_5"])
        t.apply(event("""{"type":"approval/decided","seq":29,"time":1,"data":{"id":"ap1","outcome":"allowed-once"}}"""))
        t.apply(event("""{"type":"tool/result","seq":32,"time":1,"data":{"message":{"role":"tool","toolCallId":"call_5","content":[{"type":"text","text":"done"}],"isError":false,"id":"r1"}},"surfaceOp":"append"}"""))
        val view = t.view()
        assertEquals(DshApproval.ALLOWED, view.approvals["call_5"])
        assertEquals(DshToolResult("done", false), view.toolResults["call_5"])
        assertEquals(listOf(DshToolCall("call_5", "pwsh", "{}")), (view.entries.single() as DshEntry.Assistant).toolCalls)
    }

    @Test
    fun abnormalTurnEndIsShownCompletedIsNot() {
        val t = DshTranscript()
        t.apply(snapshot(""))
        t.apply(event("""{"type":"turn/end","seq":19,"time":1,"data":{"turn":1,"reason":{"kind":"completed"}}}"""))
        t.apply(event("""{"type":"turn/end","seq":40,"time":1,"data":{"turn":2,"reason":{"kind":"aborted","reason":{}}}}"""))
        assertEquals(listOf(DshEntry.TurnEnded(40, DshTurnEndReason.ABORTED, null)), t.view().entries)
    }

    @Test
    fun olderPagePrependsAndDisjointSnapshotReplaces() {
        val t = DshTranscript()
        t.apply(snapshot("""{"type":"event","event":$assistantHello}""", hasMore = true))
        assertTrue(t.view().hasOlder)
        assertEquals(17L, t.oldestSeq)
        t.prepend(DshHistoryPage(listOf(obj(userHello)), hasMore = false))
        assertEquals(listOf(9L, 17L), t.view().entries.map { it.seq })
        assertFalse(t.view().hasOlder)

        // 断线很久，新快照与本地记录之间有缺口：整体换成新快照
        val far = """{"type":"user/message","seq":500,"time":1,"data":{"content":[{"type":"text","text":"later"}],"source":{"kind":"user"},"role":"user","id":"u9"},"surfaceOp":"append"}"""
        t.apply(snapshot("""{"type":"event","event":$far}""", hasMore = true))
        assertEquals(listOf(500L), t.view().entries.map { it.seq })
        assertTrue(t.view().hasOlder)
    }

    @Test
    fun eventsStateTracksWaterfallsCancelAndReconnect() {
        var s = DshEventsState()
        s = s.reduce(obj("""{"type":"ready","clientId":"c1"}"""), "zh")
        s = s.reduce(obj("""{"type":"waterfall","event":"approval/request","eventId":"e1","agentId":"s1","request":{"toolName":"pwsh","callId":"call_5","reason":"raw","displayReason":{"en":"Allow","zh":"允许"}}}"""), "zh")
        s = s.reduce(obj("""{"type":"waterfall","event":"user-questions/request","eventId":"e2","agentId":"s1","request":{"questions":[{"id":"color","question":"Pick a color","header":"Color","options":[{"label":"Red","description":"red"},{"label":"Blue"}]}]}}"""), "zh")
        s = s.reduce(obj("""{"type":"emit","event":"api-session/status","args":["s1",true]}"""), "zh")
        assertEquals("c1", s.clientId)
        assertEquals(true, s.running["s1"])
        val approval = s.pending[0] as DshPending.Approval
        assertEquals("允许", approval.reason)
        assertEquals("call_5", approval.callId)
        val q = (s.pending[1] as DshPending.Questions).questions.single()
        assertEquals(listOf("Red", "Blue"), q.options.map { it.label })
        assertNull(q.options[1].description)

        s = s.reduce(obj("""{"type":"cancel","eventId":"e1"}"""), "zh")
        assertEquals(listOf("e2"), s.pending.map { it.eventId })

        // 重连：新 ready 作废旧请求与运行状态（断线期间的状态变化不补发，旧值可能已过时）
        s = s.reduce(obj("""{"type":"ready","clientId":"c2"}"""), "zh")
        assertEquals("c2", s.clientId)
        assertTrue(s.pending.isEmpty())
        assertTrue(s.running.isEmpty())
    }

    @Test
    fun answerShapesMatchProtocol() {
        assertEquals("\"allowed-once\"", approvalAnswer(true).toString())
        assertEquals("\"rejected\"", approvalAnswer(false).toString())
        assertEquals(
            """{"answers":[{"id":"color","selected":["Red"]},{"id":"why","selected":[],"custom":"because"}]}""",
            questionsAnswer(listOf(DshQuestionAnswer("color", listOf("Red"), null), DshQuestionAnswer("why", emptyList(), "because"))).toString(),
        )
    }
}
