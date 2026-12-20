package com.henry.dalapp.storage

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.session.resolvePreset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

internal fun delegationBatch(vararg cards: Delegation) = AgentMessage(
    role = MessageRole.ASSISTANT, toolCalls = cards.map { ToolCall(it.id, Delegation.TOOL_NAME, "{}") },
)

internal fun Delegation.testReceipt() = AgentMessage(
    role = MessageRole.TOOL, toolName = Delegation.TOOL_NAME, toolCallId = id, toolStatus = ToolOutcomeStatus.SUCCEEDED,
    content = """{"ok":true,"id":"$id","targetId":"$targetId","targetName":"$targetName","title":"$title","status":"queued"}""",
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AssistantStorageTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val preferenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val databases = mutableListOf<LocalDatabases>()

    private fun newRepository(): DalappRepository {
        val root = context.cacheDir.resolve(UUID.randomUUID().toString()).apply { mkdirs() }
        val db = memoryDatabases(context).also(databases::add)
        val preferences = AppPreferencesStore(PreferenceDataStoreFactory.create(scope = preferenceScope) { root.resolve("prefs.preferences_pb") },
            ProviderPreferences(encrypt = { it }, decrypt = { it }))
        return DalappRepository(db, AssistantDirectories(root.resolve("assistants"), db.main.memoryDao()),
            root.resolve("skills"), preferences, AttachmentStore(root.resolve("attachments")))
    }

    @After fun tearDown() {
        databases.forEach { it.close() }
        preferenceScope.cancel()
    }

    private suspend fun insertTaskLog(id: String, title: String, message: AgentMessage): String {
        val dao = databases.last().main.conversationDao()
        dao.startConversation(ConversationEntity(id, title, journalHomeKey = UUID.randomUUID().toString()), listOf(message.toEntity(id, 0)))
        return id
    }

    private fun fileDatabaseName(): String {
        val database = LocalDatabases.build(context)
        return try { checkNotNull(database.main.openHelper.databaseName) } finally { database.close() }
    }

    private fun seedDatabase(version: Int): String {
        val name = fileDatabaseName()
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { raw ->
            raw.execSQL("CREATE TABLE sentinel (id INTEGER PRIMARY KEY)")
            raw.execSQL("INSERT INTO sentinel VALUES (17)")
            raw.version = version
        }
        return name
    }

    private suspend fun <T> withFileRepository(root: File, block: suspend (DalappRepository) -> T): T {
        val database = LocalDatabases.build(context)
        try {
            return block(DalappRepository(database, AssistantDirectories(root.resolve("assistants"), database.main.memoryDao()),
                root.resolve("skills"), AppPreferencesStore(context), AttachmentStore(root.resolve("attachments"))))
        } finally { database.close() }
    }

    @Test fun newerDatabaseIsRefusedWithoutReplacingItsContents() = runTest {
        val name = seedDatabase(version = DATABASE_VERSION + 1)
        val root = context.cacheDir.resolve(UUID.randomUUID().toString())
        withFileRepository(root) { repo ->
            assertTrue(runCatching { repo.openStorage() }.isFailure)
            assertFalse(root.resolve("skills").exists())
        }
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { raw ->
            assertEquals(DATABASE_VERSION + 1, raw.version)
            raw.rawQuery("SELECT id FROM sentinel", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(17, cursor.getInt(0))
            }
        }
    }

    @Test fun corruptCurrentDatabaseIsRefusedWithoutReplacingItsContents() = runTest {
        val root = context.cacheDir.resolve(UUID.randomUUID().toString())
        val id = withFileRepository(root) { repo ->
            repo.openStorage()
            repo.createAssistant("Preserve this assistant")
        }
        val name = fileDatabaseName()
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { raw ->
            assertEquals(DATABASE_VERSION, raw.version)
            raw.execSQL("UPDATE room_master_table SET identity_hash = 'invalid-identity'")
        }
        withFileRepository(root) { repo ->
            assertTrue(runCatching { repo.openStorage() }.isFailure)
        }
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { raw ->
            assertEquals(DATABASE_VERSION, raw.version)
            raw.rawQuery("SELECT title FROM conversations WHERE id = ?", arrayOf(id)).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Preserve this assistant", cursor.getString(0))
            }
        }
    }

    @Test fun failedOpenPreservesUnreadableCredentialsAndDoesNotInstallSkillsUntilRetry() = runTest {
        val repo = newRepository()
        val dao = databases.last().services.sshEnvironmentDao()
        val unreadable = SshEnvironmentEntity("test", "Test", "host.invalid", username = "test", encryptedPassword = "not-encrypted")
        dao.upsert(unreadable)
        val skills = repo.attachmentStore.root.resolveSibling("skills")
        repeat(2) {
            assertTrue(runCatching { repo.openStorage() }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(unreadable, dao.findById(unreadable.id))
            assertFalse(skills.exists())
        }
        dao.upsert(unreadable.copy(encryptedPassword = ""))
        repo.openStorage()
        assertTrue(skills.isDirectory)
    }

    @Test fun concurrentBootstrapCreatesOnlyOneDefaultAndNewAssistantsHaveIndependentIdentity() = runTest {
        val repo = newRepository()
        val default = List(4) { async { repo.ensureAssistant() } }.awaitAll().distinct().single()
        assertEquals(listOf(default), repo.observeConversations().first().map { it.id })
        assertEquals(ResidentProfile(), repo.profileFor(default))
        assertTrue(repo.getMessages(default).isEmpty())
        assertTrue(repo.memoryFor(default).saveIfCurrent("topic.md", "Private to the default", null))
        val next = repo.createAssistant(repo.profileFor(default).name, "new identity", "new soul")
        assertNotEquals(default, next)
        assertEquals("new identity", repo.profileFor(next).identity)
        assertEquals("new soul", repo.profileFor(next).soul)
        assertTrue(repo.observeMemories(next).first().isEmpty())
        assertNull(repo.memoryFor(next).readMemory("topic.md"))
    }

    @Test fun sharedProfileConflictsAndScopedMemoryAreIsolatedAndDeletingDoesNotRecreateNotes() = runTest {
        val repo = newRepository()
        val first = repo.ensureAssistant()
        assertTrue(repo.memoryFor(first).saveIfCurrent("first-only.md", "Private note", null))
        val second = repo.createAssistant("Second", identity = "second identity")
        val oldFirst = repo.profileFor(first)
        val oldSecond = repo.observeProfile(second).first()
        assertTrue(repo.replaceProfile(first, oldFirst, oldFirst.copy(name = "Renamed", identity = "first only", user = "Shared now")))
        assertEquals("Renamed", repo.getConversation(first)?.title)
        assertFalse(repo.replaceProfile(second, oldSecond, oldSecond.copy(soul = "stale")))
        assertEquals(oldSecond.copy(user = "Shared now"), repo.profileFor(second))
        val a = repo.memoryFor(first)
        val b = repo.memoryFor(second)
        assertTrue(a.saveIfCurrent("same.md", "almondword", null))
        assertTrue(b.saveIfCurrent("same.md", "cranberryword", null))
        assertEquals(listOf("almondword"), a.search("almondword").map { it.body })
        assertTrue(a.search("cranberryword").isEmpty())
        assertTrue(b.search("almondword").isEmpty())
        val secondNote = repo.observeMemories(second).first().single()
        assertFalse(a.deleteIfCurrent(secondNote))
        assertTrue(b.deleteIfCurrent(secondNote))
        assertTrue(b.saveIfCurrent("same.md", "still here", null))
        assertTrue(runCatching { b.readMemory("../same.md") }.isFailure)

        repo.deleteConversation(first)
        assertNull(repo.getConversation(first))
        assertTrue(repo.observeMemories(first).first().isEmpty())
        assertTrue(runCatching { repo.observeProfile(first).first() }.exceptionOrNull() is IllegalStateException)
        assertNull(runCatching { a.files.readDocument("same.md") }.getOrNull())
        assertFalse(repo.replaceProfile(first, oldFirst, oldFirst))
        val afterDelete = repo.snapshotForBackup(false)
        assertFalse(first in afterDelete.assistantMemories)
        assertEquals("Shared now", afterDelete.assistantHome.user)
        assertEquals("still here", b.readMemory("same.md"))
        assertEquals(second, repo.ensureAssistant())
        repo.deleteConversation(second)
        val replacement = repo.ensureAssistant()
        assertNotEquals(first, replacement)
        assertNotEquals(second, replacement)
        assertEquals(ResidentProfile(user = "Shared now"), repo.profileFor(replacement))
        assertNull(repo.memoryFor(replacement).readMemory("first-only.md"))
    }

    @Test fun firstQuestionsBindTheActualModelEvenWhenAssistantsPredateProviderSetup() = runTest {
        val repo = newRepository()
        val caller = repo.ensureAssistant()
        val recipient = repo.createAssistant("Recipient")
        val model = ModelPreset(id = "original", name = "Original", model = "one")
        val other = model.copy(id = "other", model = "two")
        val unbound = checkNotNull(repo.getConversation(recipient))
        assertNull(unbound.presetId)
        repo.saveQuestion(caller, question("Start"), model.id)
        repo.appendAssistantQuestion(unbound, question("Research"), model.id)
        for (id in listOf(caller, recipient)) {
            repo.completeRun(id)
            val owner = checkNotNull(repo.getConversation(id))
            assertEquals(model.id, owner.presetId)
            assertEquals(model, owner.resolvePreset(listOf(other, model), other.id))
            assertNull(owner.resolvePreset(listOf(other), other.id))
        }
    }

    @Test fun delegatedAdmissionRejectsStaleConfigurationAndCannotOverwriteRunningAssistantOrDraft() = runTest {
        val repo = newRepository()
        val id = repo.ensureAssistant()
        repo.saveDraft(LocalDraft(id, "My private unsent question", emptyList()))
        val old = checkNotNull(repo.getConversation(id))
        val current = checkNotNull(repo.updateConversation(id) { it.copy(presetId = "model", approvalMode = ApprovalMode.AUTO) })
        val selection = repo.preferences.current().lastConversationId
        assertTrue(runCatching { repo.appendAssistantQuestion(old, question("stale"), "model") }.isFailure)
        assertTrue(repo.getMessages(id).isEmpty())
        val incoming = question("Delegated work")
        repo.appendAssistantQuestion(current, incoming, "model")
        assertTrue(runCatching { repo.appendAssistantQuestion(current, question("Concurrent"), "model") }.isFailure)
        assertTrue(runCatching { repo.saveQuestion(id, question("Concurrent"), "model") }.isFailure)
        assertTrue(runCatching { repo.deleteConversation(id) }.isFailure)
        assertTrue(runCatching { repo.deleteMessage(id, incoming.id) }.isFailure)
        assertEquals(listOf(incoming), repo.getMessages(id))
        assertEquals("My private unsent question", repo.loadDrafts().single().text)
        assertEquals(selection, repo.preferences.current().lastConversationId)
        repo.completeRun(id)
        repo.deleteConversation(id)
        assertTrue(runCatching { repo.appendAssistantQuestion(current, question("deleted"), "model") }.isFailure)
    }

    @Test fun receivedDelegationKeepsItsOriginalAttributionAfterReopenRenameAndIssuerDeletion() = runTest {
        val root = context.cacheDir.resolve(UUID.randomUUID().toString())
        val (recipient, original) = withFileRepository(root) { repo ->
            repo.openStorage()
            repo.delegations.recover()
            val issuer = repo.createAssistant("First")
            val target = repo.createAssistant("Second")
            val card = Delegation(UUID.randomUUID().toString(), issuer, target, "Second", "Review", DelegationStatus.QUEUED)
            val incoming = question(com.henry.dalapp.agent.delegationText(card.title, "Review the draft"))
                .copy(delegationSource = card.phoneSource("First"))
            val recipient = checkNotNull(repo.getConversation(target))
            assertTrue(runCatching { repo.appendAssistantQuestion(recipient, incoming, "model") }.isFailure)
            repo.appendMessage(issuer, question("Ask Second"))
            repo.appendMessage(issuer, delegationBatch(card))
            repo.appendMessage(issuer, card.testReceipt(), card)
            assertTrue(repo.delegations.start(card.id))
            repo.appendAssistantQuestion(recipient, incoming, "model")
            val reply = AgentMessage(role = MessageRole.ASSISTANT, content = "Reviewed")
            repo.commitReply(target, reply)
            assertTrue(repo.delegations.finish(card.id, DelegationStatus.SUCCEEDED, reply.content))
            assertNull(repo.beginRegeneration(target, incoming.id, reply.id))
            val profile = repo.profileFor(issuer)
            assertTrue(repo.replaceProfile(issuer, profile, profile.copy(name = "Renamed")))
            target to incoming
        }
        val zip = ByteArrayOutputStream()
        withFileRepository(root) { repo ->
            repo.openStorage()
            assertEquals(original, repo.getMessages(recipient).first())
            repo.deleteConversation(checkNotNull(original.delegationSource).assistantId)
            assertEquals(original, repo.getMessages(recipient).first())
            repo.backupManager.export(zip, includeSecrets = false)
        }
        val restored = newRepository()
        restored.backupManager.import(zip.toByteArray().inputStream())
        assertEquals(original, restored.getMessages(recipient).first())
        assertTrue(restored.searchMessages("Review the draft").single().delegated)
        assertNull(latestReplaceableQuestion(restored.getMessages(recipient)))
        restored.deleteMessage(recipient, original.id)
        assertTrue(restored.getMessages(recipient).none { it.delegationSource != null })
    }

    @Test fun portableBackupRoundTripsAssistantIdentitiesAndDoesNotExportNonAssistantRows() = runTest {
        val src = newRepository()
        val a = src.ensureAssistant()
        val b = src.createAssistant("Dalapp", identity = "other", soul = "distinct")
        val taskLogId = insertTaskLog("task-log", "Dalapp", question("Task history"))
        val profile = src.profileFor(a)
        assertTrue(src.replaceProfile(a, profile, profile.copy(user = "Portable user")))
        assertTrue(src.memoryFor(a).saveIfCurrent("same.md", "private A", null))
        assertTrue(src.memoryFor(b).saveIfCurrent("same.md", "private B", null))
        val completed = Delegation("done", a, b, "Dalapp", "Research", DelegationStatus.QUEUED)
        val active = completed.copy(id = "active", ownerId = b, targetId = a)
        src.delegations.recover()
        assertTrue(src.appendMessage(a, question("Research")))
        assertTrue(src.appendMessage(a, delegationBatch(completed)))
        assertTrue(src.appendMessage(a, completed.testReceipt(), completed))
        assertTrue(src.delegations.start(completed.id))
        assertTrue(src.delegations.finish(completed.id, DelegationStatus.SUCCEEDED, "answer"))
        assertTrue(src.appendMessage(b, question("Follow up")))
        assertTrue(src.appendMessage(b, delegationBatch(active)))
        assertTrue(src.appendMessage(b, active.testReceipt(), active))
        assertTrue(src.delegations.start(active.id))
        val buffer = ByteArrayOutputStream()
        src.backupManager.export(buffer, includeSecrets = false)
        val dest = newRepository()
        dest.backupManager.import(buffer.toByteArray().inputStream())

        assertTrue(dest.ensureAssistant() in setOf(a, b))
        val rows = dest.observeConversations().first().associateBy { it.id }
        assertEquals(setOf(a, b), rows.keys)
        assertTrue(rows.getValue(a).isAssistant && rows.getValue(b).isAssistant)
        assertTrue(dest.getMessages(taskLogId).isEmpty())
        assertEquals(src.profileFor(b), dest.profileFor(b))
        assertEquals("private A", dest.memoryFor(a).readMemory("same.md"))
        assertEquals("private B", dest.memoryFor(b).readMemory("same.md"))
        assertEquals("answer", dest.delegations.find(a, completed.id)?.detail)
        assertNull(dest.delegations.find(b, completed.id))
        assertEquals(DelegationStatus.INTERRUPTED, dest.delegations.find(b, active.id)?.status)
        assertFalse(dest.delegations.start(active.id))
        assertEquals(DelegationStatus.RUNNING, src.delegations.find(b, active.id)?.status)
        val localTask = question("Local task must survive")
        insertTaskLog(taskLogId, "Local task", localTask)
        val oldBackup = dest.snapshotForBackup(false)
        val incoming = oldBackup.conversations.first().copy(id = taskLogId,
            assistant = AssistantBackupProfile("", ""), messages = emptyList(), replyVersions = emptyMap())
        val ownershipConflict = oldBackup.copy(conversations = listOf(incoming), assistantMemories = emptyMap())
        assertTrue(runCatching { dest.restoreFromBackup(ownershipConflict) }.exceptionOrNull() is BackupFormatException)
        assertEquals(listOf(localTask), dest.getMessages(taskLogId))
        assertTrue(checkNotNull(dest.getConversation(a)).isAssistant)
    }

    @Test fun cardAndReceiptCommitTogetherAndReturnedArtworkSurvivesTheRecipient() = runTest {
        val src = newRepository()
        val owner = src.ensureAssistant()
        val artist = src.createAssistant("Artist")
        val card = Delegation("art", owner, artist, "Artist", "Icon", DelegationStatus.QUEUED)
        val receipt = card.testReceipt()
        val input = question("Draw an icon")
        val batch = delegationBatch(card)
        assertTrue(src.appendMessage(owner, input))
        src.delegations.recover()
        assertTrue(src.appendMessage(owner, batch))
        assertTrue(runCatching { src.appendMessage(owner, receipt.copy(content = "{}"), card) }.isFailure)
        assertTrue(runCatching { src.appendMessage(owner, receipt.copy(toolCallId = "other"), card) }.isFailure)
        assertEquals(listOf(input, batch), src.getMessages(owner))
        assertNull(src.delegations.find(owner, card.id))
        assertTrue(src.appendMessage(owner, receipt, card))
        assertTrue(runCatching { src.deleteConversation(artist) }.exceptionOrNull() is DalappRepository.HandoffInProgress)
        assertTrue(src.delegations.start(card.id))
        assertTrue(runCatching { src.deleteConversation(owner) }.exceptionOrNull() is DalappRepository.HandoffInProgress)
        assertTrue(runCatching { src.deleteMessage(owner, batch.id) }.exceptionOrNull() is DalappRepository.HandoffInProgress)
        val file = src.attachmentStore.fileFor("icon.png").apply { writeBytes(byteArrayOf(2, 4, 6)) }
        val image = MessageAttachment(name = file.name, mimeType = "image/png", localPath = file.path, kind = AttachmentKind.IMAGE)
        assertTrue(src.appendMessage(artist, AgentMessage(role = MessageRole.TOOL, attachments = listOf(image))))
        assertTrue(src.delegations.finish(card.id, DelegationStatus.SUCCEEDED, "answer", listOf(image)))
        src.deleteConversation(artist)
        assertTrue(file.exists())
        val archive = ByteArrayOutputStream()
        src.backupManager.export(archive, includeSecrets = false)
        val dest = newRepository()
        val localFile = dest.attachmentStore.fileFor(file.name).apply { writeText("Unrelated local file") }
        val bytes = archive.toByteArray()
        dest.backupManager.import(bytes.inputStream())
        val snapshot = dest.snapshotForBackup(false)
        val split = snapshot.conversations.single().copy(messages = listOf(input, batch),
            replyVersions = mapOf(input.id to listOf(ReplyVersion("old", listOf(receipt), interrupted = true))))
        val invalid = snapshot.copy(conversations = listOf(split))
        assertTrue(runCatching { dest.restoreFromBackup(invalid) }.exceptionOrNull() is BackupFormatException)
        val delivered = checkNotNull(dest.delegations.find(owner, card.id)).images.single()
        val copy = checkNotNull(dest.attachmentStore.resolveOwned(delivered.localPath))
        assertNotEquals(file, copy)
        assertArrayEquals(file.readBytes(), copy.readBytes())
        assertEquals("Unrelated local file", localFile.readText())
        dest.backupManager.import(bytes.inputStream())
        assertEquals(copy.path, dest.delegations.find(owner, card.id)?.images?.single()?.localPath)
        assertEquals(setOf(localFile.name, copy.name), dest.attachmentStore.root.list().orEmpty().toSet())
        dest.deleteMessage(owner, batch.id)
        assertNull(dest.delegations.find(owner, card.id))
        assertFalse(copy.exists())
    }

    private fun question(content: String) = AgentMessage(role = MessageRole.USER, content = content)
}
