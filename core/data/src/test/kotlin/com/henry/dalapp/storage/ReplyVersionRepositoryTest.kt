package com.henry.dalapp.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.HistoryProjector
import com.henry.dalapp.agent.CompactionRecord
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
    private lateinit var db: DalappDatabase
    private lateinit var repo: DalappRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, DalappDatabase::class.java).build()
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

        assertNull(repo.observeRegenerationDraft(id).first())
        assertEquals(prefix + listOf(toolRequest, toolResult, newReply), repo.getMessages(id))
        val archive = repo.observeReplyVersions(id).first().getValue(latest.id).single()
        assertEquals(listOf(previousReply, afterQuestion), archive.messages)
        assertFalse(archive.interrupted)
        assertEquals(listOf(id), db.conversationDao().getAll().map { it.id })

        checkNotNull(repo.beginRegeneration(id, latest.id, newReply.id))
        val emptyDraft = checkNotNull(repo.observeRegenerationDraft(id).first())
        assertEquals(latest.id, emptyDraft.questionId)
        assertTrue(emptyDraft.messages.isEmpty())
        assertEquals(listOf(archive), repo.observeReplyVersions(id).first().getValue(latest.id))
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
    fun archivedAttachmentSurvivesBackupAndUnrelatedDeleteThenFollowsItsQuestion() = runTest {
        val first = user("older question")
        val id = saveQuestion(repo.ensureAssistant(), first)
        val oldReply = answer("earlier answer")
        repo.commitReply(id, oldReply)
        val question = user("latest")
        saveQuestion(id, question)
        val file = repo.attachmentStore.fileFor("archived.png").apply { writeText("image content") }
        val previous = answer("answer with file").copy(attachments = listOf(
            MessageAttachment(name = file.name, mimeType = "image/png", localPath = file.path),
        ))
        repo.commitReply(id, previous)
        checkNotNull(repo.beginRegeneration(id, question.id, previous.id))
        val current = answer("no attachment")
        repo.commitReply(id, current)
        repo.deleteMessage(id, oldReply.id)
        assertTrue(file.exists())
        val bytes = ByteArrayOutputStream().also { repo.backupManager.export(it, includeSecrets = false) }.toByteArray()

        val restoredDb = Room.inMemoryDatabaseBuilder(context, DalappDatabase::class.java).build()
        try {
            val restored = repository(restoredDb, context.cacheDir.resolve("restored"))
            restored.backupManager.import(ByteArrayInputStream(bytes))
            assertEquals(listOf(first, question, current), restored.getMessages(id))
            val archive = restored.observeReplyVersions(id).first().getValue(question.id).single()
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

    private fun repository(database: DalappDatabase, root: File) = DalappRepository(
        database, AssistantDirectories(root.resolve("assistants"), database.memoryDao()),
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
        assertFalse(db.localChatDao().isRunning(id))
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
        assertEquals(update, HistoryProjector.currentCheckpoint(repo.getMessages(id)))
        repo.deleteMessage(id, prior.id)
        assertNull(HistoryProjector.currentCheckpoint(repo.getMessages(id)))
    }

    private suspend fun saveQuestion(id: String, question: AgentMessage, checkpoint: AgentMessage? = null) =
        repo.saveQuestion(id, question, "model",
            checkpoint?.let { DalappRepository.PendingSummary(it, repo.getMessages(id)) })

    private fun answer(text: String) = AgentMessage(role = MessageRole.ASSISTANT, content = text)
    private fun user(text: String) = AgentMessage(role = MessageRole.USER, content = text)
}
