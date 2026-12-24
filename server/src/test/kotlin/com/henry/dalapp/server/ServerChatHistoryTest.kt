package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.PreviewKind
import com.henry.dalapp.agent.ReplyKind
import com.henry.dalapp.agent.ReplyLayout
import com.henry.dalapp.agent.ReplyPart
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostAttachmentRef
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostUpload
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.host.HostHistoryActions
import com.henry.dalapp.host.HostHistoryRequest
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.server.ServerEngine.Companion.RUNNING
import com.henry.dalapp.server.ServerEngine.Companion.STOPPED
import com.henry.dalapp.server.ServerEngine.Companion.SUCCEEDED
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID
import java.util.Base64
import java.security.MessageDigest

class ServerChatHistoryTest {
    @get:Rule val folder = TemporaryFolder()
    private fun id() = UUID.randomUUID().toString()
    private fun owner(store: ServerStore) = HostAssistant(id(), "Assistant", "Model").also { assertTrue(store.create(it)) }
    private fun question(text: String) = AgentMessage(role = MessageRole.USER, content = text)
    private fun response(text: String) = AgentMessage(role = MessageRole.ASSISTANT, content = text)
    private fun exchange(requests: ServerHistoryRequests, owner: HostAssistant, req: HostRequest) =
        requests.request(owner, req, "change-token", launch = { _, _ -> error("Unexpected model admission") }, changed = {})

