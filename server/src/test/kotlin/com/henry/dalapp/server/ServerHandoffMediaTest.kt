package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.*
import com.henry.dalapp.parity.Artwork
import com.henry.dalapp.parity.samplePng
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.UUID

class ServerHandoffMediaTest {
    @get:Rule val files = TemporaryFolder()
    private fun id() = UUID.randomUUID().toString()

    @Test fun onlyCommittedProductsOfTheBoundRunSurviveReconnectUntilEitherJournalIsRemoved() = runBlocking {
        // A HOST admission never returns media; FamilyLinkTest covers it.
        for (device in listOf(DelegationDevice.PHONE, DelegationDevice.SERVER)) {
            val root = files.newFolder().toPath()
            val sender = id()
            val artist = id()
            val phone = device == DelegationDevice.PHONE
            val lane = if (phone) artist else sender
            val work = HostRun(id(), "RUNNING", issuer = "Owner")
            val ref = HostHandoffRef(work.id, id(), artist, sender.takeIf { phone })
            val result = HostRequest("handoff", assistantId = lane, runId = work.id, handoff = ref)
            val bytes = ByteArray(HostFileChunk.BYTES + 13) { (it % 251).toByte() }
            val candidates = ServerStore(root).use { store ->
                store.create(HostAssistant(artist, "Artist", "m"))
                if (!phone) {
                    store.create(HostAssistant(sender, "Owner", "m"))
                    val original = HostRun(id(), "RUNNING")
                    store.begin(sender, AgentMessage(role = MessageRole.USER, content = "Draw"), original)
                    val call = ToolCall("delegate", DELEGATE_TASK_TOOL, "{}")
                    store.publish(sender, original, listOf(AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call))))
                    val committed = AgentMessage(id = ref.receiptId, role = MessageRole.TOOL, toolName = call.name,
                        toolCallId = call.id, toolStatus = ToolOutcomeStatus.SUCCEEDED,
                        content = """{"ok":true,"id":"${ref.runId}","targetId":"$artist","targetName":"Artist","title":"Icon"}""")
                    store.publish(sender, original, listOf(committed), handoffId = work.id)
                    store.finishRun(sender, original, "SUCCEEDED", "Sent")
                }
                val source = DelegationSource(work.id, sender, work.issuer, device, ref.digest.takeIf { phone })
                val question = AgentMessage(role = MessageRole.USER, content = "Draw", delegationSource = source)
                store.begin(artist, question, work, sender = sender.takeUnless { phone })
                assertTrue(store.canReturnHandoffImages(artist, work))
                val art = Artwork { name ->
                    val saved = store.saveGeneratedMedia(artist, work.id, "$name.png", "image/png", if (name == "large") bytes else samplePng())
                    // Delivery facts are known only after staging. Reopening must still find the committed bytes.
                    if (name == "product") saved.copy(imageIssue = ImageDeliveryIssue(ImageFileFormat.JPEG, unavailable = 1)) else saved
                }
                store.publish(artist, work, listOf(art.batch) + art.receipts)
                assertTrue(store.handoffReply(lane, result).handoffImages.isEmpty())
                assertNull(store.generatedMediaChunk(lane, HostFileRequest(attachmentId = art.expected.first().id, handoff = ref)))
                store.finishRun(artist, work, "SUCCEEDED", "Delivered")
                assertFalse(store.canReturnHandoffImages(artist, work))
                art
            }
            ServerStore(root).use { store ->
                val (png, multiBlock) = candidates.expected
                val download = HostFileRequest(attachmentId = multiBlock.id, handoff = ref)
                assertEquals(candidates.expected, store.handoffReply(lane, result).handoffImages)
                suspend fun assertDownload(file: MessageAttachment, expected: ByteArray) {
                    val out = ByteArrayOutputStream()
                    download.copy(attachmentId = file.id).copyTo(out, file.sizeBytes) { checkNotNull(store.generatedMediaChunk(lane, it)) }
                    assertArrayEquals(expected, out.toByteArray())
                }
                assertDownload(png, samplePng())
                assertTrue(store.handoffReply(lane, result.copy(handoff = null)).handoffImages.isEmpty())
                val wrongLane = if (phone) sender else artist
                assertNull(store.generatedMediaChunk(wrongLane, download))
                assertNull(store.generatedMediaChunk(artist, download.copy(handoff = null)))
                assertNull(store.generatedMediaChunk(lane, download.copy(groupRunId = work.id)))
                assertNull(store.generatedMediaChunk(lane, download.copy(taskRunId = work.id)))
                for (wrong in listOf(ref.copy(receiptId = id()), ref.copy(runId = id()), ref.copy(targetId = id()),
                    ref.copy(phoneOwnerId = id()))) {
                    assertTrue(store.handoffReply(lane, result.copy(handoff = wrong)).handoffImages.isEmpty())
                    assertNull(store.generatedMediaChunk(lane, download.copy(handoff = wrong)))
                }
                for (excluded in candidates.excluded) {
                    assertNull(store.generatedMediaChunk(lane, download.copy(attachmentId = excluded.id)))
                }
                repeat(2) { assertDownload(multiBlock, bytes) }
                store.retire(lane)
                assertTrue(store.handoffReply(lane, result).handoffImages.isEmpty())
                assertNull(store.generatedMediaChunk(lane, download.copy(offset = HostFileChunk.BYTES.toLong())))
                if (!phone) assertNotNull(store.runState(artist, work.id))
            }
        }
    }
}
