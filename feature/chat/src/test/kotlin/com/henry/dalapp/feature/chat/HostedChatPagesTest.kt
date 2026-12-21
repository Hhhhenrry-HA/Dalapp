package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostHistoryReply
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostWire
import org.junit.Assert.*
import org.junit.Test

class HostedChatPagesTest {
    private val request = HostRequest("chat", assistantId = "assistant")
    private val assistant = HostAssistant(request.assistantId, "Assistant", "model")
    private fun message(sequence: Long) = AgentMessage("m$sequence", MessageRole.ASSISTANT)
    private fun page(first: Long, last: Long, later: Boolean = false, token: String = "token") = HostReply(
        true, assistants = listOf(assistant), messages = (first..last).map { message(it) },
        firstSequence = first, lastSequence = last, hasEarlier = first > 1, hasLater = later, changeToken = token,
    )
    private fun latest(reply: HostReply) = HostedChatPages().acceptTail(reply, assistant.id, latest = true)
    private fun HostedChatPages.ids() = history.map { it.row.id }

    @Test fun emptyChatSubscribesFromZeroWithoutCountingItsDraft() {
        val draft = message(1).copy(isStreaming = true)
        val empty = latest(HostReply(true, assistants = listOf(assistant), changeToken = "empty", draft = draft))
        assertTrue(empty.history.isEmpty())
        assertEquals(draft, empty.head?.draft?.row)
        assertEquals(request.copy(after = 0, changeToken = "empty", waitMillis = HostWire.MAX_WAIT_MILLIS),
            empty.tailRequest(request, latest = false, subscribe = true))
    }

    @Test fun reconnectContinuesTheConfirmedPrefixWithoutApplyingIntermediateActionState() {
        val original = latest(page(3, 4, token = "original").copy(draft = message(6)))
        val waiting = assistant.copy(active = HostRun("run", "APPROVAL", approvalId = "approval"))
        val partial = original.acceptTail(
            page(5, 6, later = true, token = "ignore").copy(assistants = listOf(waiting), draft = message(8)),
            assistant.id, latest = false,
        )
        assertEquals(listOf("m3", "m4", "m5", "m6"), partial.ids())
        assertEquals(original.head, partial.head)
        assertEquals(request.copy(after = 6), partial.tailRequest(request, latest = false, subscribe = false))
        val caughtUp = partial.acceptTail(
            page(7, 7, token = "final").copy(assistants = listOf(waiting), draft = message(8)), assistant.id, latest = false,
        )
        assertFalse(caughtUp.hasLater)
        assertEquals(7L, caughtUp.last)
        assertEquals(waiting, caughtUp.head?.assistant)
        assertEquals("m8", caughtUp.head?.draft?.row?.id)
        assertEquals("final", caughtUp.tailRequest(request, latest = false, subscribe = true).changeToken)
    }

    @Test fun olderHistoryMustBeAdjacentAndMustNotReplaceTheHead() {
        val loaded = latest(page(5, 7).copy(draft = message(8)))
        val older = loaded.prepend(page(1, 4).copy(draft = message(100), changeToken = "older"))
        assertEquals((1..7).map { "m$it" }, older.ids())
        assertFalse(older.hasEarlier)
        assertEquals(loaded.head, older.head)
        assertEquals(loaded.last, older.last)
        assertThrows(IllegalStateException::class.java) { loaded.prepend(page(1, 3)) }
        assertThrows(IllegalStateException::class.java) { loaded.prepend(page(1, 4).copy(lastSequence = 5)) }
        assertThrows(IllegalStateException::class.java) { loaded.prepend(page(1, 4).copy(assistants = listOf(assistant.copy(id = "other")))) }
    }

