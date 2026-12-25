package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.PreviewKind
import com.henry.dalapp.agent.ReplyKind
import com.henry.dalapp.agent.ReplyLayout
import com.henry.dalapp.agent.ReplyPart
import com.henry.dalapp.agent.ReplyRecovery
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
    private fun settledWeatherWork(): List<AgentMessage> {
        val calls = (1..3).map { com.henry.dalapp.agent.ToolCall("weather-$it", "weather", "{}") }
        return listOf(response("").copy(toolCalls = calls)) + calls.map { call ->
            AgentMessage(role = MessageRole.TOOL, toolCallId = call.id, toolName = call.name,
                toolStatus = com.henry.dalapp.agent.ToolOutcomeStatus.SUCCEEDED, content = "result ${call.id}")
        }
    }
    private fun exchange(requests: ServerHistoryRequests, owner: HostAssistant, req: HostRequest) =
        requests.request(owner, req, "change-token", launch = { _, _, _ -> error("Unexpected model admission") }, changed = {})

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

    @Test fun onlyASettledReplacementCanDisplaceTheOriginalAnswer() {
        for (case in com.henry.dalapp.parity.Replacement.entries) ServerStore(folder.newFolder().toPath()).use { store ->
            val owner = owner(store).id
            val input = question("Question")
            val original = response("Original")
            val first = HostRun(id(), RUNNING)
            store.begin(owner, input, first)
            store.publish(owner, first.copy(status = SUCCEEDED), listOf(original), finished = true)
            val retry = HostRun(id(), RUNNING)
            val epoch = store.readHistory { historyEpoch(owner) }
            store.begin(owner, input, retry, history = HistoryOperation(HostHistoryActions.REGENERATE, input.id, epoch, original.id))
            val draft = case.draft()
            store.publish(owner, retry, draft)
            assertEquals(original, store.history(owner).last())
            if (!case.stopped) {
                val result = runCatching { store.finishRun(owner, retry, SUCCEEDED, "") }
                if (case.promotes) result.getOrThrow()
                else assertTrue(result.exceptionOrNull() is com.henry.dalapp.agent.IncompleteToolWork)
            }
            if (!case.promotes) store.finishRun(owner, retry, if (case.stopped) STOPPED else ServerEngine.INTERRUPTED, "")
            val expected = if (case.promotes) draft else listOf(original)
            assertEquals(listOf(input) + expected, store.history(owner))
            val version = store.readHistory { historyVersions(owner, input.id, Long.MAX_VALUE) }.single()
            assertEquals(!case.promotes, version.interrupted)
            val archived = store.history(owner, versionJournal(version.id)).filterNot { it.role == MessageRole.NOTICE }
            assertEquals(if (case.promotes) listOf(original) else draft, archived)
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
            assertEquals(question.content, requests.metadata(activeRun = failed.id).draftQuestion)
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

    @Test fun `stopped bare question can be redone with no empty old version`() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val owner = owner(store)
            val requests = ServerHistoryRequests(owner.id, store)
            val question = question("Still unanswered")
            val first = HostRun(id(), RUNNING)
            store.begin(owner.id, question, first)
            store.finishRun(owner.id, first, STOPPED, "", recovery = ReplyRecovery(receipts = 0))
            val start = requests.metadata()
            assertEquals(listOf(question), store.history(owner.id))
            assertNull(start.continuableQuestion)
            assertEquals(question.id, start.replaceableQuestion)
            val retry = HostRun(id(), RUNNING)
            store.begin(owner.id, question, retry, history = HistoryOperation(HostHistoryActions.REGENERATE,
                question.id, start.epoch, start.tail))
            val answer = response("Done")
            store.publish(owner.id, retry.copy(status = SUCCEEDED), listOf(answer), finished = true)
            assertEquals(listOf(question, answer), store.history(owner.id))
            assertTrue(requests.metadata().versionQuestions.isEmpty())
        }
    }

    @Test fun `continuation consumes three settled tool receipts without requiring prose`() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val owner = owner(store)
            val requests = ServerHistoryRequests(owner.id, store)
            val question = question("Continue")
            val first = HostRun(id(), RUNNING)
            val work = settledWeatherWork()
            val prior = listOf(question) + work
            val recovery = ReplyRecovery(receipts = 3)
            store.begin(owner.id, question, first)
            store.publish(owner.id, first, work)
            store.finishRun(owner.id, first, ServerEngine.FAILED, "503", recovery = recovery)
            val start = requests.metadata()
            assertEquals(question.id, start.continuableQuestion)
            assertTrue(store.history(owner.id).last().isError)
            assertEquals(recovery, store.history(owner.id).last().recovery)
            val request = HostRequest(HostHistoryActions.CONTINUE, runId = id(), modelId = owner.modelId,
                history = HostHistoryRequest(messageId = question.id, epoch = start.epoch, expectedTail = start.tail))
            val answer = response("Fresh answer")
            assertTrue(requests.request(owner, request, "token", launch = { input, op, resume ->
                assertNull(resume!!.discardedDraft)
                assertEquals(prior, resume.history)
                val active = HostRun(request.runId, RUNNING)
                store.begin(owner.id, input, active, history = op, continuation = resume)
                assertEquals(prior, store.history(owner.id))
                store.publish(owner.id, active, listOf(answer))
                store.finishRun(owner.id, active, SUCCEEDED, "")
                HostReply(true, run = active)
            }, changed = {}).ok)
            assertEquals(prior + answer, store.history(owner.id))
            assertNull(requests.metadata().continuableQuestion)
            assertTrue(exchange(requests, owner, request).ok)
            assertEquals("STALE", exchange(requests, owner, request.copy(runId = id())).error)
        }
    }

    @Test fun `a failed continuation cannot bring a discarded thought draft back to history`() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val owner = owner(store)
            val requests = ServerHistoryRequests(owner.id, store)
            val question = question("Continue")
            val first = HostRun(id(), RUNNING)
            val draft = response("").copy(thoughts = listOf(com.henry.dalapp.agent.ThoughtBlock(text = "old thought")))
            store.begin(owner.id, question, first)
            store.finishRun(owner.id, first, ServerEngine.FAILED, "503", draft = draft,
                recovery = ReplyRecovery(receipts = 0, hasPrefix = true))
            val failed = requests.metadata()
            assertEquals(question.id, failed.continuableQuestion)
            val request = HostRequest(HostHistoryActions.CONTINUE, runId = id(), modelId = owner.modelId,
                history = HostHistoryRequest(messageId = question.id, epoch = failed.epoch, expectedTail = failed.tail))
            assertTrue(requests.request(owner, request, "token", launch = { input, op, resume ->
                val continuation = checkNotNull(resume)
                assertEquals(draft, continuation.discardedDraft)
                assertEquals(listOf(question), continuation.history)
                assertEquals(ReplyRecovery(receipts = 0), continuation.recovery)
                val active = HostRun(request.runId, RUNNING)
                store.begin(owner.id, input, active, history = op, continuation = continuation)
                assertEquals(listOf(question), store.history(owner.id))
                // An error before another model request can reuse the proof, but not the old draft.
                store.finishRun(owner.id, active, ServerEngine.FAILED, "Setup failed", recovery = continuation.recovery)
                HostReply(true, run = active)
            }, changed = {}).ok)
            val rows = store.history(owner.id)
            assertEquals(2, rows.size)
            assertEquals(question, rows.first())
            assertEquals(ReplyRecovery(receipts = 0), rows.last().recovery)
            assertEquals(question.id, requests.metadata().continuableQuestion)
        }
    }

    @Test fun `replacement rewinds a mid-turn summary without reusing the prior answer`() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val owner = owner(store)
            val prior = question("Prior")
            val first = HostRun(id(), RUNNING)
            store.begin(owner.id, prior, first)
            store.publish(owner.id, first.copy(status = SUCCEEDED), listOf(response("Prior answer")), finished = true)
            val input = question("Original")
            val second = HostRun(id(), RUNNING)
            store.begin(owner.id, input, second)
            val before = com.henry.dalapp.agent.PrefixSummary("Prior context", 2)
            val checkpoint = AgentMessage(role = MessageRole.CHECKPOINT, content = "Includes original",
                compaction = com.henry.dalapp.agent.CompactionRecord(100, 30, 2, turnStart = before))
            val previous = response("Current answer")
            store.publish(owner.id, second.copy(status = SUCCEEDED), listOf(checkpoint, previous), finished = true)
            val original = store.history(owner.id)
            val edit = HostRun(id(), RUNNING)
            val edited = input.copy(content = "Edited")
            store.begin(owner.id, edited, edit, history = HistoryOperation(HostHistoryActions.RESUBMIT, input.id,
                ServerHistoryRequests(owner.id, store).metadata().epoch, previous.id))
            val candidate = checkNotNull(store.regenerationHistory(owner.id, edit.id))
            assertEquals(listOf(before.content, edited.content), com.henry.dalapp.agent.HistoryProjector.activeSlice(candidate).map { it.content })
            assertEquals(original, store.history(owner.id))
            val answer = response("New answer")
            store.publish(owner.id, edit.copy(status = SUCCEEDED), listOf(answer), finished = true)
            assertEquals(candidate + answer, store.history(owner.id))
        }
    }

    @Test fun `continue interrupted edit uses candidate question without replacing the old main line until success`() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val owner = owner(store)
            val requests = ServerHistoryRequests(owner.id, store)
            val question = question("Original")
            val previous = response("Original answer")
            val initial = HostRun(id(), RUNNING)
            store.begin(owner.id, question, initial)
            store.publish(owner.id, initial.copy(status = SUCCEEDED), listOf(previous), finished = true)
            val start = requests.metadata()
            val edited = question.copy(content = "Candidate")
            val edit = HostRun(id(), RUNNING)
            store.begin(owner.id, edited, edit, history = HistoryOperation(HostHistoryActions.RESUBMIT, question.id, start.epoch, start.tail))
            val work = settledWeatherWork()
            store.publish(owner.id, edit, work)
            store.finishRun(owner.id, edit, ServerEngine.FAILED, "503", recovery = ReplyRecovery(receipts = 3))
            val failed = requests.metadata()
            assertEquals(start.tail, failed.tail)
            assertEquals(start.epoch, failed.epoch)
            assertEquals(listOf(question, previous), store.history(owner.id))
            assertEquals(edit.id, failed.continuationVersion)
            assertEquals(edited.content, store.history(owner.id, versionJournal(edit.id)).first().content)
            val request = HostRequest(HostHistoryActions.CONTINUE, runId = id(), modelId = owner.modelId,
                history = HostHistoryRequest(messageId = question.id, epoch = failed.epoch, expectedTail = failed.tail, versionId = edit.id))
            val answer = response("Candidate complete")
            assertTrue(requests.request(owner, request, "token", launch = { input, op, resume ->
                assertEquals(listOf(edited) + work, resume!!.history)
                assertNull(resume.discardedDraft)
                val active = HostRun(request.runId, RUNNING)
                store.begin(owner.id, input, active, history = op, continuation = resume)
                assertEquals(listOf(question, previous), store.history(owner.id))
                store.publish(owner.id, active, listOf(answer))
                store.finishRun(owner.id, active, SUCCEEDED, "")
                HostReply(true, run = active)
            }, changed = {}).ok)
            assertEquals(listOf(edited) + work + answer, store.history(owner.id))
            assertNull(requests.metadata().continuationVersion)
            assertTrue(exchange(requests, owner, request).ok)
            assertEquals("INVALID", exchange(requests, owner, request.copy(history = request.history!!.copy(versionId = id()))).error)
        }
    }

    @Test fun `unconfirmed candidate blocks old main recovery and exposes the review marker`() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val owner = owner(store)
            val requests = ServerHistoryRequests(owner.id, store)
            val question = question("Question")
            val first = HostRun(id(), RUNNING)
            store.begin(owner.id, question, first)
            store.finishRun(owner.id, first, ServerEngine.FAILED, "503", recovery = ReplyRecovery(receipts = 0))
            val start = requests.metadata()
            assertEquals(question.id, start.continuableQuestion)
            val retry = HostRun(id(), RUNNING)
            store.begin(owner.id, question, retry, history = HistoryOperation(HostHistoryActions.REGENERATE,
                question.id, start.epoch, start.tail))
            store.finishRun(owner.id, retry, ServerEngine.INTERRUPTED, "", requiresReview = true)
            val finished = requests.metadata()
            assertEquals(start.tail, finished.tail)
            assertEquals(start.epoch, finished.epoch)
            assertNull(finished.continuableQuestion)
            assertTrue(finished.candidateNotice!!.requiresReview)
            assertTrue(finished.hasToolActivity)
        }
    }

    @Test fun `compaction failure is stored once and does not create an empty previous reply`() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val owner = owner(store)
            val requests = ServerHistoryRequests(owner.id, store)
            val question = question("Question")
            val initial = HostRun(id(), RUNNING)
            store.begin(owner.id, question, initial)
            val checkpoint = AgentMessage(role = MessageRole.CHECKPOINT,
                compaction = com.henry.dalapp.agent.CompactionRecord(3, 3, 0, error = "Failure"))
            store.finishRun(owner.id, initial, ServerEngine.FAILED, "Failure", failedCheckpoint = checkpoint)
            assertEquals(listOf(question, checkpoint), store.history(owner.id))
            val start = requests.metadata()
            val retry = HostRun(id(), RUNNING)
            store.begin(owner.id, question, retry, history = HistoryOperation(HostHistoryActions.REGENERATE,
                question.id, start.epoch, start.tail))
            val answer = response("Answer")
            store.publish(owner.id, retry.copy(status = SUCCEEDED), listOf(answer), finished = true)
            assertEquals(listOf(question, answer), store.history(owner.id))
            assertTrue(requests.metadata().versionQuestions.isEmpty())
        }
    }

    @Test fun `successful edit replaces question in place and preserves its attachment identity`() {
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
            val originalAnswer = response("Answer")
            store.publish(owner.id, originalRun.copy(status = SUCCEEDED), listOf(originalAnswer), finished = true)
            val start = requests.metadata()
            val edit = HostRequest(HostHistoryActions.RESUBMIT, runId = id(), text = "Edited", modelId = owner.modelId,
                history = HostHistoryRequest(messageId = original.id, epoch = start.epoch, expectedTail = start.tail))
            val missingTail = edit.copy(history = checkNotNull(edit.history).copy(expectedTail = ""))
            assertEquals("INVALID", exchange(requests, owner, missingTail).error)
            assertTrue(requests.request(owner, edit, "token", launch = { input, operation, continuation ->
                assertNull(continuation)
                val running = HostRun(edit.runId, RUNNING)
                store.begin(owner.id, input, running, history = operation)
                assertEquals(listOf(original, originalAnswer), store.history(owner.id))
                assertEquals(listOf(original.copy(content = "Edited")), store.regenerationHistory(owner.id, running.id))
                store.publish(owner.id, running.copy(status = SUCCEEDED), listOf(response("Edited answer")), finished = true)
                HostReply(true, run = running)
            }, changed = {}).ok)
            assertTrue(exchange(requests, owner, edit).ok)
            assertEquals("INVALID", exchange(requests, owner, missingTail).error)
            assertEquals("INVALID", exchange(requests, owner, edit.copy(text = "Changed retry")).error)
            val replacement = store.history(owner.id).single { it.role == MessageRole.USER }
            assertEquals(original.copy(content = "Edited"), replacement)
            assertArrayEquals(bytes, store.readGeneratedMedia(owner.id, ref.attachment()))
            val version = store.readHistory { historyVersions(owner.id, original.id, Long.MAX_VALUE) }.single()
            val archived = store.history(owner.id, versionJournal(version.id))
            assertEquals(MessageRole.USER, archived.first().role)
            assertEquals(original.content, archived.first().content)
            assertTrue(archived.first().attachments.isEmpty())
            assertEquals(originalAnswer, archived.last())
            val delete = HostRequest(HostHistoryActions.DELETE, runId = id(),
                history = HostHistoryRequest(messageId = original.id, epoch = requests.metadata().epoch))
            val receipt = delete.copy(action = HostHistoryActions.DELETE_RECEIPT)
            assertEquals("NOT_FOUND", exchange(requests, owner, receipt).error)
            assertTrue(exchange(requests, owner, delete).ok)
            assertTrue(exchange(requests, owner, receipt).ok)
            assertEquals("NOT_FOUND", exchange(requests, owner, receipt.copy(runId = id())).error)
            assertEquals("INVALID", exchange(requests, owner, receipt.copy(history = delete.history!!.copy(messageId = originalAnswer.id))).error)
            assertNull(store.generatedMediaChunk(owner.id, HostFileRequest(attachmentId = ref.id)))
            assertTrue(store.history(owner.id, versionJournal(version.id)).isEmpty())
        }
    }
}
