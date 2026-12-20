package com.henry.dalapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteTaskEventsTest {
    @Test fun onlyNewHostConfirmedTurnEndsNotify() {
        val events = RemoteTaskEvents()
        assertTrue(events.receive(completion("changed", "a", 7)).isEmpty())
        events.receive("""{"type":"baseline"}""")
        assertTrue(events.receive(completion("baseline-record", "a", 7)).isEmpty())
        assertTrue(events.receive(completion("changed", "a", 7)).isEmpty())
        assertTrue(events.receive("""{"type":"api-session/status","sessionId":"a","running":false}""").isEmpty())
        assertEquals(listOf(post("a", TaskNoticeKind.REMOTE_ENDED, "8")), events.receive(completion("changed", "a", 8)))
        assertEquals(listOf(post("b", TaskNoticeKind.REMOTE_ERROR, "1")), events.receive(completion("changed", "b", 1, failed = true)))
        assertTrue(events.receive(completion("changed", "a", 8)).isEmpty())
        assertEquals(listOf(RemoteTaskNoticeChange.Unobserved(null)), events.receive("""{"type":"disconnected"}"""))
        assertTrue(events.receive(completion("changed", "a", 9)).isEmpty())
        events.receive("""{"type":"baseline"}""")
        assertTrue(events.receive(completion("baseline-record", "a", 9)).isEmpty())
        assertTrue(events.receive(completion("changed", "a", 9)).isEmpty())
        assertEquals(listOf(post("a", TaskNoticeKind.REMOTE_ENDED, "10")), events.receive(completion("changed", "a", 10)))
    }

    @Test fun pendingKindsUseStableIndependentSlotsAndClearOnConfirmedAbsence() {
        val events = RemoteTaskEvents()
        val approval = post("a", TaskNoticeKind.APPROVAL, "current")
        val input = post("a", TaskNoticeKind.INPUT, "current")
        assertEquals(listOf(approval, input), events.receive("""{"type":"pending","sessionId":"a","pending":["approval","question","other"]}"""))
        assertEquals(listOf(RemoteTaskNoticeChange.Dismiss(approval.notice), input),
            events.receive("""{"type":"pending","sessionId":"a","pending":["question"]}"""))
        assertEquals(listOf(RemoteTaskNoticeChange.Dismiss(approval.notice), RemoteTaskNoticeChange.Dismiss(input.notice)),
            events.receive("""{"type":"pending","sessionId":"a","pending":[]}"""))
    }

    @Test fun losingObservationDoesNotConfirmAnAnswerOrClearDeduplication() {
        val events = RemoteTaskEvents()
        assertEquals(listOf(RemoteTaskNoticeChange.Unobserved("a")),
            events.receive("""{"type":"unobserved","sessionId":"a"}"""))
        assertTrue(events.receive("""{"type":"unobserved","sessionId":""}""").isEmpty())
        assertTrue(events.receive("""{"type":"pending","sessionId":"a","pending":[null]}""").isEmpty())
        assertTrue(events.receive("""{"type":"pending","sessionId":"a","pending":["approval",true]}""").isEmpty())
    }

    @Test fun rejectsMissingAndMisTypedProtocolFacts() {
        val events = RemoteTaskEvents()
        events.receive("""{"type":"baseline"}""")
        assertTrue(events.receive("""{"type":"changed","sessionId":"a","turn":8}""").isEmpty())
        assertTrue(events.receive("""{"type":"changed","sessionId":"a","turn":"8","failed":false}""").isEmpty())
        assertTrue(events.receive("""{"type":"pending","sessionId":5,"pending":["approval"]}""").isEmpty())
        assertTrue(events.receive("""{"type":"pending","sessionId":"a b","pending":["approval"]}""").isEmpty())
        assertTrue(events.receive("""{"type":"pending","sessionId":"a","pending":null}""").isEmpty())
    }

    @Test fun clickSignatureBindsDeviceSessionAndNotification() {
        val key = ByteArray(32) { it.toByte() }
        val remote = TaskNotificationTarget.Remote("a".repeat(64), "session-a")
        val signature = taskClickSignature(key, "notice-a", remote)
        assertEquals(signature, taskClickSignature(key.copyOf(), "notice-a", remote.copy()))
        assertTrue(signature != taskClickSignature(key, "notice-b", remote))
        assertTrue(signature != taskClickSignature(key, "notice-a", remote.copy(sessionId = "session-b")))
        assertTrue(signature != taskClickSignature(key, "notice-a", remote.copy(deviceKey = "b".repeat(64))))
        assertTrue(signature != taskClickSignature(key, "notice-a", TaskNotificationTarget.Local(remote.sessionId)))
    }

    private fun completion(type: String, session: String, turn: Int, failed: Boolean = false) =
        """{"type":"$type","sessionId":"$session","turn":$turn,"failed":$failed}"""

    private fun post(session: String, kind: TaskNoticeKind, id: String) =
        RemoteTaskNoticeChange.Post(RemoteTaskNotice(session, kind, id))
}
