package com.henry.dalapp.storage

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MarkdownSkillRepository
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReasoningLevel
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
    private val databases = mutableListOf<DalappDatabase>()

    private fun newRepository(): DalappRepository {
        val root = context.cacheDir.resolve(UUID.randomUUID().toString()).apply { mkdirs() }
        val db = Room.inMemoryDatabaseBuilder(context, DalappDatabase::class.java).build().also(databases::add)
        val preferences = AppPreferencesStore(PreferenceDataStoreFactory.create(scope = preferenceScope) { root.resolve("prefs.preferences_pb") },
            ProviderPreferences(encrypt = { it }, decrypt = { it }))
        return DalappRepository(db, MarkdownMemoryRepository(root.resolve("memory"), db.memoryDao()),
            MarkdownSkillRepository(root.resolve("skills")), preferences, AttachmentStore(root.resolve("attachments")))
    }

    @After fun tearDown() {
        databases.forEach { it.close() }
        preferenceScope.cancel()
    }

    @Test fun bootstrapSeedsOnlyTheDefaultAndKeepsUnrelatedHistoryAndDrafts() = runTest {
        val repo = newRepository()
        repo.preferences.update { it.copy(assistantName = "Original", assistantIdentity = "old identity", personaPrompt = "old soul", userProfile = "shared user") }
        val historical = repo.saveQuestion(null, question("Old chat"), "Original", "model", ReasoningLevel.AUTO, ApprovalMode.ASK, "phone")
        repo.completeRun(historical)
        repo.saveDraft(LocalDraft(null, "Unsent draft", emptyList()))
        repo.saveDraft(LocalDraft(historical, "Historical draft", emptyList()))
        val selection = repo.preferences.current().lastConversationId
        assertTrue(repo.memoryRepo.saveIfCurrent("topic.md", "Legacy private note", null))

        val default = List(4) { async { repo.ensureAssistant() } }.awaitAll().distinct().single()
        assertNotEquals(historical, default)
        assertEquals(selection, repo.preferences.current().lastConversationId)
        assertEquals(setOf(default, historical), repo.loadDrafts().map { it.owner }.toSet())
        assertEquals("Unsent draft", repo.loadDrafts().single { it.owner == default }.text)
        assertEquals(listOf("Old chat"), repo.getMessages(historical).map { it.content })
        assertFalse(checkNotNull(repo.getConversation(historical)).isAssistant)
        assertTrue(checkNotNull(repo.getConversation(default)).isAssistant)
        assertTrue(repo.getMessages(default).isEmpty())
        assertEquals(ResidentProfile("Original", "old identity", "old soul", "shared user"), repo.profileFor(default))
        assertEquals("Legacy private note", repo.memoryFor(default).readMemory("topic.md"))
        assertNull(repo.memoryRepo.readMemory("topic.md"))
        assertEquals("", repo.preferences.current().assistantIdentity)
        assertTrue(runCatching { repo.memoryFor(historical) }.exceptionOrNull() is IllegalStateException)
        assertTrue(runCatching { repo.profileFor(historical) }.exceptionOrNull() is IllegalStateException)
        val next = repo.createAssistant("Original", "new identity", "new soul")
        assertNotEquals(default, next)
        assertEquals(ResidentProfile("Original", "new identity", "new soul", "shared user"), repo.profileFor(next))
        assertTrue(repo.observeMemories(next).first().isEmpty())
        assertNull(repo.memoryFor(next).readMemory("topic.md"))
    }

    @Test fun sharedProfileConflictsAndScopedMemoryAreIsolatedAndDeletionNeverReseeds() = runTest {
        val repo = newRepository()
        assertTrue(repo.memoryRepo.saveIfCurrent("legacy.md", "Legacy seed", null))
        val first = repo.ensureAssistant()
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
        assertTrue(afterDelete.memories.isEmpty())
        assertEquals("", afterDelete.settings.assistantIdentity)
        assertEquals("still here", b.readMemory("same.md"))
        assertEquals(second, repo.ensureAssistant())
        repo.deleteConversation(second)
        val replacement = repo.ensureAssistant()
        assertNotEquals(first, replacement)
        assertNotEquals(second, replacement)
        assertEquals(ResidentProfile(user = "Shared now"), repo.profileFor(replacement))
        assertNull(repo.memoryFor(replacement).readMemory("legacy.md"))
    }

    @Test fun firstQuestionsBindTheActualModelEvenWhenAssistantsPredateProviderSetup() = runTest {
        val repo = newRepository()
        val caller = repo.ensureAssistant()
        val recipient = repo.createAssistant("Recipient")
        val model = ModelPreset(id = "original", name = "Original", model = "one")
        val other = model.copy(id = "other", model = "two")
        val unbound = checkNotNull(repo.getConversation(recipient))
        assertNull(unbound.presetId)
        repo.saveQuestion(caller, question("Start"), "ignored", model.id, ReasoningLevel.AUTO, ApprovalMode.ASK, "phone")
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
        assertTrue(runCatching { repo.saveQuestion(id, question("Concurrent"), "ignored", "model", ReasoningLevel.AUTO,
            ApprovalMode.AUTO, "phone") }.isFailure)
        assertTrue(runCatching { repo.deleteConversation(id) }.isFailure)
        assertTrue(runCatching { repo.deleteMessage(id, incoming.id) }.isFailure)
        assertEquals(listOf(incoming), repo.getMessages(id))
        assertEquals("My private unsent question", repo.loadDrafts().single().text)
        assertEquals(selection, repo.preferences.current().lastConversationId)
        repo.completeRun(id)
        repo.deleteConversation(id)
        assertTrue(runCatching { repo.appendAssistantQuestion(current, question("deleted"), "model") }.isFailure)
    }

    @Test fun portableBackupRoundTripsIdentitiesAndKeepsSameNamedNotesAndHistoricalRowsSeparate() = runTest {
        val src = newRepository()
        val a = src.ensureAssistant()
        val b = src.createAssistant("Dalapp", identity = "other", soul = "distinct")
        val historical = src.saveQuestion(null, question("History"), "Dalapp", "model", ReasoningLevel.AUTO, ApprovalMode.ASK, "phone")
        src.completeRun(historical)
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
        assertEquals(setOf(a, b, historical), rows.keys)
        assertTrue(rows.getValue(a).isAssistant && rows.getValue(b).isAssistant)
        assertFalse(rows.getValue(historical).isAssistant)
        assertEquals(src.profileFor(b), dest.profileFor(b))
        assertEquals("private A", dest.memoryFor(a).readMemory("same.md"))
        assertEquals("private B", dest.memoryFor(b).readMemory("same.md"))
        assertNull(dest.memoryRepo.readMemory("same.md"))
        assertEquals("answer", dest.delegations.find(a, completed.id)?.detail)
        assertNull(dest.delegations.find(b, completed.id))
        assertEquals(DelegationStatus.INTERRUPTED, dest.delegations.find(b, active.id)?.status)
        assertFalse(dest.delegations.start(active.id))
        assertEquals(DelegationStatus.RUNNING, src.delegations.find(b, active.id)?.status)
        assertEquals("History", dest.getMessages(historical).single().content)
        val oldBackup = dest.snapshotForBackup(false)
        val ownershipConflict = oldBackup.copy(conversations = oldBackup.conversations.map {
            if (it.id == a) it.copy(assistant = null) else it
        }, assistantMemories = oldBackup.assistantMemories - a)
        assertTrue(runCatching { dest.restoreFromBackup(ownershipConflict) }.exceptionOrNull() is BackupFormatException)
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
        dest.backupManager.import(archive.toByteArray().inputStream())
        val snapshot = dest.snapshotForBackup(false)
        val split = snapshot.conversations.single().copy(messages = listOf(input, batch),
            replyVersions = mapOf(input.id to listOf(ReplyVersion("old", listOf(receipt), interrupted = true))))
        val invalid = snapshot.copy(conversations = listOf(split))
        assertTrue(runCatching { dest.restoreFromBackup(invalid) }.exceptionOrNull() is BackupFormatException)
        val delivered = checkNotNull(dest.delegations.find(owner, card.id)).images.single()
        val copy = checkNotNull(dest.attachmentStore.resolveOwned(delivered.localPath))
        assertNotEquals(file, copy)
        assertArrayEquals(file.readBytes(), copy.readBytes())
        dest.deleteMessage(owner, batch.id)
        assertNull(dest.delegations.find(owner, card.id))
        assertFalse(copy.exists())
    }

    @Test fun importingLegacyArchiveAfterSeedDeletionCreatesAnIndependentOwnerRatherThanDiscardingNotes() = runTest {
        val repo = newRepository()
        val original = repo.ensureAssistant()
        val other = repo.createAssistant("Other", "unchanged")
        repo.deleteConversation(original)
        val archive = BackupCodecTest().legacyBackup("dalapp-backup-v3")
        repo.backupManager.import(archive.inputStream())
        val imported = repo.observeConversations().first().single { it.isAssistant && it.id != other }
        assertNotEquals(original, imported.id)
        assertEquals("普通记忆", repo.memoryFor(imported.id).readMemory("user.md"))
        assertEquals("  原有风格\n", repo.profileFor(imported.id).soul)
        assertEquals("unchanged", repo.profileFor(other).identity)
        assertNull(repo.memoryFor(other).readMemory("user.md"))
        repo.backupManager.import(archive.inputStream())
        assertEquals(setOf(other, imported.id), repo.observeConversations().first().map { it.id }.toSet())
    }

    @Test fun v9MigrationPreservesLegacyHistoryAndIndexWithoutGrantingAssistantMembership() = runTest {
        val repo = newRepository()
        val db = databases.last()
        val sql = db.openHelper.writableDatabase
        // Replace only the touched tables with their fixed v9 layout. Do not relabel current schema as v9.
        sql.execSQL("DROP TABLE delegations")
        sql.execSQL("DROP TABLE local_assistants")
        sql.execSQL("DROP TABLE assistant_home")
        sql.execSQL("DROP TABLE memory_docs_fts")
        sql.execSQL("DROP TABLE memory_docs")
        sql.execSQL("""CREATE TABLE memory_docs (
            rowid INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, path TEXT NOT NULL, title TEXT NOT NULL,
            body TEXT NOT NULL, updatedAt INTEGER NOT NULL)""")
        sql.execSQL("CREATE VIRTUAL TABLE memory_docs_fts USING FTS4(path, title, body, content=memory_docs)")
        sql.execSQL("INSERT INTO memory_docs VALUES (42, 'old.md', 'Old note', 'migrationfixture', 7)")
        sql.execSQL("INSERT INTO memory_docs_fts(memory_docs_fts) VALUES('rebuild')")
        val q = question("Persisted before upgrade")
        db.conversationDao().startConversation(ConversationEntity("historical", "Legacy"), listOf(q.toEntity("historical", 0)))

        DalappDatabase.assistantMigration.migrate(sql)

        assertEquals(listOf(q), repo.getMessages("historical"))
        assertFalse(checkNotNull(repo.getConversation("historical")).isAssistant)
        assertEquals(42L, db.memoryDao().searchFts("\"migrationfixture\"").single().rowid)
        assertTrue(db.memoryDao().searchFts("\"migrationfixture\"", "other-owner").isEmpty())
        val assistant = repo.ensureAssistant()
        assertTrue(checkNotNull(repo.getConversation(assistant)).isAssistant)
        assertFalse(checkNotNull(repo.getConversation("historical")).isAssistant)
    }

    private fun question(content: String) = AgentMessage(role = MessageRole.USER, content = content)
}
