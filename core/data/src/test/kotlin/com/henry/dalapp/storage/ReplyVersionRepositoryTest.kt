package com.henry.dalapp.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.ReplyKind
import com.henry.dalapp.agent.ReplyLayout
import com.henry.dalapp.agent.ReplyPart
import com.henry.dalapp.agent.ReplyRecovery
import com.henry.dalapp.agent.CompactionRecord
import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.GroupProfile
import com.henry.dalapp.agent.HistoryProjector
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReplyVersionRepositoryTest {
    private lateinit var context: Context
    private lateinit var db: LocalDatabases
    private lateinit var repo: DalappRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = memoryDatabases(context)
        repo = repository(db, context.cacheDir.resolve("original"))
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun replacementPromotesOnlyTheCompletedAttemptAndRetainsToolsAndBothCompressionBoundaries() = runTest {
        val prior = user("prior")
        val id = saveQuestion(repo.ensureAssistant(), prior)
        val first = answer("first")
        repo.commitReply(id, first)
        val priorCheckpoint = AgentMessage(role = MessageRole.CHECKPOINT, content = "earlier summary",
            compaction = CompactionRecord(100, 30, 2))
        val latest = user("latest")
        saveQuestion(id, latest, priorCheckpoint)
        val previousReply = answer("previous reply")
        repo.commitReply(id, previousReply)
        val afterQuestion = AgentMessage(role = MessageRole.CHECKPOINT, content = "includes previous reply",
            compaction = CompactionRecord(150, 40, 4))
        repo.appendMessage(id, afterQuestion)

        assertNull(repo.beginRegeneration(id, prior.id, afterQuestion.id))
        assertNull(repo.beginRegeneration(id, latest.id, previousReply.id))
        val prefix = checkNotNull(repo.beginRegeneration(id, latest.id, afterQuestion.id))
        assertEquals(listOf(prior, first, priorCheckpoint, latest), prefix)
        assertTrue(HistoryProjector.projectForModel(prefix).any { it.id == latest.id })
        assertFalse(HistoryProjector.projectForModel(prefix).any { it.id == previousReply.id })
        assertNull(repo.beginRegeneration(id, latest.id, afterQuestion.id))
        val toolRequest = answer("").copy(toolCalls = listOf(ToolCall("call", "test_tool", "{}")))
        val toolResult = AgentMessage(role = MessageRole.TOOL, toolCallId = "call", toolName = "test_tool",
            toolStatus = ToolOutcomeStatus.SUCCEEDED, content = "receipt")
        repo.commitReply(id, toolRequest)
        repo.appendMessage(id, toolResult)
        assertEquals(listOf(toolRequest, toolResult), repo.observeRegenerationDraft(id).first()?.messages)
        assertEquals(prefix + listOf(previousReply, afterQuestion), repo.getMessages(id))
        val newReply = answer("new reply")
        repo.commitReply(id, newReply)
        repo.completeRun(id)

        assertNull(repo.observeRegenerationDraft(id).first())
        assertEquals(prefix + listOf(toolRequest, toolResult, newReply), repo.getMessages(id))
        val archive = repo.observeReplyVersions(id).first().getValue(latest.id).single()
        assertEquals(listOf(previousReply, afterQuestion), archive.messages)
        assertFalse(archive.interrupted)
        assertEquals(listOf(id), db.main.conversationDao().getAll().map { it.id })

        checkNotNull(repo.beginRegeneration(id, latest.id, newReply.id))
        val emptyDraft = checkNotNull(repo.observeRegenerationDraft(id).first())
        assertEquals(latest.id, emptyDraft.questionId)
        assertTrue(emptyDraft.messages.isEmpty())
        assertEquals(listOf(archive), repo.observeReplyVersions(id).first().getValue(latest.id))
    }

    @Test
    fun reviewReleasesTheOriginalMediaOnlyInsideTheCurrentJournal() = runTest {
        val question = user("audio")
        val owner = saveQuestion(repo.ensureAssistant(), question)
        val speech = ToolCall("voice", com.henry.dalapp.agent.GENERATE_SPEECH_TOOL, "{}")
        val checkPlan = ToolCall("check", com.henry.dalapp.agent.TASK_PLAN_TOOL_NAME,
            """{"goal":"Record","steps":[{"title":"Record","status":"completed"}],"criteria":[{"title":"Complete","met":true}],"status":"completed"}""")
        val original = answer("original")
        for (regenerating in listOf(false, true)) {
            if (regenerating) checkNotNull(repo.beginRegeneration(owner, question.id, original.id))
            val file = repo.attachmentStore.fileFor("$regenerating.mp3").apply { writeBytes(byteArrayOf(1)) }
            val voice = MessageAttachment(name = file.name, mimeType = "audio/mpeg", localPath = file.path, transcript = "Hello")
            val held = AgentMessage(role = MessageRole.TOOL, toolCallId = speech.id, toolName = speech.name,
                toolStatus = ToolOutcomeStatus.SUCCEEDED, attachments = listOf(voice.copy(awaitingReview = true)))
            repo.commitReply(owner, answer("").copy(toolCalls = listOf(speech)))
            repo.appendMessage(owner, held)
            repo.commitReply(owner, answer("").copy(toolCalls = listOf(checkPlan)))
            val checked = AgentMessage(role = MessageRole.TOOL, toolCallId = checkPlan.id, toolName = checkPlan.name,
                toolStatus = ToolOutcomeStatus.SUCCEEDED, content = checkPlan.argumentsJson)
            val ids = setOf(held.id)
            assertTrue(runCatching { repo.appendMessage(owner, checked.copy(isError = true), reviewedMedia = ids) }.isFailure)
            val head = if (regenerating) original.id else question.id
            assertEquals(head, repo.observeChatPreviews().first().getValue(owner).id)
            repo.appendMessage(owner, checked, reviewedMedia = ids)
            val messages = if (regenerating) checkNotNull(repo.observeRegenerationDraft(owner).first()).messages else repo.getMessages(owner)
            assertEquals(listOf(voice), messages.single { it.id == held.id }.attachments)
            assertEquals(if (regenerating) original.id else held.id, repo.observeChatPreviews().first().getValue(owner).id)
            if (regenerating) repo.finishRun(owner) else repo.commitReply(owner, original)
        }
        assertEquals(original, repo.getMessages(owner).last())
    }

    @Test fun stoppingAfterTheFinalRowOrLosingAReceiptNeverPromotesTheCandidate() = runTest {
        for (case in com.henry.dalapp.parity.Replacement.entries) {
            val question = user("question")
            val original = answer("original")
            val id = saveQuestion(repo.ensureAssistant(), question)
            repo.commitReply(id, original)
            val before = repo.getMessages(id)
            checkNotNull(repo.beginRegeneration(id, question.id, original.id))
            val draft = case.draft()
            for (row in draft) {
                if (row.role == MessageRole.TOOL) assertTrue(repo.appendMessage(id, row)) else repo.commitReply(id, row)
            }
            assertEquals(original, repo.getMessages(id).last())
            if (!case.stopped) {
                val result = runCatching { repo.completeRun(id) }
                if (case.promotes) result.getOrThrow()
                else assertTrue(result.exceptionOrNull() is com.henry.dalapp.agent.IncompleteToolWork)
            }
            assertEquals(!case.promotes, repo.finishRun(id))
            assertFalse(repo.finishRun(id))
            val expected = if (case.promotes) before.dropLast(1) + draft else before
            assertEquals(expected, repo.getMessages(id))
            val archive = repo.observeReplyVersions(id).first().getValue(question.id).single()
            assertEquals(!case.promotes, archive.interrupted)
            assertEquals(if (case.promotes) listOf(original) else draft, archive.messages)
        }
    }

    @Test
    fun aToolReceiptAloneCannotPromoteAReplacement() = runTest {
        val question = user("question")
        val original = answer("original")
        val id = saveQuestion(repo.ensureAssistant(), question)
        repo.commitReply(id, original)
        checkNotNull(repo.beginRegeneration(id, question.id, original.id))
        val call = ToolCall("p", com.henry.dalapp.agent.TASK_PLAN_TOOL_NAME,
            """{"goal":"Review","steps":[{"title":"Read","status":"in_progress"}],"criteria":[{"title":"Read all","met":false}]}""")
        val batch = answer("").copy(toolCalls = listOf(call))
        val receipt = AgentMessage(role = MessageRole.TOOL, toolCallId = call.id, toolName = call.name,
            toolStatus = ToolOutcomeStatus.SUCCEEDED, content = call.argumentsJson)
        repo.commitReply(id, batch)
        repo.appendMessage(id, receipt)
        assertTrue(runCatching { repo.completeRun(id) }.exceptionOrNull() is IllegalStateException)
        repo.finishRun(id)
        assertEquals(listOf(question, original), repo.getMessages(id))
        val interrupted = repo.observeReplyVersions(id).first().getValue(question.id).single()
        assertTrue(interrupted.interrupted)
        assertEquals(listOf(batch, receipt), interrupted.messages)
    }

    @Test
    fun interruptedCandidateRetainsReceiptsAndRecoversThePartialAtMostOnce() = runTest {
        val question = user("question")
        val current = answer("complete")
        val id = saveQuestion(repo.ensureAssistant(), question)
        repo.commitReply(id, current)
        checkNotNull(repo.beginRegeneration(id, question.id, current.id))
        val toolRequest = answer("").copy(toolCalls = listOf(ToolCall("call", "test_tool", "{}")))
        val toolResult = AgentMessage(role = MessageRole.TOOL, toolCallId = "call", toolName = "test_tool", content = "done")
        repo.commitReply(id, toolRequest)
        repo.checkpointReply(id, toolRequest.copy(content = "late checkpoint"))
        repo.appendMessage(id, toolResult)
        val partial = answer("partial")
        repo.checkpointReply(id, partial.copy(isStreaming = true))

        val reopened = repository(db, context.cacheDir.resolve("original"))
        assertEquals(listOf(id), reopened.recoverInterruptedRuns("interrupted"))
        assertTrue(reopened.recoverInterruptedRuns("interrupted").isEmpty())
        assertEquals(listOf(question, current), reopened.getMessages(id))
        val archive = reopened.observeReplyVersions(id).first().getValue(question.id).single()
        assertTrue(archive.interrupted)
        assertEquals(listOf(toolRequest.id, toolResult.id, partial.id), archive.messages.dropLast(1).map { it.id })
        assertEquals(MessageRole.NOTICE, archive.messages.last().role)
        assertNull(reopened.observeRegenerationDraft(id).first())
    }

    @Test
    fun aVoiceOnlyReplyIsOneSearchableUnreadItemAndOneArchivedVersion() = runTest {
        val question = user("What did you find?")
        val id = saveQuestion(repo.ensureAssistant(), question)
        val file = repo.attachmentStore.fileFor("spoken-reply.mp3").apply { writeBytes(byteArrayOf(1)) }
        val voice = MessageAttachment(name = file.name, mimeType = "audio/mpeg", localPath = file.path,
            transcript = "She said \"the 100%_draft\" is ready.")
        val reply = answer("").copy(attachments = listOf(voice), expression = ReplyLayout(listOf(ReplyPart(ReplyKind.VOICE))))
        repo.commitReply(id, reply)
        val preview = db.main.localChatPreviews().first().getValue(id)
        assertEquals(reply.id, preview.lastIncomingId)
        assertEquals(1, preview.incoming)
        assertEquals(com.henry.dalapp.agent.PreviewKind.VOICE, preview.kind)
        assertEquals("", preview.text)
        val match = repo.searchMessages("\"the 100%_DRAFT\"", id).single()
        assertEquals(reply.id, match.messageId)
        assertEquals(voice.transcript, match.content)
        assertTrue(repo.searchMessages(file.path, id).isEmpty())
        assertEquals(listOf(question), repo.beginRegeneration(id, question.id, reply.id))
        val replacement = answer("A new answer")
        repo.commitReply(id, replacement)
        repo.completeRun(id)
        val archived = repo.observeReplyVersions(id).first().getValue(question.id).single()
        assertEquals(listOf(reply), archived.messages)
        assertEquals(listOf(question, replacement), repo.getMessages(id))
        assertTrue(repo.searchMessages("100%_draft", id).isEmpty())
    }

    @Test
    fun interruptedStructuredRegenerationRetainsDeliveredMediaButNotTheDraftOrReplacesTheOldReply() = runTest {
        val question = user("question")
        val id = saveQuestion(repo.ensureAssistant(), question)
        val previous = answer("original answer")
        repo.commitReply(id, previous)
        checkNotNull(repo.beginRegeneration(id, question.id, previous.id))
        val draft = answer("pending").copy(isStreaming = true,
            expression = ReplyLayout(listOf(ReplyPart(ReplyKind.TEXT, 7), ReplyPart(ReplyKind.IMAGE))))
        repo.checkpointReply(id, draft)
        assertEquals(listOf(id), repo.recoverInterruptedRuns("interrupted"))
        assertEquals(listOf(question, previous), repo.getMessages(id))
        assertTrue(repo.observeReplyVersions(id).first().getValue(question.id).single().messages.none { it.id == draft.id })

        checkNotNull(repo.beginRegeneration(id, question.id, previous.id))
        val file = repo.attachmentStore.fileFor("interrupted.png").apply { writeText("image content") }
        val delivered = answer("").copy(expression = ReplyLayout(listOf(ReplyPart(ReplyKind.IMAGE))), attachments = listOf(
            MessageAttachment(name = file.name, mimeType = "image/png", localPath = file.path, kind = AttachmentKind.IMAGE),
        ))
        assertTrue(repo.appendMessage(id, delivered))
        repo.finishRun(id, partial = draft)
        assertEquals(listOf(question, previous), repo.getMessages(id))
        val versions = repo.observeReplyVersions(id).first().getValue(question.id)
        assertTrue(versions.all { it.interrupted && it.messages.none { part -> part.id == draft.id } })
        assertTrue(versions.any { it.messages == listOf(delivered) })
    }

    @Test
    fun archivedAttachmentSurvivesBackupAndUnrelatedDeleteThenFollowsItsQuestion() = runTest {
        val first = user("older question")
        val id = saveQuestion(repo.ensureAssistant(), first)
        val oldReply = answer("earlier answer")
        repo.commitReply(id, oldReply)
        val question = user("latest")
        saveQuestion(id, question)
        val file = repo.attachmentStore.fileFor("archived.png").apply { writeText("image content") }
        val layout = ReplyLayout(listOf(ReplyPart(ReplyKind.TEXT, 6), ReplyPart(ReplyKind.IMAGE), ReplyPart(ReplyKind.TEXT, 5)))
        val previous = answer("before\n\nafter").copy(expression = layout, attachments = listOf(
            MessageAttachment(name = file.name, mimeType = "image/png", localPath = file.path, kind = AttachmentKind.IMAGE),
        ))
        repo.commitReply(id, previous)
        assertEquals(layout, repo.getMessages(id).last().expression)
        val snapshot = repo.snapshotForBackup(includeSecrets = false)
        val item = snapshot.conversations.single()
        val invalid = item.messages.last().copy(expression = ReplyLayout(listOf(ReplyPart(ReplyKind.IMAGE))))
        assertTrue(runCatching { repo.restoreFromBackup(snapshot.copy(
            conversations = listOf(item.copy(messages = item.messages.dropLast(1) + invalid)),
        )) }.exceptionOrNull() is BackupFormatException)
        assertEquals(layout, repo.getMessages(id).last().expression)
        checkNotNull(repo.beginRegeneration(id, question.id, previous.id))
        val current = answer("no attachment")
        repo.commitReply(id, current)
        repo.completeRun(id)
        repo.deleteMessage(id, oldReply.id)
        assertTrue(file.exists())
        val bytes = ByteArrayOutputStream().also { repo.backupManager.export(it, includeSecrets = false) }.toByteArray()

        val restoredDb = memoryDatabases(context)
        try {
            val restored = repository(restoredDb, context.cacheDir.resolve("restored"))
            // A local cleanup candidate may gain a new reference through content-addressed restore.
            val pendingName = "restored-${DalappBackupCodec.sha256Hex(file.readBytes())}"
            restoredDb.main.attachmentCleanupDao().enqueue(listOf(PendingAttachmentDelete(pendingName)))
            restored.backupManager.import(ByteArrayInputStream(bytes)) {}
            restored.openStorage()
            assertTrue(restoredDb.main.attachmentCleanupDao().pending().isEmpty())
            assertEquals(listOf(first, question, current), restored.getMessages(id))
            val archive = restored.observeReplyVersions(id).first().getValue(question.id).single()
            assertEquals(layout, archive.messages.single().expression)
            assertEquals(previous.content, archive.messages.single().content)
            val restoredFile = File(archive.messages.single().attachments.single().localPath)
            assertEquals(restored.attachmentStore.root.canonicalFile, restoredFile.parentFile)
            assertEquals("image content", restoredFile.readText())
            restored.deleteMessage(id, question.id)
            assertTrue(restored.observeReplyVersions(id).first().isEmpty())
            assertFalse(restoredFile.exists())
        } finally {
            restoredDb.close()
        }
    }

    private fun repository(database: LocalDatabases, root: File) = DalappRepository(
        database, AssistantDirectories(root.resolve("assistants"), database.main.memoryDao()),
        root.resolve("skills"), AppPreferencesStore(context), AttachmentStore(root.resolve("attachments")),
    )

    @Test
    fun staleSummaryCannotReplaceHistoryOrConsumeDraftEvenWhenLastIdMatches() = runTest {
        val id = saveQuestion(repo.ensureAssistant(), user("first"))
        val removed = answer("out of date")
        repo.commitReply(id, removed)
        saveQuestion(id, user("second"))
        repo.commitReply(id, answer("latest"))
        val draft = LocalDraft(id, "not sent", emptyList())
        repo.saveDraft(draft)
        val source = repo.getMessages(id)
        val summary = DalappRepository.PendingSummary(AgentMessage(role = MessageRole.CHECKPOINT, content = "old",
            compaction = CompactionRecord(100, 30, 2)), source)
        repo.deleteMessage(id, removed.id)
        val expected = repo.getMessages(id)
        assertEquals(source.last(), expected.last())
        val attempt = runCatching {
            repo.saveQuestion(id, user(draft.text), "model", summary)
        }
        assertTrue(attempt.exceptionOrNull() is DalappRepository.HistoryChanged)
        assertTrue(runCatching { repo.saveSummary(id, summary) }.exceptionOrNull() is DalappRepository.HistoryChanged)
        assertEquals(expected, repo.getMessages(id))
        assertEquals(draft, repo.loadDrafts().single())
        assertFalse(db.main.localChatDao().isRunning(id))
    }

    @Test
    fun liveAndRegeneratedCheckpointsStayOnTheirOwnBranchAndRewindBeforeTheQuestion() = runTest {
        val prior = user("prior")
        val id = saveQuestion(repo.ensureAssistant(), prior)
        repo.commitReply(id, answer("old answer"))
        val latest = user("latest")
        saveQuestion(id, latest)
        val prefix = com.henry.dalapp.agent.PrefixSummary("before", 2)
        val marker = AgentMessage(role = MessageRole.CHECKPOINT, content = "includes latest",
            compaction = CompactionRecord(100, 30, 2, turnStart = prefix))
        val source = repo.getMessages(id)
        val pending = DalappRepository.PendingSummary(marker, source)
        repo.saveRunSummary(id, pending)
        assertTrue(runCatching { repo.saveRunSummary(id, pending) }.exceptionOrNull() is DalappRepository.HistoryChanged)
        val original = answer("original")
        repo.commitReply(id, original)
        val committed = source + marker + original
        assertEquals(committed, repo.getMessages(id))
        val candidate = checkNotNull(repo.beginRegeneration(id, latest.id, original.id))
        assertEquals(listOf("before", "latest"), HistoryProjector.activeSlice(candidate).map { it.content })
        val update = marker.copy(id = "second", content = "replacement")
        repo.saveRunSummary(id, DalappRepository.PendingSummary(update, candidate))
        assertEquals(committed, repo.getMessages(id))
        repo.commitReply(id, answer("done"))
        repo.completeRun(id)
        assertEquals(update, HistoryProjector.currentCheckpoint(repo.getMessages(id)))
        repo.deleteMessage(id, prior.id)
        assertNull(HistoryProjector.currentCheckpoint(repo.getMessages(id)))
    }

    @Test
    fun clearPrivateHistoryDropsAllReplayAndArchivesButKeepsTheAssistantAndSharedFiles() = runTest {
        val owner = repo.createAssistant("Review", identity = "Reviewer", soul = "Careful")
        val other = repo.createAssistant("Other")
        val profile = repo.profileFor(owner)
        assertTrue(repo.memoryFor(owner).saveIfCurrent("keep.md", "remember this", null))
        val work = File(repo.workspaceFor(owner).status.rootPath).resolve("keep.txt").apply {
            parentFile?.mkdirs()
            writeText("work belongs to the assistant")
        }
        fun attachment(name: String) = repo.attachmentStore.fileFor(name).let { file ->
            file.writeText(name)
            MessageAttachment(name = name, mimeType = "text/plain", localPath = file.path)
        }
        val live = attachment("private-live.txt")
        val archived = attachment("private-archived.txt")
        val shared = attachment("private-shared.txt")
        val pending = attachment("private-draft.txt")
        val question = user("old question").copy(attachments = listOf(live, shared, pending))
        val group = repo.groups.create(GroupProfile("Group", listOf(GroupMember(owner, "Review", "Phone"))))
        val groupMessage = GroupEvent(text = "keep in group", attachments = listOf(shared))
        repo.groups.append(group, groupMessage)
        repo.appendMessage(other, user("unrelated"))
        saveQuestion(owner, question)
        val old = answer("archived answer").copy(attachments = listOf(archived))
        repo.commitReply(owner, old)
        checkNotNull(repo.beginRegeneration(owner, question.id, old.id))
        val replacement = answer("bad replay").copy(providerPayloadJson = """{"function_call_output":{"missing_call_id":true}}""")
        repo.commitReply(owner, replacement)
        repo.completeRun(owner)
        val marker = AgentMessage(role = MessageRole.CHECKPOINT, content = "summary", compaction = CompactionRecord(50, 10, 1))
        repo.appendMessage(owner, marker)
        val draft = LocalDraft(owner, "unsent", listOf(pending))
        repo.saveDraft(draft)
        val oldMark = ReadingMark(owner, marker.id, 2, 1, false, null, 0)
        repo.saveReadingMark(oldMark)
        assertEquals(listOf(oldMark), repo.loadReadingMarks())

        repo.clearPrivateHistory(owner, marker.id)
        repo.saveReadingMark(oldMark) // A delayed viewport write cannot revive the deleted marker.

        assertTrue(repo.getMessages(owner).isEmpty())
        assertTrue(repo.observeReplyVersions(owner).first().isEmpty())
        assertTrue(db.main.localChatDao().positions().none { it.owner == owner })
        assertFalse(File(live.localPath).exists())
        assertFalse(File(archived.localPath).exists())
        assertTrue(File(shared.localPath).isFile)
        assertTrue(File(pending.localPath).isFile)
        assertEquals(listOf(draft), repo.loadDrafts())
        assertEquals(groupMessage.id, repo.groups.get(group)?.events?.last()?.id)
        assertEquals("unrelated", repo.getMessages(other).single().content)
        assertEquals(profile, repo.profileFor(owner))
        assertEquals("remember this", repo.memoryFor(owner).readMemory("keep.md"))
        assertEquals("work belongs to the assistant", work.readText())
        val fresh = user("start over")
        saveQuestion(owner, fresh)
        repo.saveReadingMark(oldMark)
        assertTrue(repo.loadReadingMarks().isEmpty())
        val freshMark = ReadingMark(owner, fresh.id, 0, 0, true, fresh.id, 0)
        repo.saveReadingMark(freshMark)
        repo.saveReadingMark(oldMark)
        assertEquals(listOf(freshMark), repo.loadReadingMarks())
        assertEquals(listOf(fresh), repo.getMessages(owner))
    }

    @Test
    fun coldOpenOnlyReclaimsGeneratedMediaWithoutAnyDurableOwner() = runTest {
        val owner = repo.ensureAssistant()
        val snapshots = com.henry.dalapp.media.WorkspaceImageSnapshot(repo.attachmentStore)
        fun generate() = snapshots.saveDocument("note.pdf", "application/pdf", byteArrayOf(1, 2, 3))
        val lost = generate()
        val archived = generate()
        val live = generate()
        val groupOnly = generate()
        val unsent = generate()
        val question = user("question")
        saveQuestion(owner, question)
        val old = answer("first").copy(attachments = listOf(archived))
        repo.commitReply(owner, old)
        checkNotNull(repo.beginRegeneration(owner, question.id, old.id))
        repo.commitReply(owner, answer("replacement").copy(attachments = listOf(live)))
        repo.completeRun(owner)
        val group = repo.groups.create(GroupProfile("Team", listOf(GroupMember(owner, "Owner", "Phone"))))
        repo.groups.append(group, GroupEvent(text = "group", attachments = listOf(groupOnly)))
        repo.saveDraft(LocalDraft(owner, "draft", listOf(unsent)))
        val handoff = snapshots.saveGeneratedImage("handoff.png", "image/png", byteArrayOf(4, 5, 6))
        val target = repo.createAssistant("Receiver")
        val card = Delegation(java.util.UUID.randomUUID().toString(), owner, target, "Receiver", "Check", DelegationStatus.QUEUED)
        repo.delegations.recover()
        repo.appendMessage(owner, delegationBatch(card))
        repo.appendMessage(owner, card.testReceipt(), card)
        assertTrue(repo.delegations.finish(card.id, DelegationStatus.SUCCEEDED, "done", listOf(handoff)))
        val other = repo.attachmentStore.fileFor("media-not-generated.pdf").apply { writeText("keep") }
        val directory = repo.attachmentStore.fileFor("media-1234.pdf").apply { mkdir() }
        // Simulate losing the entire in-memory pending set, including files just committed.
        val next = repository(db, context.cacheDir.resolve("original"))
        next.openStorage()
        assertFalse(File(lost.localPath).exists())
        for (file in listOf(archived, live, groupOnly, unsent, handoff)) assertTrue(File(file.localPath).isFile)
        val pending = generate()
        next.openStorage()
        assertTrue(File(pending.localPath).isFile)
        assertTrue(other.isFile)
        assertTrue(directory.isDirectory)
    }

    @Test
    fun failedClearFileRemovalIsRetriedOnOpenWithoutTouchingOtherFiles() = runTest {
        val root = context.cacheDir.resolve("clear-recovery")
        val (owner, orphan) = LocalDatabases.build(context).use { stores ->
            val local = repository(stores, root)
            val owner = local.ensureAssistant()
            val orphan = local.attachmentStore.fileFor("cleared-file.txt").apply { writeText("private content") }
            local.attachmentStore.fileFor("unrelated-file.txt").writeText("keep")
            val question = user("old question").copy(attachments = listOf(
                MessageAttachment(name = orphan.name, mimeType = "text/plain", localPath = orphan.path),
            ))
            local.saveQuestion(owner, question, "model")
            val reply = answer("done")
            local.commitReply(owner, reply)

            // Make immediate cleanup impossible without relying on filesystem permission quirks.
            assertTrue(orphan.delete())
            assertTrue(orphan.mkdir())
            val obstacle = orphan.resolve("not-an-attachment.txt").apply { writeText("untouched") }
            local.clearPrivateHistory(owner, reply.id)
            assertTrue(local.getMessages(owner).isEmpty())
            assertEquals("untouched", obstacle.readText())
            assertEquals(listOf(orphan.name), stores.main.attachmentCleanupDao().pending())

            assertTrue(obstacle.delete())
            assertTrue(orphan.delete())
            orphan.writeText("private content")
            owner to orphan
        }
        LocalDatabases.build(context).use { stores ->
            val reopened = repository(stores, root)
            reopened.openStorage()
            assertTrue(reopened.getMessages(owner).isEmpty())
            assertFalse(orphan.exists())
            assertEquals("keep", reopened.attachmentStore.fileFor("unrelated-file.txt").readText())
            assertTrue(stores.main.attachmentCleanupDao().pending().isEmpty())
        }
    }

    @Test
    fun clearPrivateHistoryRejectsStaleConfirmationAndActiveAttempts() = runTest {
        val owner = repo.ensureAssistant()
        val question = user("old")
        saveQuestion(owner, question)
        assertTrue(runCatching { repo.clearPrivateHistory(owner, question.id) }.exceptionOrNull() is DalappRepository.PrivateHistoryBusy)
        val reply = answer("current")
        repo.commitReply(owner, reply)
        assertTrue(runCatching { repo.clearPrivateHistory(owner, null) }.exceptionOrNull() is DalappRepository.HistoryChanged)
        assertTrue(runCatching { repo.clearPrivateHistory(owner, question.id) }.exceptionOrNull() is DalappRepository.HistoryChanged)
        checkNotNull(repo.beginRegeneration(owner, question.id, reply.id))
        assertTrue(runCatching { repo.clearPrivateHistory(owner, reply.id) }.exceptionOrNull() is DalappRepository.PrivateHistoryBusy)
        assertEquals(listOf(question, reply), repo.getMessages(owner))
        repo.finishRun(owner)
        repo.clearPrivateHistory(owner, reply.id)
        repo.finishRun(owner, notice = AgentMessage(role = MessageRole.NOTICE, content = "late finish"))
        assertTrue(repo.getMessages(owner).isEmpty())
        assertNull(repo.beginRegeneration(owner, question.id, reply.id))
        repo.clearPrivateHistory(owner, null)
    }

    @Test
    fun latestBareOrCheckpointOnlyQuestionCanReplaceWithoutAnEmptyVersion() = runTest {
        val owner = repo.ensureAssistant()
        val question = user("unanswered")
        saveQuestion(owner, question)
        assertTrue(repo.finishRun(owner))
        assertEquals(listOf(question), repo.beginRegeneration(owner, question.id, question.id))
        assertTrue(repo.finishRun(owner))
        assertTrue(repo.observeReplyVersions(owner).first().isEmpty())

        val marker = AgentMessage(role = MessageRole.CHECKPOINT, content = "previous context",
            compaction = CompactionRecord(100, 30, 0))
        repo.appendMessage(owner, marker)
        assertNull(repo.beginRegeneration(owner, question.id, question.id))
        assertEquals(listOf(question), repo.beginRegeneration(owner, question.id, marker.id))
        val reply = answer("new answer")
        repo.commitReply(owner, reply)
        repo.completeRun(owner)
        assertEquals(listOf(question, reply), repo.getMessages(owner))
        assertTrue(repo.observeReplyVersions(owner).first().isEmpty())
    }

    @Test fun editingAnUnansweredQuestionArchivesItsWordingButNotItsStopMarker() = runTest {
        val question = user("first wording")
        val owner = saveQuestion(repo.ensureAssistant(), question)
        val stop = AgentMessage(role = MessageRole.NOTICE)
        assertTrue(repo.finishRun(owner, notice = stop))
        val edited = question.copy(content = "second wording")
        assertEquals(listOf(edited), repo.beginRegeneration(owner, question.id, stop.id, edited.content))
        val reply = answer("completed")
        repo.commitReply(owner, reply)
        repo.completeRun(owner)
        assertEquals(listOf(edited, reply), repo.getMessages(owner))
        val version = repo.observeReplyVersions(owner).first().getValue(question.id).single()
        assertFalse(version.interrupted)
        assertEquals(question.content, version.messages.single().content)
        assertEquals(MessageRole.USER, version.messages.single().role)
    }

    @Test
    fun editsChangeOneQuestionOnlyOnSuccessAndKeepVersionAttributionThroughRestore() = runTest {
        val file = repo.attachmentStore.fileFor("question.txt").apply { writeText("attachment") }
        val question = user("original wording").copy(attachments = listOf(
            MessageAttachment(name = file.name, mimeType = "text/plain", localPath = file.path),
        ))
        val owner = saveQuestion(repo.ensureAssistant(), question)
        val firstReply = answer("first reply")
        repo.commitReply(owner, firstReply)
        checkNotNull(repo.beginRegeneration(owner, question.id, firstReply.id))
        val secondReply = answer("second reply")
        repo.commitReply(owner, secondReply)
        repo.completeRun(owner)

        val draft = checkNotNull(repo.beginRegeneration(owner, question.id, secondReply.id, "failed wording"))
        assertEquals(listOf(question.copy(content = "failed wording")), draft)
        val snapshot = checkNotNull(repo.observeRegenerationDraft(owner).first()).messages.single()
        assertEquals(MessageRole.USER, snapshot.role)
        assertEquals("failed wording", snapshot.content)
        assertTrue(snapshot.id != question.id && snapshot.attachments.isEmpty())
        assertTrue(repo.finishRun(owner))
        assertEquals(listOf(question, secondReply), repo.getMessages(owner))

        val final = checkNotNull(repo.beginRegeneration(owner, question.id, secondReply.id, "final wording"))
        val summary = AgentMessage(role = MessageRole.CHECKPOINT, compaction = CompactionRecord(100, 30, 0))
        repo.saveRunSummary(owner, DalappRepository.PendingSummary(summary, final))
        val finalReply = answer("final reply")
        repo.commitReply(owner, finalReply)
        repo.completeRun(owner)
        assertEquals(listOf(question.copy(content = "final wording"), summary, finalReply), repo.getMessages(owner))
        val archived = repo.observeReplyVersions(owner).first().getValue(question.id)
        assertEquals(listOf(secondReply, snapshot, firstReply), archived.map { it.messages.last() })
        assertEquals(listOf("original wording", "failed wording", "original wording"),
            archived.map { it.messages.first().content })
        assertTrue(archived.map { it.messages.first().id }.toSet().size == 3)
        assertTrue(archived.all { it.messages.first().role == MessageRole.USER && it.messages.first().attachments.isEmpty() })
        assertTrue(archived[1].interrupted)

        val bytes = ByteArrayOutputStream().also { repo.backupManager.export(it, includeSecrets = false) }.toByteArray()
        memoryDatabases(context).use { restoredDb ->
            val restored = repository(restoredDb, context.cacheDir.resolve("restored-edit"))
            restored.backupManager.import(ByteArrayInputStream(bytes)) {}
            assertEquals(archived, restored.observeReplyVersions(owner).first().getValue(question.id))
            val restoredQuestion = restored.getMessages(owner).first()
            assertEquals(question.id, restoredQuestion.id)
            assertEquals("final wording", restoredQuestion.content)
            assertEquals("attachment", File(restoredQuestion.attachments.single().localPath).readText())
        }
    }

    @Test
    fun continuationClaimsThreeSettledReceiptsWithoutAnyProse() = runTest {
        val question = user("Weather")
        val owner = saveQuestion(repo.ensureAssistant(), question)
        val work = settledWeatherWork()
        repo.commitReply(owner, work.first())
        work.drop(1).forEach { repo.appendMessage(owner, it) }
        val marker = AgentMessage(role = MessageRole.NOTICE, isError = true,
            recovery = ReplyRecovery(receipts = 3))
        assertTrue(repo.finishRun(owner, notice = marker))
        val prior = listOf(question) + work
        assertEquals(prior + marker, repo.getMessages(owner))
        assertNull(repo.beginReplyContinuation(owner, question.id, work.last().id))
        assertNull(repo.beginReplyContinuation(owner, "other question", marker.id))
        val resumed = checkNotNull(repo.beginReplyContinuation(owner, question.id, marker.id))
        assertEquals(prior, resumed.history)
        assertNull(resumed.discardedDraft)
        assertEquals(prior, repo.getMessages(owner))
        assertNull(repo.beginReplyContinuation(owner, question.id, marker.id))
        val final = answer("The weather is clear")
        repo.commitReply(owner, final)
        repo.completeRun(owner)
        assertEquals(prior + final, repo.getMessages(owner))
    }

    @Test
    fun restartingAfterClaimDoesNotRestoreDiscardedDraftOrUnconfirmedProgress() = runTest {
        val question = user("question")
        val owner = saveQuestion(repo.ensureAssistant(), question)
        val draft = answer("old draft")
        val marker = AgentMessage(role = MessageRole.NOTICE, isError = true,
            recovery = ReplyRecovery(receipts = 0, hasPrefix = true))
        assertTrue(repo.finishRun(owner, draft.copy(isStreaming = true), marker))
        val resumed = checkNotNull(repo.beginReplyContinuation(owner, question.id, marker.id))
        assertEquals(listOf(question), resumed.history)
        assertEquals(draft, resumed.discardedDraft)
        assertEquals(ReplyRecovery(receipts = 0), resumed.recovery)
        assertEquals(listOf(question), repo.getMessages(owner))
        assertEquals(listOf(question), repo.snapshotForBackup(false).conversations.single().messages)
        assertEquals(listOf(owner), repo.recoverInterruptedRuns("interrupted"))
        assertTrue(repo.recoverInterruptedRuns("interrupted").isEmpty())
        val recovered = repo.getMessages(owner)
        assertEquals(listOf(question, recovered.last()), recovered)
        assertNull(recovered.last().recovery)
        assertTrue(recovered.last().requiresReview)
        assertNull(repo.beginReplyContinuation(owner, question.id, recovered.last().id))
    }

    @Test
    fun aStopMarkerCannotBeClaimedEvenOverSettledWork() = runTest {
        val question = user("Weather")
        val owner = saveQuestion(repo.ensureAssistant(), question)
        val work = settledWeatherWork()
        repo.commitReply(owner, work.first())
        work.drop(1).forEach { repo.appendMessage(owner, it) }
        val stop = AgentMessage(role = MessageRole.NOTICE, recovery = ReplyRecovery(receipts = 3))
        assertTrue(repo.finishRun(owner, notice = stop))
        assertNull(repo.beginReplyContinuation(owner, question.id, stop.id))
    }

    private fun settledWeatherWork(): List<AgentMessage> {
        val calls = (1..3).map { ToolCall("weather-$it", "test_tool", "{}") }
        return listOf(answer("").copy(toolCalls = calls)) + calls.map { call ->
            AgentMessage(role = MessageRole.TOOL, toolCallId = call.id, toolName = call.name,
                toolStatus = ToolOutcomeStatus.SUCCEEDED, content = "result ${call.id}")
        }
    }

    @Test
    fun aFailureMarkedForReviewCannotBeClaimedAsAContinuation() = runTest {
        val question = user("question")
        val owner = saveQuestion(repo.ensureAssistant(), question)
        val prefix = answer("some prose")
        val marker = AgentMessage(role = MessageRole.NOTICE, isError = true, requiresReview = true,
            recovery = ReplyRecovery(receipts = 0, hasPrefix = true))
        assertTrue(repo.finishRun(owner, prefix.copy(isStreaming = true), marker))
        assertNull(repo.beginReplyContinuation(owner, question.id, marker.id))
        assertEquals(listOf(question, prefix, marker), repo.getMessages(owner))
        val snapshot = repo.snapshotForBackup(false)
        assertEquals(marker, snapshot.conversations.single().messages.last())
    }

    @Test
    fun resumingAnEditedCandidateRetainsItsOnlySnapshotAndPromotesOnlyAfterSuccess() = runTest {
        val file = repo.attachmentStore.fileFor("candidate.txt").apply { writeText("input") }
        val question = user("old question").copy(attachments = listOf(
            MessageAttachment(name = file.name, mimeType = "text/plain", localPath = file.path),
        ))
        val owner = saveQuestion(repo.ensureAssistant(), question)
        val original = answer("old answer")
        repo.commitReply(owner, original)
        val edit = question.copy(content = "edited question")
        checkNotNull(repo.beginRegeneration(owner, question.id, original.id, edit.content))
        val snapshot = checkNotNull(repo.observeRegenerationDraft(owner).first()).messages.single()
        val work = settledWeatherWork()
        repo.commitReply(owner, work.first())
        work.drop(1).forEach { repo.appendMessage(owner, it) }
        val marker = AgentMessage(role = MessageRole.NOTICE, isError = true,
            recovery = ReplyRecovery(receipts = 3))
        assertTrue(repo.finishRun(owner, notice = marker))
        val active = listOf(question, original)
        assertEquals(active, repo.getMessages(owner))
        val versions = repo.observeReplyVersions(owner).first()
        val candidate = checkNotNull(latestRegenerationContinuation(active, versions))
        assertEquals(marker, candidate.notice)
        assertNull(latestRegenerationContinuation(active.dropLast(1), versions))
        assertNull(repo.beginReplyContinuation(owner, question.id, question.id, candidate.versionId, marker.id))
        assertNull(repo.beginReplyContinuation(owner, question.id, original.id, candidate.versionId))
        assertNull(repo.beginReplyContinuation(owner, question.id, original.id, candidate.versionId, "stale marker"))
        val resumed = checkNotNull(repo.beginReplyContinuation(owner, question.id, original.id, candidate.versionId, marker.id))
        assertEquals(listOf(edit) + work, resumed.history)
        assertNull(resumed.discardedDraft)
        assertEquals(active, repo.getMessages(owner))
        assertEquals(listOf(snapshot) + work, repo.observeRegenerationDraft(owner).first()?.messages)
        assertNull(repo.beginReplyContinuation(owner, question.id, original.id, candidate.versionId, marker.id))

        val final = answer("edited answer")
        repo.commitReply(owner, final)
        repo.completeRun(owner)
        val committed = repo.getMessages(owner)
        assertEquals(listOf(edit) + work + final, committed)
        val stored = repo.observeReplyVersions(owner).first()
        assertEquals(original, stored.getValue(question.id).single().messages.last())
        assertNull(latestRegenerationContinuation(committed, stored))
    }

    @Test
    fun deletingAQuestionCannotMakeItsFailureResumableFromAnEarlierQuestion() = runTest {
        val previous = user("previous question")
        val owner = saveQuestion(repo.ensureAssistant(), previous)
        assertTrue(repo.finishRun(owner))
        val question = user("this question")
        saveQuestion(owner, question)
        val prefix = answer("partial prose")
        val marker = AgentMessage(role = MessageRole.NOTICE, isError = true,
            recovery = ReplyRecovery(receipts = 0, hasPrefix = true))
        assertTrue(repo.finishRun(owner, prefix.copy(isStreaming = true), marker))
        repo.deleteMessage(owner, question.id)
        assertEquals(listOf(previous, prefix, marker.copy(recovery = null)), repo.getMessages(owner))
        assertNull(repo.beginReplyContinuation(owner, previous.id, marker.id))
    }

    private suspend fun saveQuestion(id: String, question: AgentMessage, checkpoint: AgentMessage? = null) =
        repo.saveQuestion(id, question, "model",
            checkpoint?.let { DalappRepository.PendingSummary(it, repo.getMessages(id)) })

    private fun answer(text: String) = AgentMessage(role = MessageRole.ASSISTANT, content = text)
    private fun user(text: String) = AgentMessage(role = MessageRole.USER, content = text)
}