    @Test fun repeatedOrGappedDeltaCannotAdvanceTheCursorAndLatestCanReplaceTheWindow() {
        val loaded = latest(page(5, 7))
        assertThrows(IllegalStateException::class.java) { loaded.acceptTail(page(7, 8), assistant.id, latest = false) }
        assertThrows(IllegalStateException::class.java) { loaded.acceptTail(page(9, 10), assistant.id, latest = false) }
        assertEquals(7L, loaded.last)
        val reset = loaded.acceptTail(page(1, 2), assistant.id, latest = true)
        assertEquals(listOf("m1", "m2"), reset.ids())
        assertEquals(2L, reset.last)
    }
    @Test fun rewrittenHistoryRequiresAResetAndLocateProvidesAValidDeltaHead() {
        val old = HostHistoryReply("before", versionQuestions = listOf("m3"))
        val rewritten = HostHistoryReply("after", versionQuestions = listOf("m4"))
        val loaded = latest(page(3, 4).copy(history = old))
        assertEquals("before", loaded.tailRequest(request, latest = false, subscribe = true).history?.epoch)
        assertEquals("before", loaded.readEarlierRequest(request).history?.epoch)
        assertThrows(IllegalStateException::class.java) {
            loaded.acceptTail(page(5, 6).copy(history = rewritten), assistant.id, latest = false)
        }
        assertThrows(IllegalStateException::class.java) { loaded.prepend(page(1, 2).copy(history = rewritten)) }
        val found = loaded.acceptLocated(page(2, 4, later = true).copy(history = rewritten), assistant.id, "m4")
        assertTrue(found.hasLater)
        assertEquals("after", found.tailRequest(request, latest = false, subscribe = false).history?.epoch)
        assertEquals(setOf("m4"), found.versionQuestions)
        assertEquals(assistant, found.head?.assistant)
    }

    @Test fun hostedMediaKeepsTheTranscriptAndNeverUsesAServerPath() {
        val voice = MessageAttachment(name = "voice.mp3", mimeType = "audio/mpeg", localPath = "", sizeBytes = 1024, transcript = "你好")
        val image = MessageAttachment(name = "picture.png", mimeType = "image/png", localPath = "", sizeBytes = 4096, kind = AttachmentKind.IMAGE)
        val opaque = MessageAttachment(name = "notes.txt", mimeType = "text/plain", localPath = "")
        val oldImage = image.copy(id = "old-image", localPath = "/not-a-device-path.png")
        val row = message(1).copy(attachments = listOf(voice, image, opaque, oldImage), providerPayloadJson = "hidden")
        val receipt = row.copy(role = MessageRole.TOOL)
        val step = ToolStep(message(2), null, receipt, com.henry.dalapp.agent.ToolOutcomeStatus.SUCCEEDED)
        assertEquals(listOf(voice, image), ToolActivity(listOf(step, step), 1).hostedMedia)
        val projected = HostedMessage.from(row)
        assertEquals(listOf(voice, image), projected.row.attachments)
        assertEquals("你好", projected.row.attachments.first().transcript)
        assertTrue(projected.hasAttachments)
        val document = opaque.copy(sizeBytes = 48, kind = AttachmentKind.TEXT_DOCUMENT)
        val user = HostedMessage.from(row.copy(role = MessageRole.USER, attachments = listOf(document, oldImage)))
        assertEquals(listOf(document), user.row.attachments)
        assertTrue(user.hasAttachments)
        assertNull(projected.row.providerPayloadJson)
        assertFalse(HostedMessage.from(row.copy(attachments = listOf(voice))).hasAttachments)
        assertTrue(voice.copy(mimeType = "audio/wav").isVoiceMessage)
        assertFalse(voice.copy(mimeType = "audio/ogg").isVoiceMessage)
    }

    @Test fun autoReadingUsesOnlyNewCommittedAnswerTextAndNeverDraftsOrOlderPages() {
        val old = message(2).copy(content = "Older answer")
        val committed = message(3).copy(content = "")
        val newTool = message(4).copy(role = MessageRole.TOOL, content = "tool result")
        val draft = message(5).copy(content = "Draft", isStreaming = true)
        val loaded = latest(page(2, 4).copy(messages = listOf(old, committed, newTool), draft = draft))
        val older = loaded.prepend(page(1, 1).copy(messages = listOf(message(1).copy(content = "History"))))
        fun text(row: AgentMessage) = if (row.id == committed.id) "Delivered text" else row.content
        assertEquals(committed to "Delivered text", hostedAutoRead(older, 2L, ::text))
        assertNull(hostedAutoRead(older, 3L, ::text))
        assertNull(hostedAutoRead(older, loaded.last, ::text))
    }
}
