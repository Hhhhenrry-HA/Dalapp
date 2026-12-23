package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.*
import com.henry.dalapp.storage.AttachmentStore
import com.henry.dalapp.storage.PendingGroupRun
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class RemoteGroupAttachmentTest {
    @get:Rule val folder = TemporaryFolder()
    private fun id() = UUID.randomUUID().toString()

    @Test fun authorizationIsPerEventAndMemberAndConsentCannotFollowChangedFiles() = runTest {
        val member = GroupMember(HostedId(id(), id()).key, "Reader", "VPS")
        val other = GroupMember(HostedId(id(), id()).key, "Writer", "VPS")
        val attachments = AttachmentStore(folder.newFolder())
        fun descriptor(name: String, value: Int) = MessageAttachment(name = name, mimeType = "application/octet-stream",
            localPath = attachments.fileFor(id()).apply { writeBytes(byteArrayOf(value.toByte())) }.path, sizeBytes = 1)
        val first = descriptor("report.bin", 1)
        val second = descriptor("folder/report.bin", 2)
        val event = GroupEvent(attachments = listOf(first, second), mentions = listOf(other.id), remoteAttachmentRecipients = listOf(other.id))
        val trigger = GroupEvent(mentions = listOf(member.id))
        val run = PendingGroupRun(id(), member.id, id(), trigger.id)
        val ticket = HostGroupAttachmentRequest(id(), event.id, 2)
        val profile = GroupProfile("Review", listOf(member, other))
        var source = event
        var roster = profile
        var prompts = 0
        var sent = 0
        suspend fun transfer(approve: () -> Boolean) = groupAttachmentAnswer(run, ticket, attachments, {
            GroupThread(run.groupId, listOf(GroupEvent(profile = roster), source, trigger))
        }, { card ->
            assertEquals("report.bin", (card as GroupApproval.Upload).name)
            prompts++
            approve()
        }) { file ->
            assertEquals("report.bin", file.name)
            assertArrayEquals(byteArrayOf(2), File(file.localPath).readBytes())
            sent++
            HostAttachmentRef(id(), file.name, file.mimeType, file.sizeBytes, "")
        }
        assertEquals(GroupAttachmentFailure.DECLINED, transfer { false }.failure)
        assertEquals(0, sent)
        assertNotNull(transfer { true }.file)
        assertEquals(GroupAttachmentFailure.UNAVAILABLE, transfer { source = event.copy(attachments = listOf(second, first)); true }.failure)
        assertEquals(1, sent)
        assertEquals(3, prompts)
        source = event.copy(mentions = listOf(member.id), remoteAttachmentRecipients = listOf(member.id))
        assertEquals(GroupAttachmentFailure.DECLINED, transfer { false }.failure)
        assertNotNull(transfer { true }.file)
        assertEquals(5, prompts)
        source = event.copy(sender = other, remoteAttachmentRecipients = emptyList(), mentions = emptyList())
        assertNotNull(transfer { error("Published file") }.file)
        roster = profile.copy(members = listOf(other))
        assertEquals(GroupAttachmentFailure.UNAVAILABLE, transfer { error("Not a member") }.failure)
        roster = profile
        source = source.copy(id = id())
        assertEquals(GroupAttachmentFailure.UNAVAILABLE, transfer { error("Wrong event") }.failure)
        val outside = folder.newFile().apply { writeBytes(byteArrayOf(2)) }
        source = source.copy(id = ticket.messageId, attachments = listOf(first, second.copy(localPath = outside.path)))
        assertEquals(GroupAttachmentFailure.UNAVAILABLE, transfer { error("Not owned") }.failure)
        assertEquals(3, sent)
    }
}
