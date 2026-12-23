package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64
import java.util.UUID

class ServerGroupAttachmentsTest {
    @get:Rule val folder = TemporaryFolder()
    private fun uuid() = UUID.randomUUID().toString()
    private val key = HostedId(uuid(), uuid())
    private val owner = key.assistant
    private val run = HostRun(uuid(), "RUNNING", groupId = uuid())
    private val me = GroupMember(key.key, "Reviewer", "VPS")
    private val prior = GroupEvent(sender = me, attachmentNames = listOf("skip", "report.bin"))
    private val trigger = GroupEvent(mentions = listOf(me.id))
    private val group = GroupInput(GroupThread(run.groupId, listOf(GroupEvent(profile = GroupProfile("Team", listOf(me))), prior, trigger)), me.id, trigger.id)
    private fun response(answer: HostGroupAttachmentAnswer) = HostRequest(HOST_GROUP_ATTACHMENT, key.server,
        assistantId = owner, runId = run.id, groupId = run.groupId, groupAttachment = answer)

    @Test fun oneTicketAcceptsOnlyTheExpectedCompletedUploadAndOutlivesTheOrphanSweep() = runTest {
        var time = 1_000_000L
        val uploads = ServerUploads(folder.newFolder().toPath()) { time }
        val files = ServerGroupAttachments(owner, run, group, uploads, Mutex()) {}
        assertNull(files.load(uuid(), 1))
        assertNull(files.load(prior.id, 3))
        assertNull(files.request)
        val loaded = async(start = CoroutineStart.UNDISPATCHED) { files.load(prior.id, 2) }
        val ticket = checkNotNull(files.request)
        assertEquals(prior.id, ticket.messageId)
        assertEquals(2, ticket.index)
        assertTrue(ticket.validFor(run.id))
        val bytes = ByteArray(310_000) { (it % 199).toByte() }
        val ref = HostAttachmentRef(uuid(), "report.bin", "application/octet-stream", bytes.size.toLong(), bytes.inputStream().use(::uploadDigest))
        val answer = HostGroupAttachmentAnswer(ticket.transferId, file = ref)
        val req = response(answer)
        assertTrue(validGroupRequest(req))
        assertFalse(validGroupRequest(req.copy(action = "approve")))
        assertFalse(validGroupRequest(req.copy(groupId = "")))
        assertFalse(validGroupRequest(req.copy(attachments = listOf(ref))))
        assertFalse(validGroupRequest(response(answer.copy(failure = GroupAttachmentFailure.DECLINED))))
        assertFalse(files.answer(req.copy(groupId = uuid())).ok)
        assertFalse(files.answer(req.copy(assistantId = uuid())).ok)
        assertFalse(files.answer(req.copy(runId = uuid())).ok)
        assertFalse(files.answer(response(answer.copy(transferId = uuid()))).ok)
        assertFalse(files.answer(req).ok)
        val upload = HostUpload(ref, data = Base64.getEncoder().encodeToString(bytes))
        assertTrue(checkNotNull(uploads.receive(owner, ticket.transferId, upload)).complete)
        assertFalse(files.answer(response(answer.copy(file = ref.copy(name = "skip")))).ok)
        assertTrue(files.answer(req).ok)
        assertFalse(files.answer(req).ok)
        val file = checkNotNull(loaded.await())
        assertNull(files.request)
        assertEquals("", file.localPath)
        time += 2 * 60 * 60 * 1000L
        uploads.sweepIfDue()
        assertArrayEquals(bytes, TurnAttachmentTool(listOf(file), read = { f, offset, size -> files.read(f, offset, size) }).workingCopy(file.id))
        files.close()
        assertNull(files.read(file, 0, 1))
        assertNull(uploads.resolve(owner, ticket.transferId, listOf(ref)))
    }

    @Test fun declinedUploadStopsReaskingAndCannotHideOriginalInput() = runTest {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val original = MessageAttachment(name = "question.txt", mimeType = "text/plain", localPath = "")
            val files = ServerGroupAttachments(owner, run, group, store.uploads, Mutex()) {}
            val reader = checkNotNull(store.turnAttachmentTool(owner, run, listOf(original), group, files))
            val args = buildJsonObject { put("message_id", prior.id); put("index", 1) }
            val load = async(start = CoroutineStart.UNDISPATCHED) { reader.execute(args) }
            val failure = HostGroupAttachmentAnswer(checkNotNull(files.request).transferId, failure = GroupAttachmentFailure.DECLINED)
            assertTrue(files.answer(response(failure)).ok)
            assertEquals(ToolOutcomeStatus.FAILED, load.await().status)
            assertEquals(ToolOutcomeStatus.FAILED, reader.execute(args).status)
            assertNull(files.request)
            assertEquals(original, reader.source(original.id))
            files.close()
        }
    }
}
