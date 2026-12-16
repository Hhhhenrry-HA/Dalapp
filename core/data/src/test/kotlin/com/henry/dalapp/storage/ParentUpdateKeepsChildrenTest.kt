package com.henry.dalapp.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.MarkdownSkillRepository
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
        val conv = ConversationEntity(id = "c1", title = "你好啊", presetId = "m1")
        dao.upsert(conv)
        dao.upsertMessage(MessageEntity(id = "u1", conversationId = "c1", position = 0, role = "USER", content = "你好啊"))
        dao.upsertMessage(MessageEntity(id = "a1", conversationId = "c1", position = 1, role = "ASSISTANT", content = "你好"))

        dao.upsert(conv.copy(presetId = "m2"))

        assertEquals("m2", dao.findById("c1")?.presetId)
        assertEquals(listOf("u1", "a1"), dao.getMessages("c1").map { it.id })
    }

    @Test
    fun editedBranchKeepsOriginalTranscriptAndSharedFiles() = runTest {
        val dao = db.conversationDao()
        val parent = ConversationEntity(id = "c1", title = "origin")
        val first = MessageEntity("q", parent.id, 0, "USER", "before", attachmentsJson = "[{}]", translation = "old")
        val original = listOf(first, MessageEntity("a", parent.id, 1, "ASSISTANT", "answer"),
            MessageEntity("next", parent.id, 2, "USER", "later"))
        dao.startConversation(parent, original)
        val (branch, history) = parent.branchThrough(dao.getMessages(parent.id), first.id, "edited", "branch")
        dao.startConversation(branch, history)
        assertEquals(original, dao.getMessages(parent.id))
        val edited = dao.getMessages(branch.id).single()
        assertEquals("edited", edited.content)
        assertEquals(null, edited.translation)
        assertEquals(first.attachmentsJson, edited.attachmentsJson)
        dao.deleteById(parent.id)
        assertEquals(edited, dao.getMessages(branch.id).single())
    }

    @Test
    fun failedFirstWriteLeavesNoEmptyConversationOrOverwrittenMessage() = runTest {
        val dao = db.conversationDao()
        val original = ConversationEntity("c1", "origin")
        val message = MessageEntity("q", original.id, 0, "USER", "original")
        dao.startConversation(original, listOf(message))
        val next = ConversationEntity("c2", "next")
        val failed = runCatching { dao.startConversation(next, listOf(message.copy(conversationId = next.id))) }
        assertEquals(true, failed.isFailure)
        assertEquals(null, dao.findById(next.id))
        assertEquals(listOf(message), dao.getMessages(original.id))
    }

    @Test
    fun translationAndBranchDeletionKeepOriginalConversationWritable() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = context.cacheDir
        val files = AttachmentStore(root.resolve("attachments"))
        val repo = DalappRepository(db, MarkdownMemoryRepository(root.resolve("memory"), db.memoryDao()),
            MarkdownSkillRepository(root.resolve("skills")), AppPreferencesStore(context), files)
        val file = files.fileFor("att_shared.txt").apply { writeText("sample") }
        val attachment = MessageAttachment(name = file.name, mimeType = "text/plain", localPath = file.path)
        val question = AgentMessage(role = MessageRole.USER, content = "q", attachments = listOf(attachment))
        val parent = ConversationEntity("source", "original")
        db.conversationDao().startConversation(parent, listOf(question.toEntity(parent.id, 0)))
        repo.updateMessageTranslation(question.id, "translation")
        val branch = repo.branchConversation(parent.id, question.id, null, "copy")
        repo.deleteConversation(branch)
        assertEquals(true, file.exists())
        repo.appendMessage(parent.id, AgentMessage(role = MessageRole.ASSISTANT, content = "answer"))
        assertEquals(listOf("translation", null), repo.getMessages(parent.id).map { it.translation })
        repo.deleteMessage(parent.id, question.id)
        assertEquals(false, file.exists())
        assertEquals("answer", repo.getMessages(parent.id).single().content)
    }

    @Test
    fun deletingToolBatchLeavesLaterReceiptWithReusedId() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = context.cacheDir
        val repo = DalappRepository(db, MarkdownMemoryRepository(root.resolve("memory"), db.memoryDao()),
            MarkdownSkillRepository(root.resolve("skills")), AppPreferencesStore(context), AttachmentStore(root.resolve("attachments")))
        val parent = ConversationEntity("source", "original")
        val call = ToolCall("local", "write", "{}", providerId = "reused")
        val first = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call))
        val firstResult = AgentMessage(role = MessageRole.TOOL, toolCallId = "reused", content = "declined")
        val second = first.copy(id = "second")
        val laterResult = firstResult.copy(id = "later", content = "done")
        val rows = listOf(first, firstResult, second, laterResult)
        db.conversationDao().startConversation(parent, rows.mapIndexed { i, row -> row.toEntity(parent.id, i) })
        val pending = ToolReceipts(rows.dropLast(1))
        assertEquals(second.id, pending.latestBatchId)
        assertEquals(firstResult, pending[first.id][call.id])
        assertEquals(emptyMap<String, AgentMessage>(), pending[second.id])
        repo.deleteMessage(parent.id, first.id)
        assertEquals(listOf(second, laterResult), repo.getMessages(parent.id))
    }

    @Test
    fun updatingProviderProfileKeepsModels() = runTest {
        val dao = db.providerProfileDao()
        val profile = ProviderProfileEntity(
            id = "p1", name = "中转", provider = "ANTHROPIC", baseUrl = "https://example.invalid",
            apiKey = "", modelListAuth = "BEARER", updatedAt = 1,
        )
        dao.upsertProfile(profile)
        dao.upsertModel(
            ProviderModelEntity(
                id = "m1", profileId = "p1", modelId = "claude", displayName = "claude",
                contextLength = 200_000, maxOutputTokens = 32_000, supportsVision = true,
                supportsReasoning = true, supportsTools = true, reasoningLevel = "AUTO",
                temperature = null, sortOrder = 0,
            ),
        )

        dao.upsertProfile(profile.copy(name = "改名", updatedAt = 2))

        assertEquals(listOf("m1"), dao.getModelsForProfile("p1").map { it.id })
    }

    private fun localRepo(): DalappRepository {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = context.cacheDir
        return DalappRepository(db, MarkdownMemoryRepository(root.resolve("memory"), db.memoryDao()),
            MarkdownSkillRepository(root.resolve("skills")), AppPreferencesStore(context), AttachmentStore(root.resolve("attachments")))
    }

    private suspend fun DalappRepository.submit(owner: String?, message: AgentMessage) =
        saveQuestion(owner, message, "title", "preset", ReasoningLevel.AUTO, ApprovalMode.ASK, "workspace")

    @Test fun interruptedReplyIsRecoveredOnceAndNeverReplaysToolCalls() = runTest {
        val repo = localRepo()
        val question = AgentMessage(role = MessageRole.USER, content = "q")
        repo.saveDraft(LocalDraft(null, "q", emptyList()))
        val id = repo.submit(null, question)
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
        val id = repo.submit(null, AgentMessage(role = MessageRole.USER, content = "q"))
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
        val draft = LocalDraft(null, question.content, files)
        repo.saveDraft(draft)
        val parent = ConversationEntity("previous", "first")
        db.conversationDao().startConversation(parent, listOf(question.toEntity(parent.id, 0)))
        assertEquals(true, runCatching { repo.submit(null, question) }.isFailure)
        assertEquals(listOf(draft), repo.loadDrafts())
        repo.deleteConversation(parent.id)
        assertEquals(true, file.exists())
        val id = repo.submit(null, question)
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