    @Test fun `search and locate address only the assistant main journal, including literals and Unicode`() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val owner = owner(store)
            val other = owner(store)
            val requests = ServerHistoryRequests(owner.id, store)
            val question = question("Where is Ä_%?")
            val run = HostRun(id(), RUNNING)
            store.begin(owner.id, question, run)
            val answer = response("The shelf has Ä_%.")
            store.publish(owner.id, run.copy(status = SUCCEEDED), listOf(answer), finished = true)
            val hidden = question("Ä_% in a different assistant")
            store.begin(other.id, hidden, HostRun(id(), RUNNING))
            val hits = requests.search(HostRequest(HostHistoryActions.SEARCH, history = HostHistoryRequest(query = "ä_%")))
            assertEquals(listOf(answer.id, question.id), hits.history!!.hits.map { it.messageId })
            val address = HostRequest(HostHistoryActions.LOCATE, history = HostHistoryRequest(messageId = question.id))
            val page = exchange(requests, owner, address)
            assertEquals(listOf(question.id), page.messages.map { it.id })
            assertTrue(page.hasLater)
            assertEquals("NOT_FOUND", exchange(requests, owner, address.copy(history = HostHistoryRequest(messageId = hidden.id))).error)
        }
    }

    @Test fun `pure voice is searchable as one unread reply and survives replacement as one version`() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val owner = owner(store)
            val requests = ServerHistoryRequests(owner.id, store)
            val question = question("What did you find?")
            val run = HostRun(id(), RUNNING)
            store.begin(owner.id, question, run)
            val voice = store.saveGeneratedMedia(owner.id, run.id, "short.mp3", "audio/mpeg", byteArrayOf(1, 2),
                transcript = "The résumé is ready.")
            val reply = response("").copy(attachments = listOf(voice), expression = ReplyLayout(listOf(ReplyPart(ReplyKind.VOICE))))
            store.publish(owner.id, run.copy(status = SUCCEEDED), listOf(reply), finished = true)
            val preview = store.rosterRecords().first.getValue(owner.id)
            assertEquals(reply.id, preview.lastIncomingId)
            assertEquals(1, preview.incoming)
            assertEquals(PreviewKind.VOICE, preview.kind)
            assertEquals("", preview.text)
            fun search() = requests.search(HostRequest(HostHistoryActions.SEARCH,
                history = HostHistoryRequest(query = "RÉSUMÉ"))).history!!.hits
            assertEquals(reply.id, search().single().messageId)
            val metadata = requests.metadata()
            val replacement = HostRun(id(), RUNNING)
            store.begin(owner.id, question, replacement, history = HistoryOperation(HostHistoryActions.REGENERATE,
                question.id, metadata.epoch, reply.id))
            val draftText = "Undelivered voice fallback"
            val redone = response(draftText).copy(expression = ReplyLayout(listOf(ReplyPart(ReplyKind.VOICE_FAILED, draftText.length))))
            store.publish(owner.id, replacement.copy(status = SUCCEEDED), listOf(redone), finished = true)
            assertEquals(redone.id, store.rosterRecords().first.getValue(owner.id).id)
            assertEquals("", store.rosterRecords().first.getValue(owner.id).text)
            assertTrue(search().isEmpty())
            val version = store.readHistory { historyVersions(owner.id, question.id, Long.MAX_VALUE) }.single()
            val archived = exchange(requests, owner, HostRequest(HostHistoryActions.VERSION,
                history = HostHistoryRequest(messageId = question.id, versionId = version.id))).messages.single()
            assertEquals(reply.id, archived.id)
            assertEquals(reply.expression, archived.expression)
            assertEquals(voice.transcript, archived.attachments.single().transcript)
        }
    }

    @Test fun `regeneration preserves old answer and media until success and keeps failed tries read-only`() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val owner = owner(store)
            val requests = ServerHistoryRequests(owner.id, store)
            val question = question("Draw something")
            val first = HostRun(id(), RUNNING)
            store.begin(owner.id, question, first)
            val bytes = byteArrayOf(1, 2, 3)
            val media = store.saveGeneratedMedia(owner.id, first.id, "drawing.png", "image/png", bytes)
            val original = response("First answer").copy(attachments = listOf(media))
            store.publish(owner.id, first.copy(status = SUCCEEDED), listOf(original), finished = true)
            val epoch = requests.metadata().epoch
            val stale = HostRequest(HostHistoryActions.REGENERATE, runId = id(), modelId = owner.modelId,
                history = HostHistoryRequest(messageId = question.id, expectedTail = question.id, epoch = epoch))
            assertEquals("STALE", exchange(requests, owner, stale).error)
            val operation = HistoryOperation(HostHistoryActions.REGENERATE, question.id, epoch, original.id)
            val failed = HostRun(id(), RUNNING)
            store.begin(owner.id, question, failed, history = operation)
            assertEquals(listOf(question.id), store.regenerationHistory(owner.id, failed.id)!!.map { it.id })
            val partial = response("Incomplete")
            store.publish(owner.id, failed.copy(status = STOPPED), listOf(partial), finished = true)
            assertEquals(epoch, requests.metadata().epoch)
            assertEquals(listOf(question.id, original.id), store.history(owner.id).map { it.id })
            val replacement = HostRun(id(), RUNNING)
            store.begin(owner.id, question, replacement, history = operation)
            val next = response("Replacement")
            store.publish(owner.id, replacement.copy(status = SUCCEEDED), listOf(next), finished = true)
            assertNotEquals(epoch, requests.metadata().epoch)
            assertEquals(listOf(question.id, next.id), store.history(owner.id).map { it.id })
            val address = HostHistoryRequest(messageId = question.id)
            val versions = exchange(requests, owner, HostRequest(HostHistoryActions.VERSIONS, history = address)).history!!.versions
            assertEquals(listOf(false, true), versions.map { it.interrupted })
            val archive = HostRequest(HostHistoryActions.VERSION, history = address.copy(versionId = versions.first().id))
            assertEquals(listOf(original.id), exchange(requests, owner, archive).messages.map { it.id })
            assertArrayEquals(bytes, store.readGeneratedMedia(owner.id, media))
            val deletion = HostRequest(HostHistoryActions.DELETE, runId = id(), history = address.copy(epoch = epoch))
            assertEquals("STALE", exchange(requests, owner, deletion).error)
            val current = deletion.copy(history = address.copy(epoch = requests.metadata().epoch))
            assertTrue(exchange(requests, owner, current).ok)
            assertTrue(exchange(requests, owner, current).ok)
            assertEquals(listOf(next.id), store.history(owner.id).map { it.id })
            assertEquals("NOT_FOUND", exchange(requests, owner, archive).error)
            assertNull(store.generatedMediaChunk(owner.id, HostFileRequest(attachmentId = media.id)))
        }
    }
    @Test fun `clear removes private transcript versions and media while preserving completed run dedupe`() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val owner = owner(store)
            val requests = ServerHistoryRequests(owner.id, store)
            val question = question("bad history")
            val run = HostRun(id(), RUNNING)
            store.begin(owner.id, question, run)
            val media = store.saveGeneratedMedia(owner.id, run.id, "image.png", "image/png", byteArrayOf(1, 2))
            val original = response("answer").copy(attachments = listOf(media))
            store.publish(owner.id, run.copy(status = SUCCEEDED, detail = original.content), listOf(original), finished = true)
            val retry = HostRun(id(), RUNNING)
            store.begin(owner.id, question, retry, history = HistoryOperation(HostHistoryActions.REGENERATE,
                question.id, requests.metadata().epoch, original.id))
            store.publish(owner.id, retry.copy(status = SUCCEEDED), listOf(response("replacement")), finished = true)
            val archived = store.readHistory { historyVersions(owner.id, question.id, Long.MAX_VALUE) }.single()
            val before = requests.metadata()
            val clear = HostRequest(HostHistoryActions.CLEAR, runId = id(), history = HostHistoryRequest(
                epoch = before.epoch, expectedTail = before.tail,
            ))
            val receipt = clear.copy(action = HostHistoryActions.DELETE_RECEIPT)
            assertEquals("NOT_FOUND", exchange(requests, owner, receipt).error)
            assertEquals("STALE", exchange(requests, owner, clear.copy(history = clear.history!!.copy(expectedTail = original.id))).error)
            assertEquals("DELEGATION_PENDING", exchange(requests, owner.copy(pendingContinuations = 1), clear).error)
            assertTrue(exchange(requests, owner, clear).ok)
            assertTrue(exchange(requests, owner, receipt).ok)
            assertTrue(store.history(owner.id).isEmpty())
            assertTrue(store.history(owner.id, versionJournal(archived.id)).isEmpty())
            assertEquals("", store.runState(owner.id, run.id)?.detail)
            assertEquals(MessageRole.NOTICE, store.run(owner.id, run.id)?.question?.role)
            assertNull(store.generatedMediaChunk(owner.id, HostFileRequest(attachmentId = media.id)))
            val next = question("new history")
            val newRun = HostRun(id(), RUNNING)
            store.begin(owner.id, next, newRun)
            store.publish(owner.id, newRun.copy(status = SUCCEEDED), finished = true)
            assertTrue(exchange(requests, owner, clear).ok)
            assertEquals("STALE", exchange(requests, owner, clear.copy(runId = id())).error)
            assertEquals(listOf(next), store.history(owner.id))
        }
    }

    @Test fun `clear rejects active execution before changing epoch`() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val owner = owner(store)
            val requests = ServerHistoryRequests(owner.id, store)
            val question = question("running")
            val run = HostRun(id(), RUNNING)
            store.begin(owner.id, question, run)
            val before = requests.metadata()
            val clear = HostRequest(HostHistoryActions.CLEAR, runId = id(), history = HostHistoryRequest(
                epoch = before.epoch, expectedTail = before.tail,
            ))
            assertEquals("BUSY", exchange(requests, owner, clear).error)
            assertEquals(before.epoch, requests.metadata().epoch)
        }
    }

    @Test fun `edit resubmits with independently owned original attachments and retries only once`() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val owner = owner(store)
            val requests = ServerHistoryRequests(owner.id, store)
            val encoder = Base64.getEncoder()
            val bytes = "test png bytes".encodeToByteArray()
            val ref = HostAttachmentRef(id(), "test.png", "image/png", bytes.size.toLong(),
                encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes)))
            val originalRun = HostRun(id(), RUNNING)
            assertTrue(store.uploads.receive(owner.id, originalRun.id,
                HostUpload(ref, data = encoder.encodeToString(bytes)))!!.complete)
            val original = question("Original").copy(attachments = listOf(ref.attachment()))
            store.begin(owner.id, original, originalRun, incoming = listOf(ref))
            store.publish(owner.id, originalRun.copy(status = SUCCEEDED), listOf(response("Answer")), finished = true)
            val edit = HostRequest(HostHistoryActions.RESUBMIT, runId = id(), text = "Edited", modelId = owner.modelId,
                history = HostHistoryRequest(messageId = original.id, epoch = requests.metadata().epoch))
            assertTrue(requests.request(owner, edit, "token", launch = { input, operation ->
                val running = HostRun(edit.runId, RUNNING)
                store.begin(owner.id, input, running, history = operation)
                store.publish(owner.id, running.copy(status = SUCCEEDED), finished = true)
                HostReply(true, run = running)
            }, changed = {}).ok)
            assertTrue(exchange(requests, owner, edit).ok)
            assertEquals("INVALID", exchange(requests, owner, edit.copy(text = "Changed retry")).error)
            val replacement = store.history(owner.id).last()
            assertEquals("Edited", replacement.content)
            assertNotEquals(original.id, replacement.id)
            val copied = replacement.attachments.single()
            assertNotEquals(ref.id, copied.id)
            assertArrayEquals(bytes, store.readGeneratedMedia(owner.id, copied))
            val delete = HostRequest(HostHistoryActions.DELETE, runId = id(),
                history = HostHistoryRequest(messageId = original.id, epoch = requests.metadata().epoch))
            val receipt = delete.copy(action = HostHistoryActions.DELETE_RECEIPT)
            assertEquals("NOT_FOUND", exchange(requests, owner, receipt).error)
            assertTrue(exchange(requests, owner, delete).ok)
            assertTrue(exchange(requests, owner, receipt).ok)
            assertEquals("NOT_FOUND", exchange(requests, owner, receipt.copy(runId = id())).error)
            assertEquals("INVALID", exchange(requests, owner, receipt.copy(history = delete.history!!.copy(messageId = replacement.id))).error)
            assertNull(store.generatedMediaChunk(owner.id, HostFileRequest(attachmentId = ref.id)))
            assertArrayEquals(bytes, store.readGeneratedMedia(owner.id, copied))
        }
    }
}
