package com.henry.dalapp.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolReceipts
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 更新父行时不得级联删除子行。
 * 真实故障：会话/供应商用 INSERT OR REPLACE 更新，SQLite 先删旧行触发 ON DELETE CASCADE，
 * 切换模型后整段聊天记录被清空。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ParentUpdateKeepsChildrenTest {

    private lateinit var db: DalappDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            DalappDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun updatingConversationKeepsMessages() = runTest {
        val dao = db.conversationDao()
        val repo = localRepo()
        val owner = repo.ensureAssistant()
        val question = AgentMessage(id = "u1", role = MessageRole.USER, content = "你好啊")
        repo.submit(owner, question)
        repo.commitReply(owner, AgentMessage(id = "a1", role = MessageRole.ASSISTANT, content = "你好"))
        repo.completeRun(owner)
        val conv = checkNotNull(dao.findById(owner))
        dao.upsert(conv.copy(presetId = "m2"))

        assertEquals("m2", dao.findById(owner)?.presetId)
        assertEquals(listOf("u1", "a1"), dao.getMessages(owner).map { it.id })
        assertEquals(true, repo.getConversation(owner)?.isAssistant)
    }

    @Test
    fun failedTaskLogWriteDoesNotLeaveAnEmptyLogOrOverwriteAssistantHistory() = runTest {
        val repo = localRepo()
        val owner = repo.ensureAssistant()
        val question = AgentMessage(id = "shared-id", role = MessageRole.USER, content = "original")
        repo.submit(owner, question)
        repo.completeRun(owner)
        val dao = db.conversationDao()
        val log = ConversationEntity("run-log", "Task run", journalHomeKey = java.util.UUID.randomUUID().toString())
        val failed = runCatching { dao.startConversation(log, listOf(question.toEntity(log.id, 0))) }
        assertEquals(true, failed.isFailure)
        assertEquals(null, dao.findById(log.id))
        assertEquals(listOf(question), repo.getMessages(owner))
    }

    @Test
    fun translationAndSharedAttachmentSurviveDeletingAnotherAssistant() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = context.cacheDir
        val files = AttachmentStore(root.resolve("attachments"))
        val repo = DalappRepository(db, AssistantDirectories(root.resolve("assistants"), db.memoryDao()),
            root.resolve("skills"), AppPreferencesStore(context), files)
        val file = files.fileFor("att_shared.txt").apply { writeText("sample") }
        val attachment = MessageAttachment(name = file.name, mimeType = "text/plain", localPath = file.path)
        val question = AgentMessage(role = MessageRole.USER, content = "q", attachments = listOf(attachment))
        val owner = repo.ensureAssistant()
        val other = repo.createAssistant("Other")
        repo.submit(owner, question)
        repo.completeRun(owner)
        repo.submit(other, AgentMessage(role = MessageRole.USER, content = "shared", attachments = listOf(attachment)))
        repo.completeRun(other)
        repo.updateMessageTranslation(question.id, "translation")
        repo.deleteConversation(other)
        assertEquals(true, file.exists())
        repo.appendMessage(owner, AgentMessage(role = MessageRole.ASSISTANT, content = "answer"))
        assertEquals(listOf("translation", null), repo.getMessages(owner).map { it.translation })
        repo.deleteMessage(owner, question.id)
        assertEquals(false, file.exists())
        assertEquals("answer", repo.getMessages(owner).single().content)
    }

    @Test
    fun deletingToolBatchLeavesLaterReceiptWithReusedId() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = context.cacheDir
        val repo = DalappRepository(db, AssistantDirectories(root.resolve("assistants"), db.memoryDao()),
            root.resolve("skills"), AppPreferencesStore(context), AttachmentStore(root.resolve("attachments")))
        val owner = repo.ensureAssistant()
        val call = ToolCall("local", "write", "{}", providerId = "reused")
        val first = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call))
        val firstResult = AgentMessage(role = MessageRole.TOOL, toolCallId = "reused", content = "declined")
        val second = first.copy(id = "second")
        val laterResult = firstResult.copy(id = "later", content = "done")
        val rows = listOf(first, firstResult, second, laterResult)
        rows.forEach { assertEquals(true, repo.appendMessage(owner, it)) }
        val pending = ToolReceipts(rows.dropLast(1))
        assertEquals(second.id, pending.latestBatchId)
        assertEquals(firstResult, pending[first.id][call.id])
        assertEquals(emptyMap<String, AgentMessage>(), pending[second.id])
        repo.deleteMessage(owner, first.id)
        assertEquals(listOf(second, laterResult), repo.getMessages(owner))
    }

    @Test
    fun updatingProviderProfileKeepsModels() = runTest {
        val dao = db.providerProfileDao()
        val profile = ProviderProfileEntity(
            id = "p1", name = "中转", provider = "ANTHROPIC", baseUrl = "https://example.invalid",
            apiKey = "", modelListAuth = "BEARER", updatedAt = 1,
        )
        dao.saveProfileWithModels(profile, listOf(
            ProviderModelEntity(
                id = "m1", profileId = "p1", modelId = "claude", displayName = "claude",
                contextLength = 200_000, maxOutputTokens = 32_000, supportsVision = true,
                supportsReasoning = true, supportsTools = true, reasoningLevel = "AUTO",
                temperature = null, sortOrder = 0,
            ),
        ))

        dao.upsertProfile(profile.copy(name = "改名", updatedAt = 2))

        assertEquals(listOf("m1"), dao.getModelsForProfile("p1").map { it.id })
    }

    private fun localRepo(): DalappRepository {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = context.cacheDir
        return DalappRepository(db, AssistantDirectories(root.resolve("assistants"), db.memoryDao()),
            root.resolve("skills"), AppPreferencesStore(context), AttachmentStore(root.resolve("attachments")))
    }

    private suspend fun DalappRepository.submit(owner: String, message: AgentMessage) =
        saveQuestion(owner, message, "preset")

    @Test fun interruptedReplyIsRecoveredOnceAndNeverReplaysToolCalls() = runTest {
        val repo = localRepo()
        val question = AgentMessage(role = MessageRole.USER, content = "q")
        val owner = repo.ensureAssistant()
        repo.saveDraft(LocalDraft(owner, "q", emptyList()))
        val id = repo.submit(owner, question)
        assertEquals(emptyList<LocalDraft>(), repo.loadDrafts())
        val fragment = AgentMessage(role = MessageRole.ASSISTANT, content = "partial", isStreaming = true,
            toolCalls = listOf(ToolCall("1", "write", "{}")))
        repo.checkpointReply(id, fragment)
        val later = LocalDraft(id, "next question", emptyList())
        repo.saveDraft(later)
        val reopened = localRepo()
        assertEquals(listOf(id), reopened.recoverInterruptedRuns("interrupted"))
        assertEquals(emptyList<String>(), reopened.recoverInterruptedRuns("interrupted"))
        assertEquals(listOf(later), reopened.loadDrafts())
        val saved = reopened.getMessages(id)
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.NOTICE), saved.map { it.role })
        assertEquals(fragment.content, saved[1].content)
        assertEquals(emptyList<ToolCall>(), saved[1].toolCalls)
        assertEquals(true, saved.last().isError)
    }

    @Test fun lateStreamDuringApprovalCannotDuplicateACommittedReplyOnRestart() = runTest {
        val repo = localRepo()
        val id = repo.submit(repo.ensureAssistant(), AgentMessage(role = MessageRole.USER, content = "q"))
        val answer = AgentMessage(role = MessageRole.ASSISTANT, content = "completed",
            toolCalls = listOf(ToolCall("a", "write", "{}")))
        repo.commitReply(id, answer)
        repo.checkpointReply(id, answer.copy(content = "stale"))
        val reopened = localRepo()
        assertEquals(listOf(id), reopened.recoverInterruptedRuns("interrupted"))
        assertEquals(emptyList<String>(), reopened.recoverInterruptedRuns("interrupted"))
        val messages = reopened.getMessages(id)
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.NOTICE), messages.map { it.role })
        assertEquals(answer.content, messages[1].content)
        assertEquals(answer.toolCalls, messages[1].toolCalls)
    }

    @Test fun failedSendRetainsEditorAndSuccessfulSendTransfersFileOwnership() = runTest {
        val repo = localRepo()
        val file = repo.attachmentStore.fileFor("att_retain.txt").apply { writeText("sample") }
        val files = listOf(MessageAttachment(name = file.name, mimeType = "text/plain", localPath = file.path))
        val question = AgentMessage(role = MessageRole.USER, content = "q", attachments = files)
        val owner = repo.ensureAssistant()
        val draft = LocalDraft(owner, question.content, files)
        repo.saveDraft(draft)
        val previous = repo.createAssistant("Previous")
        repo.submit(previous, question)
        repo.completeRun(previous)
        assertEquals(true, runCatching { repo.submit(owner, question) }.isFailure)
        assertEquals(listOf(draft), repo.loadDrafts())
        assertEquals(emptyList<AgentMessage>(), repo.getMessages(owner))
        assertEquals(listOf(question), repo.getMessages(previous))
        repo.deleteConversation(previous)
        assertEquals(true, file.exists())
        val id = repo.submit(owner, question)
        val mark = ReadingMark(id, question.id, 0, 42, false, null, 0)
        repo.saveReadingMark(mark)
        val answer = AgentMessage(role = MessageRole.ASSISTANT, content = "a")
        repo.checkpointReply(id, answer)
        repo.commitReply(id, answer)
        repo.checkpointReply(id, answer)
        assertEquals(emptyList<String>(), repo.recoverInterruptedRuns("interrupted"))
        assertEquals(listOf(mark), repo.loadReadingMarks())
        assertEquals(true, file.exists())
        repo.deleteConversation(id)
        assertEquals(emptyList<ReadingMark>(), repo.loadReadingMarks())
        assertEquals(false, file.exists())
    }
}
