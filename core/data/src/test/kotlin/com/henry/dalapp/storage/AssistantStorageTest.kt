package com.henry.dalapp.storage

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseConfig
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.GroupInput
import com.henry.dalapp.agent.GroupTurn
import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.MediaPermission
import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.agent.ReplyKind
import com.henry.dalapp.agent.ReplyLayout
import com.henry.dalapp.agent.ReplyPart
import com.henry.dalapp.agent.VoiceBinding
import com.henry.dalapp.speech.TtsProvider
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.GroupProfile
import com.henry.dalapp.agent.GroupWork
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.agent.RESUME_ON_COMPLETION
import com.henry.dalapp.agent.delegationResultId
import com.henry.dalapp.agent.isDelegationEvent
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.session.GenerationState
import com.henry.dalapp.session.SettingsState
import com.henry.dalapp.session.resolvePreset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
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

internal fun Delegation.testReceipt(resume: Boolean = false) = AgentMessage(
    role = MessageRole.TOOL, toolName = Delegation.TOOL_NAME, toolCallId = id, toolStatus = ToolOutcomeStatus.SUCCEEDED,
    content = """{"ok":true,"id":"$id","targetId":"$targetId","targetName":"$targetName","title":"$title","status":"queued","$RESUME_ON_COMPLETION":$resume}""",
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

    @Test fun versionFourteenInboxUpgradePreservesDraftsAndAppliesReceiptOwnership() {
        val name = "v14-inbox-${UUID.randomUUID()}.db"
        // Frozen migration-facing portion of the 8fd8ac8 Room 14 schema. This exercises the SQL
        // against historical rows without reverse-engineering a fixture from the current entities.
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { raw ->
            raw.execSQL("""CREATE TABLE conversations (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL,
                presetId TEXT, reasoningLevel TEXT NOT NULL, approvalMode TEXT NOT NULL, journalHomeKey TEXT,
                pinned INTEGER NOT NULL, createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL)""")
            raw.execSQL("""CREATE TABLE chat_drafts (owner TEXT NOT NULL PRIMARY KEY, body TEXT NOT NULL, files TEXT NOT NULL)""")
            raw.execSQL("""CREATE TABLE scheduled_tasks (id TEXT NOT NULL PRIMARY KEY, revision TEXT NOT NULL,
                specJson TEXT NOT NULL, nextAt INTEGER, manualAt INTEGER, baseline TEXT, conversationId TEXT,
                FOREIGN KEY(conversationId) REFERENCES conversations(id) ON DELETE SET NULL)""")
            raw.execSQL("""CREATE TABLE task_runs (id TEXT NOT NULL PRIMARY KEY, taskId TEXT NOT NULL, title TEXT NOT NULL,
                startedAt INTEGER NOT NULL, status TEXT NOT NULL, conversationId TEXT, detail TEXT NOT NULL,
                finishedAt INTEGER, cursor TEXT, pendingNotice TEXT,
                FOREIGN KEY(taskId) REFERENCES scheduled_tasks(id) ON DELETE CASCADE,
                FOREIGN KEY(conversationId) REFERENCES conversations(id) ON DELETE SET NULL)""")
            raw.execSQL("INSERT INTO conversations VALUES ('phone', 'Assistant', NULL, 'AUTO', 'ASK', NULL, 0, 0, 0)")
            raw.execSQL("INSERT INTO chat_drafts VALUES ('phone', 'unsent', '[]')")
            raw.execSQL("INSERT INTO scheduled_tasks VALUES ('task', 'revision', '{}', NULL, NULL, NULL, NULL)")
            raw.execSQL("INSERT INTO task_runs VALUES ('run', 'task', 'Task', 0, 'SUCCEEDED', NULL, '', 1, NULL, 'REMINDER')")
            raw.version = 14
        }
        val callback = object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(15) {
            override fun onConfigure(db: androidx.sqlite.db.SupportSQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)
            override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) = error("Expected a historical database")
            override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                assertEquals(14, oldVersion)
                assertEquals(15, newVersion)
                ADD_INBOX_STORAGE.migrate(db)
            }
        }
        val config = androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context).name(name).callback(callback).build()
        try {
            androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(config).use { helper ->
                val migrated = helper.writableDatabase
                migrated.query("SELECT body FROM chat_drafts WHERE owner='phone'").use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals("unsent", cursor.getString(0))
                }
                migrated.query("SELECT kind, claimedAssistantId FROM task_runs WHERE id='run'").use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals("REMINDER", cursor.getString(0))
                    assertTrue(cursor.isNull(1))
                }
                migrated.execSQL("INSERT INTO draft_receipts VALUES ('phone', '[\"share\"]')")
                migrated.execSQL("INSERT INTO pending_chat_resets VALUES ('phone')")
                migrated.execSQL("DELETE FROM conversations WHERE id='phone'")
                migrated.query("SELECT owner FROM draft_receipts").use { cursor -> assertFalse(cursor.moveToFirst()) }
                migrated.query("SELECT owner FROM pending_chat_resets").use { cursor -> assertTrue(cursor.moveToFirst()) }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun versionFifteenUpgradePreservesHistoryAndOpensNewFriendStorage() = runTest {
        val root = context.cacheDir.resolve(UUID.randomUUID().toString())
        val name = fileDatabaseName()
        val owner = "old-friend"
        val bytes = portraitBytes()
        val ref = PortraitRef.from(bytes)
        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { raw ->
                requireNotNull(javaClass.getResourceAsStream("/dalapp-room-15.sql")).bufferedReader().useLines { lines ->
                    lines.filterNot { it.isBlank() || it.startsWith("--") }.forEach { raw.execSQL(it) }
                }
            }
            withFileRepository(root) { repo ->
                repo.openStorage()
                assertEquals(ResidentProfile("Old friend", "Old identity", "Old soul", "Old user"), repo.profileFor(owner))
                val oldReply = repo.getMessages(owner).single()
                assertEquals("Old reply", oldReply.content)
                assertNull(oldReply.expression)
                assertNull(oldReply.recovery)
                assertFalse(oldReply.requiresReview)
                val current = repo.observePersona(owner).first()
                assertTrue(repo.replacePersona(owner, current, current.copy(expression = FriendExpression(portraits = listOf(ref))),
                    mapOf(ref.id to bytes)))
            }
            withFileRepository(root) { repo ->
                assertEquals(listOf(ref), repo.profileFor(owner).expression.portraits)
                assertArrayEquals(bytes, repo.readPortrait(owner, ref))
                assertEquals("old-message", repo.getMessages(owner).single().id)
            }
        } finally {
            context.deleteDatabase(name)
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

    @Test fun profileCanBeEditedBeforeAnyAssistantAndCannotReplaceNewerPhoneText() = runTest {
        val repo = newRepository()
        val before = repo.observeMyProfile().first()
        assertEquals("", before)
        assertTrue(repo.replaceMyProfile(before, "保留原文\n"))
        assertTrue(repo.observeConversations().first().isEmpty())
        val first = repo.ensureAssistant()
        val second = repo.createAssistant("Second", identity = "second only")
        assertFalse(repo.replaceMyProfile(before, "stale"))
        assertEquals(ResidentProfile(user = "保留原文\n"), repo.profileFor(first))
        assertEquals(ResidentProfile(name = "Second", identity = "second only", user = "保留原文\n"), repo.profileFor(second))
        assertTrue(repo.replaceMyProfile("保留原文\n", ""))
        assertEquals("", repo.profileFor(first).user)
    }

    @Test fun manualEditorsIgnoreTheOtherScopeButRejectStaleEditsInTheirOwnScope() = runTest {
        val repo = newRepository()
        val owner = repo.ensureAssistant()
        val original = repo.observePersona(owner).first()
        val saved = repo.observeMyProfile().first()
        val replacement = original.copy(identity = "Persona only")
        assertTrue(repo.replaceMyProfile(saved, "Global text"))
        assertTrue(repo.replacePersona(owner, original, replacement))
        assertFalse(repo.replacePersona(owner, original, original.copy(soul = "Stale persona")))
        assertTrue(repo.replaceMyProfile("Global text", "New global text"))
        assertEquals(replacement, repo.observePersona(owner).first())
        assertEquals("New global text", repo.profileFor(owner).user)
        repo.deleteConversation(owner)
        assertFalse(repo.replacePersona(owner, replacement, original))
        assertEquals("New global text", repo.observeMyProfile().first())
    }

    @Test fun portraitsBelongToTheSavedAssistantAndAreReplacedOnlyByTheWinningEdit() = runTest {
        val repo = newRepository()
        val first = repo.createAssistant("Same name")
        val second = repo.createAssistant("Same name")
        val bytes = portraitBytes()
        val ref = PortraitRef.from(bytes)
        val start = repo.observePersona(first).first()
        val saved = start.copy(expression = FriendExpression(appearance = "short hair", portraits = listOf(ref)))
        assertTrue(repo.replacePersona(first, start, saved, mapOf(ref.id to bytes)))
        assertArrayEquals(bytes, repo.readPortrait(first, ref))
        assertTrue(runCatching { repo.readPortrait(second, ref) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { repo.readPortrait(first, ref.copy(sizeBytes = ref.sizeBytes + 1)) }.isFailure)
        assertTrue(repo.replacePersona(second, start, saved, mapOf(ref.id to bytes)))

        val replacementBytes = bytes + byteArrayOf(1)
        val replacementRef = PortraitRef.from(replacementBytes)
        val replacement = saved.copy(expression = saved.expression.copy(portraits = listOf(ref, replacementRef)))
        assertTrue(runCatching { repo.replacePersona(first, saved, replacement) }.isFailure)
        assertTrue(runCatching { repo.replacePersona(first, saved, replacement, mapOf(replacementRef.id to bytes)) }.isFailure)
        assertTrue(runCatching {
            repo.replacePersona(first, saved, replacement.copy(name = ""), mapOf(replacementRef.id to replacementBytes))
        }.isFailure)
        assertNull(databases.single().main.assistantDao().portrait(first, replacementRef.id))
        assertEquals(saved, repo.observePersona(first).first())
        assertArrayEquals(bytes, repo.readPortrait(first, ref))

        val one = async { repo.replacePersona(first, saved, replacement, mapOf(replacementRef.id to replacementBytes)) }
        val two = async { repo.replacePersona(first, saved, saved.copy(identity = "concurrent change")) }
        val accepted = awaitAll(one, two)
        assertEquals(1, accepted.count { it })
        assertEquals(if (accepted.first()) replacement else saved.copy(identity = "concurrent change"), repo.observePersona(first).first())
        val now = repo.observePersona(first).first()
        val kept = now.copy(expression = now.expression.copy(portraits = listOf(replacementRef)))
        assertTrue(repo.replacePersona(first, now, kept, if (accepted.first()) emptyMap() else mapOf(replacementRef.id to replacementBytes)))
        repo.clearPrivateHistory(first, null)
        assertEquals(kept.expression, repo.profileFor(first).expression)
        assertArrayEquals(replacementBytes, repo.readPortrait(first, replacementRef))
        assertNull(databases.single().main.assistantDao().portrait(first, ref.id))
        assertArrayEquals(bytes, repo.readPortrait(second, ref))
        repo.deleteConversation(first)
        assertTrue(runCatching { repo.readPortrait(first, replacementRef) }.isFailure)
        assertNull(databases.single().main.assistantDao().portrait(first, replacementRef.id))
        assertArrayEquals(bytes, repo.readPortrait(second, ref))
    }

    @Test fun proposalsAndSharedProfileEditsCannotEraseOrChangeSavedPrivateExpression() = runTest {
        val repo = newRepository()
        val owner = repo.createAssistant("Friend")
        val other = repo.createAssistant("Friend")
        val bytes = portraitBytes()
        val ref = PortraitRef.from(bytes)
        val persona = repo.observePersona(owner).first()
        val expression = FriendExpression(gender = "unspecified", appearance = "short hair",
            voice = VoiceBinding(TtsProvider.FISH_AUDIO, "saved-voice"), portraits = listOf(ref),
            images = MediaPermission.DENY, speech = MediaPermission.ALLOW)
        assertTrue(repo.replacePersona(owner, persona, persona.copy(expression = expression), mapOf(ref.id to bytes)))
        assertTrue(repo.replaceMyProfile("", "My new description"))
        repo.updateConversation(owner) { it.copy(title = "Renamed", reasoningLevel = ReasoningLevel.HIGH) }
        assertEquals(expression, repo.observeProfile(owner).first().expression)
        assertEquals(FriendExpression(), repo.profileFor(other).expression)
        val current = repo.profileFor(owner)
        val updated = current.copy(expression = expression.copy(gender = "custom", appearance = "long hair"))
        for (invalid in listOf(updated.expression.copy(voice = null), updated.expression.copy(portraits = emptyList()),
                updated.expression.copy(images = MediaPermission.ALLOW), updated.expression.copy(speech = MediaPermission.ASK))) {
            assertFalse(repo.replaceProfile(owner, current, updated.copy(expression = invalid)))
        }
        assertTrue(repo.replaceProfile(owner, current, updated))
        assertEquals(updated, repo.profileFor(owner))
        assertArrayEquals(bytes, repo.readPortrait(owner, ref))
    }

    @Test fun portableFriendBackupValidatesBeforeReplacingAndNeverRestoresPermissions() = runTest {
        val repo = newRepository()
        val owner = "old-friend"
        fun legacyBackup() = requireNotNull(javaClass.getResourceAsStream("/dalapp-backup-v5.zip"))
        legacyBackup().use { input -> repo.backupManager.import(input) {} }
        val original = repo.observePersona(owner).first()
        assertEquals(MediaPermission.ASK, original.expression.images)
        assertEquals(MediaPermission.ASK, original.expression.speech)
        val bytes = portraitBytes()
        val ref = PortraitRef.from(bytes)
        val expression = FriendExpression(gender = "custom", appearance = "green eyes", portraits = listOf(ref),
            voice = VoiceBinding(TtsProvider.OPENAI, "nova"), images = MediaPermission.ALLOW, speech = MediaPermission.DENY)
        assertTrue(repo.replacePersona(owner, original, original.copy(expression = expression), mapOf(ref.id to bytes)))
        legacyBackup().use { input -> repo.backupManager.import(input) {} }
        assertEquals(expression, repo.profileFor(owner).expression)
        assertArrayEquals(bytes, repo.readPortrait(owner, ref))
        assertEquals("Old reply", repo.getMessages(owner).single().content)

        val snapshot = repo.snapshotForBackup(false)
        val altered = bytes.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        for (invalid in listOf(
            snapshot.copy(assistantPortraits = emptyMap()),
            snapshot.copy(assistantPortraits = mapOf("another-friend" to mapOf(ref.id to bytes))),
            snapshot.copy(assistantPortraits = mapOf(owner to mapOf(ref.id to altered))),
            snapshot.copy(assistantPortraits = mapOf(owner to mapOf(ref.id to ByteArray(PortraitRef.MAX_BYTES + 1)))),
        )) {
            assertTrue(runCatching { repo.restoreFromBackup(invalid) }.exceptionOrNull() is BackupFormatException)
            assertEquals(expression, repo.profileFor(owner).expression)
            assertArrayEquals(bytes, repo.readPortrait(owner, ref))
        }
        val output = ByteArrayOutputStream()
        assertEquals(1, repo.backupManager.export(output, includeSecrets = false).portraits)
        val dest = newRepository()
        val imported = dest.backupManager.import(output.toByteArray().inputStream()) {}
        assertEquals(1, imported.portraits)
        val noGrants = expression.copy(images = MediaPermission.ASK, speech = MediaPermission.ASK)
        assertEquals(noGrants, dest.profileFor(owner).expression)
        assertArrayEquals(bytes, dest.readPortrait(owner, ref))

        val current = dest.observePersona(owner).first()
        val newBytes = bytes + byteArrayOf(2)
        val newRef = PortraitRef.from(newBytes)
        val local = current.expression.copy(portraits = listOf(newRef), images = MediaPermission.DENY, speech = MediaPermission.ALLOW)
        assertTrue(dest.replacePersona(owner, current, current.copy(expression = local), mapOf(newRef.id to newBytes)))
        dest.backupManager.import(output.toByteArray().inputStream()) {}
        assertEquals(local.copy(portraits = listOf(ref)), dest.profileFor(owner).expression)
        assertArrayEquals(bytes, dest.readPortrait(owner, ref))
        assertTrue(runCatching { dest.readPortrait(owner, newRef) }.isFailure)
        assertNull(databases.last().main.assistantDao().portrait(owner, newRef.id))
    }

    private fun portraitBytes(): ByteArray = java.util.Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+NMioAAAAASUVORK5CYII=",
    )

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

    @Test fun sharedMemoryOutlivesAssistantsAndMergesConflictsExactlyOnce() = runTest {
        val repo = newRepository()
        val owner = repo.ensureAssistant()
        val memory = repo.sharedMemory
        assertTrue(memory.saveIfCurrent("project.md", "phone", null))
        assertTrue(memory.saveIfCurrent("delete.md", "phone changed", null))
        assertTrue(memory.saveIfCurrent("unchanged.md", "base", null))
        val changes = Channel<Map<String, String>>(Channel.CONFLATED)
        val collector = backgroundScope.launch { repo.sharedChanges.collect { changes.send(it) } }
        assertEquals("phone", changes.receive()["project.md"])
        assertTrue(memory.saveIfCurrent("project.md", "phone updated", "phone"))
        assertEquals("phone updated", changes.receive()["project.md"])
        collector.cancel()
        val base = mapOf("project.md" to "base", "delete.md" to "base", "unchanged.md" to "base")
        val incoming = mapOf("project.md" to "VPS", "new.md" to "new", "unchanged.md" to "updated")
        val merged = memory.mergeShared(base, incoming)
        assertEquals("phone updated", merged["project.md"])
        assertEquals("phone changed", merged["delete.md"])
        assertEquals("updated", merged["unchanged.md"])
        assertEquals("new", merged["new.md"])
        assertTrue("VPS" in merged.values)
        assertEquals(6, merged.size)
        assertEquals(merged, memory.mergeShared(base, incoming))
        assertEquals(merged, memory.sharedSnapshot())
        assertTrue(runCatching { memory.mergeShared(emptyMap(), mapOf("../escape.md" to "bad")) }.isFailure)
        assertEquals(merged, memory.sharedSnapshot())
        assertEquals(merged, memory.observeAll().first().associate { it.path to it.body })
        assertNull(repo.memoryFor(owner).readMemory("project.md"))
        repo.deleteConversation(owner)
        assertEquals(merged, memory.sharedSnapshot())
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

    @Test fun modelSettingsKeepDefaultAndExplicitAssistantChoicesSeparate() = runTest {
        val repo = newRepository()
        val shown = repo.ensureAssistant()
        val target = repo.createAssistant("Target")
        val service = ProviderProfile(name = "Models", models = listOf(
            ProviderModel(id = "first", modelId = "first"),
            ProviderModel(id = "second", modelId = "second", reasoningLevel = ReasoningLevel.HIGH),
        ))
        repo.saveProviderProfile(service)
        val (first, second) = service.toPresets()
        val session = ChatSession(repo, SettingsState(repo, backgroundScope), GenerationState(), backgroundScope)
        session.selectConversation(shown)

        val fresh = session.observePresetScope(null).first { it.profiles.isNotEmpty() }
        assertNull(fresh.storedPresetId)
        assertNull(fresh.effectivePreset)
        assertNull(repo.getConversation(repo.createAssistant("No default"))?.presetId)

        session.selectPreset(second, target)
        assertNull(repo.preferences.current().defaultPresetId)
        assertNull(repo.getConversation(shown)?.presetId)
        assertEquals(second.id, repo.getConversation(target)?.presetId)
        assertEquals(second.reasoningLevel, repo.getConversation(target)?.reasoningLevel)
        assertEquals(second.id, session.observePresetScope(target).first { it.storedPresetId == second.id }.effectivePreset?.id)
        assertNull(session.observePresetScope(null).first { it.profiles.isNotEmpty() }.effectivePreset)

        session.selectPreset(first)
        assertEquals(first.id, repo.preferences.current().defaultPresetId)
        assertNull(repo.getConversation(shown)?.presetId)
        assertEquals(second.id, repo.getConversation(target)?.presetId)
        val third = repo.createAssistant("Created after choosing the default")
        assertEquals(first.id, repo.getConversation(third)?.presetId)

        repo.deleteProviderModel(second.id)
        val changed = session.observePresetScope(target).first { scope ->
            scope.storedPresetId == second.id && scope.profiles.flatMap { it.models }.none { it.id == second.id }
        }
        assertNull(changed.effectivePreset)
        assertEquals(first.id, session.observePresetScope(null).first { it.storedPresetId == first.id }.effectivePreset?.id)
    }

    @Test fun chatSelectionPreservesDraftAndRejectsStaleOwnerProviderAndRunningTurn() = runTest {
        val repo = newRepository()
        val owner = repo.ensureAssistant()
        val draft = LocalDraft(owner, "not sent", emptyList())
        repo.saveDraft(draft)
        val profile = ProviderProfile(name = "Choices", models = listOf(
            ProviderModel(id = "first", modelId = "one"), ProviderModel(id = "second", modelId = "two")))
        repo.saveProviderProfile(profile)
        val (first, second) = repo.getProviderProfiles().single().toPresets()
        val before = checkNotNull(repo.getConversation(owner))
        assertNull(before.resolvePreset(listOf(first, second), null))
        assertNull(before.resolvePreset(listOf(first, second), "missing"))
        assertNull(before.resolvePreset(listOf(first, first), first.id))
        assertNull(before.resolvePreset(listOf(first.copy(model = " ")), first.id))
        assertFalse(repo.selectAssistantModel(before, second.copy(providerProfileId = "wrong")))
        assertTrue(repo.selectAssistantModel(before, second))
        val selected = checkNotNull(repo.getConversation(owner))
        assertTrue(selected.updatedAt > before.updatedAt)
        assertEquals(before.copy(presetId = second.id, reasoningLevel = second.reasoningLevel, updatedAt = selected.updatedAt), selected)
        assertFalse(repo.selectAssistantModel(before, first))
        assertEquals(draft, repo.loadDrafts().single())
        assertTrue(repo.getMessages(owner).isEmpty())
        repo.saveQuestion(owner, question("Now send"), second.id)
        assertFalse(repo.selectAssistantModel(checkNotNull(repo.getConversation(owner)), first))
        repo.completeRun(owner)
        repo.saveProviderProfile(profile.copy(baseUrl = "https://changed.invalid"))
        assertFalse(repo.selectAssistantModel(checkNotNull(repo.getConversation(owner)), first))
        assertEquals(second.id, repo.getConversation(owner)?.presetId)
    }

    @Test fun restoredHandoffsCannotReinsertContentAfterSendOrCrossOwners() = runTest {
        val repo = newRepository()
        val phone = repo.ensureAssistant()
        val member = GroupMember(phone, "A", "Phone")
        val team = repo.groups.create(GroupProfile("G", listOf(member)))
        val key = "group:$team"
        val item = LocalDraft(phone, "one", emptyList())
        repo.saveDraft(item, "pick")
        assertTrue(repo.receivedDraft(phone, "pick"))
        assertFalse(repo.receivedDraft(key, "pick"))
        assertTrue(runCatching { repo.saveDraft(item.copy(text = "two"), "pick") }.isFailure)
        assertEquals(item, repo.loadDrafts().single())
        repo.saveQuestion(phone, question(item.text), "model")
        repo.completeRun(phone)
        assertTrue(repo.loadDrafts().isEmpty())
        assertTrue(repo.receivedDraft(phone, "pick"))
        val draft = GroupDraft("team only")
        repo.groups.saveDraft(team, draft, "pick")
        repo.groups.clear(team, checkNotNull(repo.groups.get(team)).events.last().id)
        assertEquals(draft, repo.groups.loadDraft(team))
        assertTrue(repo.receivedDraft(key, "pick"))
        repo.groups.delete(team)
        assertFalse(repo.receivedDraft(key, "pick"))
        repo.deleteConversation(phone)
        assertFalse(repo.receivedDraft(phone, "pick"))
    }

    @Test fun receiptWithoutContentDoesNotRetainAnEmptyDraft() = runTest {
        val repo = newRepository()
        val owner = repo.ensureAssistant()
        val empty = LocalDraft(owner, "", emptyList())
        repo.saveDraft(empty, "empty-share")
        assertTrue(repo.receivedDraft(owner, "empty-share"))
        assertTrue(repo.loadDrafts().isEmpty())
        assertTrue(runCatching { repo.saveDraft(empty.copy(owner = null), "missing-owner") }.isFailure)
    }

    @Test fun composerSendReclaimsDiscardedCopiesButKeepsSentOrSharedFiles() = runTest {
        val repo = newRepository()
        val owner = repo.ensureAssistant()
        val peer = repo.createAssistant("Peer")
        fun file(name: String) = MessageAttachment(name = name, mimeType = "text/plain",
            localPath = repo.attachmentStore.fileFor(name).apply { writeText(name) }.path)
        val sent = file("sent.txt")
        val shared = file("shared.txt")
        val dropped = file("dropped.txt")
        repo.saveDraft(LocalDraft(peer, "keep", listOf(shared)))
        repo.saveDraft(LocalDraft(owner, "message", listOf(sent, shared, dropped)), "share")
        repo.saveQuestion(owner, question("message").copy(attachments = listOf(sent)), "model")
        repo.completeRun(owner)
        assertFalse(File(dropped.localPath).exists())
        assertTrue(File(sent.localPath).isFile)
        assertTrue(File(shared.localPath).isFile)
        assertTrue(repo.receivedDraft(owner, "share"))
        repo.saveDraft(LocalDraft(peer, "", emptyList()))
        assertFalse(File(shared.localPath).exists())
    }

    @Test fun inlineReplyLeavesExistingComposerDraftOwnedByEditor() = runTest {
        val repo = newRepository()
        val id = repo.ensureAssistant()
        val draft = LocalDraft(id, "unsent", emptyList())
        repo.saveDraft(draft)
        val reply = question("sent from notification")
        repo.saveQuestion(id, reply, "model", fromComposer = false)
        repo.completeRun(id)
        assertEquals(listOf(reply), repo.getMessages(id))
        assertEquals(draft, repo.loadDrafts().single())
        repo.saveQuestion(id, question(draft.text), "model")
        assertTrue(repo.loadDrafts().isEmpty())
        repo.completeRun(id)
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

    @Test fun delegationContinuationAppendsItsOwnBoundaryWithoutRedeliveringResults() = runTest {
        val repo = newRepository()
        val owner = repo.ensureAssistant()
        val question = question("Ask B")
        val target = repo.createAssistant("B")
        val card = Delegation(UUID.randomUUID().toString(), owner, target, "B", "Check", DelegationStatus.QUEUED)
        val unflagged = card.copy(id = UUID.randomUUID().toString(), title = "Background")
        repo.delegations.recover()
        repo.appendMessage(owner, question)
        val batch = delegationBatch(card, unflagged)
        repo.appendMessage(owner, batch)
        repo.appendMessage(owner, card.testReceipt(resume = true), card)
        repo.appendMessage(owner, unflagged.testReceipt(), unflagged)
        repo.delegations.finish(card.id, DelegationStatus.SUCCEEDED, "finished")
        repo.delegations.finish(unflagged.id, DelegationStatus.FAILED, "not finished")
        val ordinary = question("Unrelated owner question")
        repo.saveQuestion(owner, ordinary, "model")
        assertTrue(runCatching { repo.deliverDelegationResults(owner) }.isFailure)
        val answer = AgentMessage(role = MessageRole.ASSISTANT, content = "Unrelated answer")
        repo.commitReply(owner, answer)
        val history = repo.getMessages(owner)
        assertEquals(listOf(delegationResultId(card.id), delegationResultId(unflagged.id)), history.filter { it.isDelegationEvent }.map { it.id })
        assertEquals(listOf(ordinary, answer), history.takeLast(2))
        val result = checkNotNull(repo.delegations.find(owner, card.id))
        val other = checkNotNull(repo.delegations.find(owner, unflagged.id))
        val expected = checkNotNull(repo.getConversation(owner))
        assertFalse(repo.startDelegationContinuation(expected, listOf(other), question.id))
        assertTrue(repo.startDelegationContinuation(expected, listOf(result), question.id))
        assertFalse(repo.startDelegationContinuation(expected, listOf(result), question.id))
        val withBoundary = repo.getMessages(owner)
        val boundary = withBoundary.last()
        assertEquals(history, withBoundary.dropLast(1))
        assertEquals(MessageRole.NOTICE, boundary.role)
        assertTrue(boundary.isDelegationEvent)
        val resumed = AgentMessage(role = MessageRole.ASSISTANT, content = "Follow-up to the original question")
        repo.commitReply(owner, resumed)
        assertNull(repo.beginRegeneration(owner, ordinary.id, resumed.id))
        repo.deleteMessage(owner, boundary.id)
        repo.deleteMessage(owner, delegationResultId(card.id))
        assertEquals(withBoundary + resumed, repo.getMessages(owner))
        repo.deleteMessage(owner, question.id)
        val retained = repo.getMessages(owner).single { it.id == boundary.id }
        assertTrue(com.henry.dalapp.agent.AgentJson.parseToJsonElement(retained.content).let {
            it is kotlinx.serialization.json.JsonObject && !it.containsKey("originalRequest")
        })
        assertFalse(repo.startDelegationContinuation(checkNotNull(repo.getConversation(owner)), listOf(result), question.id))
        repo.deleteMessage(owner, batch.id)
        repo.deliverDelegationResults(owner)
        assertTrue(repo.getMessages(owner).none { it.id == delegationResultId(card.id) || it.id == delegationResultId(unflagged.id) })
    }

    @Test fun deliveredResultKeepsItsPositionAcrossReopenAndLaterSends() = runTest {
        val root = context.cacheDir.resolve(UUID.randomUUID().toString())
        val (owner, delivered) = withFileRepository(root) { repo ->
            repo.openStorage()
            repo.delegations.recover()
            val owner = repo.ensureAssistant()
            val target = repo.createAssistant("B")
            val card = Delegation(UUID.randomUUID().toString(), owner, target, "B", "Check", DelegationStatus.QUEUED)
            val question = question("Ask B")
            repo.appendMessage(owner, question)
            repo.appendMessage(owner, delegationBatch(card))
            repo.appendMessage(owner, card.testReceipt(), card)
            repo.delegations.finish(card.id, DelegationStatus.SUCCEEDED, "finished")
            assertTrue(repo.getMessages(target).isEmpty())
            repo.deliverDelegationResults(owner)
            val history = repo.getMessages(owner)
            assertEquals(delegationResultId(card.id), history.last().id)
            owner to history
        }
        withFileRepository(root) { repo ->
            repo.openStorage()
            repo.delegations.recover()
            val next = question("Next")
            repo.saveQuestion(owner, next, "model")
            assertEquals(delivered + next, repo.getMessages(owner))
        }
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
            val journal = repo.appendAssistantQuestion(recipient, incoming, "model")
            val reply = AgentMessage(role = MessageRole.ASSISTANT, content = "Reviewed")
            repo.commitReply(journal, reply)
            assertTrue(repo.getMessages(target).isEmpty())
            assertTrue(repo.delegations.finish(card.id, DelegationStatus.SUCCEEDED, reply.content))
            assertNull(repo.beginRegeneration(target, incoming.id, reply.id))
            val profile = repo.profileFor(issuer)
            assertTrue(repo.replaceProfile(issuer, profile, profile.copy(name = "Renamed")))
            target to incoming
        }
        val zip = ByteArrayOutputStream()
        withFileRepository(root) { repo ->
            repo.openStorage()
            assertEquals(original, repo.getMessages(repo.receivedDelegations(recipient).single().id).first())
            repo.deleteConversation(checkNotNull(original.delegationSource).assistantId)
            assertEquals(original, repo.getMessages(repo.receivedDelegations(recipient).single().id).first())
            repo.backupManager.export(zip, includeSecrets = false)
        }
        val restored = newRepository()
        restored.backupManager.import(zip.toByteArray().inputStream()) {}
        val log = restored.receivedDelegations(recipient).single().id
        assertEquals(original, restored.getMessages(log).first())
        assertTrue(restored.searchMessages("Review the draft").isEmpty())
        assertTrue(restored.getMessages(recipient).isEmpty())
        restored.deleteConversation(recipient)
        assertTrue(restored.getMessages(log).isEmpty())
    }

    @Test fun clearPrivateHistoryBlocksActiveHandoffsAndDoesNotEraseRecipientJournals() = runTest {
        val repo = newRepository()
        repo.delegations.recover()
        val issuer = repo.createAssistant("Issuer")
        val recipient = repo.createAssistant("Recipient")
        val request = question("Ask Recipient")
        val oldPrivate = question("Recipient private chat")
        val taskLog = insertTaskLog("retained-task", "Scheduled work", question("Keep this task journal"))
        val card = Delegation("clear-handoff", issuer, recipient, "Recipient", "Review", DelegationStatus.QUEUED)
        val receipt = card.testReceipt(resume = true)
        repo.appendMessage(recipient, oldPrivate)
        repo.appendMessage(issuer, request)
        repo.appendMessage(issuer, delegationBatch(card))
        repo.appendMessage(issuer, receipt, card)
        assertTrue(runCatching { repo.clearPrivateHistory(issuer, receipt.id) }.exceptionOrNull() is DalappRepository.HandoffInProgress)
        assertTrue(runCatching { repo.clearPrivateHistory(recipient, oldPrivate.id) }.exceptionOrNull() is DalappRepository.HandoffInProgress)
        assertTrue(repo.delegations.start(card.id))
        val input = question("Review the draft").copy(delegationSource = card.phoneSource("Issuer"))
        val journal = repo.appendAssistantQuestion(checkNotNull(repo.getConversation(recipient)), input, "model")
        val answer = AgentMessage(role = MessageRole.ASSISTANT, content = "Reviewed")
        repo.commitReply(journal, answer)
        val resultFile = repo.attachmentStore.fileFor("delegation-result.png").apply { writeText("snapshot") }
        val image = MessageAttachment(name = resultFile.name, mimeType = "image/png", localPath = resultFile.path, kind = AttachmentKind.IMAGE)
        assertTrue(repo.delegations.finish(card.id, DelegationStatus.SUCCEEDED, "reviewed", listOf(image)))
        val completed = checkNotNull(repo.delegations.find(issuer, card.id))

        repo.clearPrivateHistory(recipient, oldPrivate.id)
        assertEquals(completed, repo.delegations.find(issuer, card.id))
        assertTrue(resultFile.isFile)
        repo.clearPrivateHistory(issuer, receipt.id)
        assertNull(repo.delegations.find(issuer, card.id))
        assertFalse(repo.delegations.finish(card.id, DelegationStatus.SUCCEEDED, "late result"))
        assertFalse(repo.startDelegationContinuation(checkNotNull(repo.getConversation(issuer)), listOf(completed), request.id))
        repo.deliverDelegationResults(issuer)
        assertTrue(repo.getMessages(issuer).isEmpty())
        assertTrue(repo.getMessages(recipient).isEmpty())
        assertEquals(listOf(journal), repo.receivedDelegations(recipient).map { it.id })
        assertEquals(listOf(input, answer), repo.getMessages(journal))
        assertEquals("Keep this task journal", repo.getMessages(taskLog).single().content)
        assertFalse(resultFile.exists())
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
        assertTrue(src.sharedMemory.saveIfCurrent("same.md", "shared", null))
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
        dest.backupManager.import(buffer.toByteArray().inputStream()) {}

        assertTrue(dest.ensureAssistant() in setOf(a, b))
        val rows = dest.observeConversations().first().associateBy { it.id }
        assertEquals(setOf(a, b), rows.keys)
        assertTrue(rows.getValue(a).isAssistant && rows.getValue(b).isAssistant)
        assertTrue(dest.getMessages(taskLogId).isEmpty())
        assertEquals(src.profileFor(b).copy(expression = src.profileFor(b).expression.withoutPermissions()), dest.profileFor(b))
        assertEquals("private A", dest.memoryFor(a).readMemory("same.md"))
        assertEquals("private B", dest.memoryFor(b).readMemory("same.md"))
        assertEquals("shared", dest.sharedMemory.readMemory("same.md"))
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
        dest.backupManager.import(bytes.inputStream()) {}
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
        dest.backupManager.import(bytes.inputStream()) {}
        assertEquals(copy.path, dest.delegations.find(owner, card.id)?.images?.single()?.localPath)
        assertEquals(setOf(localFile.name, copy.name), dest.attachmentStore.root.list().orEmpty().toSet())
        dest.deleteMessage(owner, batch.id)
        assertNull(dest.delegations.find(owner, card.id))
        assertFalse(copy.exists())
    }

    @Test fun hostedHandoffReceivesOnlyTheCommittedOriginalAndBackupNeverRestoresAFetch() = runTest {
        val repo = newRepository()
        repo.delegations.recover()
        val owner = repo.ensureAssistant()
        val target = HostedId(UUID.randomUUID().toString(), UUID.randomUUID().toString())
        val pending = Delegation(UUID.randomUUID().toString(), owner, target.key, "Artist", "Icon", DelegationStatus.QUEUED)
        val receipt = pending.testReceipt()
        val queued = pending.copy(receiptId = receipt.id)
        val batch = delegationBatch(pending)
        assertTrue(repo.appendMessage(owner, question("Icon")))
        assertTrue(repo.appendMessage(owner, batch))
        assertTrue(runCatching { repo.delegations.dispatchReceipt(queued) }.isFailure)
        assertTrue(repo.appendMessage(owner, receipt, pending))
        val ref = repo.delegations.dispatchReceipt(queued)
        assertEquals(receipt.id, ref.receiptId)
        assertEquals(owner, ref.phoneOwnerId)
        val bytes = portraitBytes()
        val first = MessageAttachment(name = "icon.png", mimeType = "image/png", localPath = "",
            kind = AttachmentKind.IMAGE, sizeBytes = bytes.size.toLong(),
            imageIssue = com.henry.dalapp.agent.ImageDeliveryIssue(com.henry.dalapp.agent.ImageFileFormat.JPEG, unavailable = 1))
        val second = first.copy(id = UUID.randomUUID().toString(), imageIssue = null)
        val success = com.henry.dalapp.host.HostRun(queued.id, "SUCCEEDED")
        repo.delegations.reconcile(queued.copy(ownerId = UUID.randomUUID().toString()), success, listOf(first))
        assertEquals(queued, repo.delegations.find(owner, queued.id))
        assertTrue(runCatching { repo.delegations.reconcile(queued, success, listOf(first.copy(awaitingReview = true))) }.isFailure)
        repo.delegations.reconcile(queued, success, listOf(first, second))
        val card = checkNotNull(repo.delegations.find(owner, queued.id))
        assertEquals(listOf(first, second), card.images)
        assertTrue(repo.snapshotForBackup(false).conversations.single().assistant.delegations.single().images.isEmpty())
        val attempts = mutableListOf<com.henry.dalapp.host.HostFileRequest>()
        fun chunk() = com.henry.dalapp.host.HostFileChunk(0, bytes.size.toLong(), java.util.Base64.getEncoder().encodeToString(bytes),
            java.util.Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)))
        suspend fun receive(item: Delegation, image: MessageAttachment) = repo.delegations.receiveImage(item, image, repo.attachmentStore) {
            attempts += it
            if (attempts.size == 1) throw java.io.IOException()
            chunk()
        }
        assertTrue(runCatching { receive(card.copy(receiptId = UUID.randomUUID().toString()), first) }.isFailure)
        assertTrue(runCatching { receive(card, first.copy(id = UUID.randomUUID().toString())) }.isFailure)
        assertTrue(attempts.isEmpty())
        assertTrue(runCatching { receive(card, first) }.exceptionOrNull() is java.io.IOException)
        assertTrue(repo.attachmentStore.root.list().orEmpty().isEmpty())
        val original = receive(card, first)
        assertEquals(original, receive(card, first))
        assertTrue(original.delete())
        val repaired = receive(card, first)
        assertArrayEquals(bytes, repaired.readBytes())
        assertEquals(List(3) { com.henry.dalapp.host.HostFileRequest(attachmentId = first.id, handoff = ref) }, attempts)
        val delivered = checkNotNull(repo.delegations.find(owner, card.id))
        assertTrue(card.sameResult(delivered))
        val service = HostDevice("ssh", "VPS", target.server, true, emptyMap(), null, emptyList(), online = true)
        for (unchanged in listOf(service.copy(paired = false), service.copy(rosterConfirmed = false),
            service.copy(assistants = listOf(com.henry.dalapp.host.HostAssistant(target.assistant, "Artist", "m"))))) {
            repo.delegations.discardRetiredImages(unchanged, repo.attachmentStore)
            assertEquals(delivered, repo.delegations.find(owner, card.id))
        }
        val archive = repo.snapshotForBackup(false)
        val restored = newRepository()
        restored.restoreFromBackup(archive)
        val copy = checkNotNull(restored.delegations.find(owner, card.id))
        assertEquals(first.id, copy.cardImages().single().id)
        assertEquals(first.imageIssue, copy.cardImages().single().imageIssue)
        assertArrayEquals(bytes, File(copy.cardImages().single().localPath).readBytes())
        assertTrue(runCatching {
            repo.delegations.receiveImage(card, second, repo.attachmentStore) {
                repo.delegations.discardRetiredImages(service, repo.attachmentStore)
                chunk()
            }
        }.isFailure)
        assertEquals(listOf(first), repo.delegations.find(owner, card.id)?.cardImages())
        assertEquals(repaired, receive(card, first))
        assertTrue(runCatching { receive(card, second) }.isFailure)
        assertEquals(3, attempts.size)
        repo.deleteMessage(owner, batch.id)
        assertNull(repo.delegations.find(owner, card.id))
        assertTrue(repo.attachmentStore.root.list().orEmpty().isEmpty())
    }

    private fun question(content: String) = AgentMessage(role = MessageRole.USER, content = content)
    @Test fun groupHistoryKeepsAttributionOrderAndPrivateWorkSeparateFromOwnerChat() = runTest {
        val repo = newRepository()
        val local = repo.ensureAssistant()
        val a = GroupMember(local, "A", "Phone")
        val b = GroupMember(HostedId(UUID.randomUUID().toString(), UUID.randomUUID().toString()).key, "A", "VPS")
        val profile = GroupProfile("Engineering", listOf(a, b))
        val group = repo.groups.create(profile)
        val initial = checkNotNull(repo.groups.get(group))
        val trigger = GroupEvent(text = "A shared investigation", mentions = listOf(a.id, b.id), createdAt = 1)
        repo.groups.append(group, trigger)
        val input = AgentMessage(role = MessageRole.USER, content = "Shared context")
        val batch = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(ToolCall("same", "inspect", "{}")))
        val result = AgentMessage(role = MessageRole.TOOL, toolCallId = "same", toolName = "inspect", content = "a private result")
        for (record in listOf(input, batch, result)) repo.groups.record(group, a.id, trigger.id, record)
        repo.groups.record(group, a.id, trigger.id, result) // Duplicate completion does not add another tool receipt.
        val announcement = GroupEvent(profile = profile.copy(announcement = "Ship when reviewed"), createdAt = 0)
        repo.groups.append(group, announcement)
        val response = GroupEvent(sender = b, text = "Reviewed", triggerId = trigger.id, replyTo = trigger.id)
        repo.groups.append(group, response)
        repo.groups.append(group, response)
        assertTrue(runCatching { repo.groups.append(group, response.copy(id = UUID.randomUUID().toString())) }.isFailure)
        assertTrue(runCatching { repo.groups.append(group, GroupEvent(text = "Forged response", triggerId = trigger.id)) }.isFailure)
        assertTrue(runCatching {
            repo.groups.append(group, GroupEvent(sender = a, text = "Unsolicited", triggerId = response.id))
        }.isFailure)
        assertEquals(initial.events + listOf(trigger, announcement, response), repo.groups.threads.first().single().events)
        assertEquals(listOf(GroupWork(trigger.id, listOf(input, batch, result))), repo.groups.work(group, a.id))
        assertTrue(repo.groups.work(group, b.id).isEmpty())
        assertTrue(repo.getMessages(local).isEmpty())
        assertTrue(repo.searchMessages(trigger.text).isEmpty())
        repo.deleteConversation(local)
        assertEquals(initial.events + listOf(trigger, announcement, response), repo.groups.get(group)?.events)
        assertEquals(listOf(GroupWork(trigger.id, listOf(input, batch, result))), repo.groups.work(group, a.id))
    }

    @Test fun groupQuestionAndPreludeStayTogetherInOnlyTheAddressedMembersJournal() = runTest {
        val repo = newRepository()
        val a = GroupMember(repo.ensureAssistant(), "A", "Phone")
        val b = GroupMember("peer", "B", "Phone")
        val store = repo.groups
        val id = store.create(GroupProfile("G", listOf(a, b)))
        val file = repo.attachmentStore.fileFor("group-question.txt").apply { writeText("reference") }
        val attachment = MessageAttachment(name = file.name, mimeType = "text/plain", localPath = file.path)
        val trigger = GroupEvent(text = "Review", mentions = listOf(a.id, b.id), attachments = listOf(attachment))
        store.append(id, trigger)
        val thread = checkNotNull(store.get(id))
        val turn = GroupTurn(GroupInput(thread, a.id, trigger.id), delivery = DeliverResponseConfig(enabled = true))
        val prelude = DeliverResponseProtocol.buildPreludeMessages()

        assertTrue(runCatching { store.recordQuestion(turn, turn.question, prelude.dropLast(1)) }.isFailure)
        assertTrue(store.work(id, a.id).isEmpty())
        repeat(2) { store.recordQuestion(turn, turn.question, prelude) }

        val work = store.work(id, a.id)
        assertEquals(listOf(GroupWork(trigger.id, listOf(turn.question) + prelude)), work)
        val replay = GroupTurn.idle(thread, a.id, remote = false).history(work)
        assertEquals(listOf(turn.question) + prelude, replay.takeLast(1 + prelude.size))
        assertEquals(listOf(attachment), checkNotNull(store.get(id)).events.last().attachments)
        assertTrue(turn.question.attachments.isEmpty())
        assertEquals(thread.events, checkNotNull(store.get(id)).events)
        assertTrue(store.work(id, b.id).isEmpty())
        assertTrue(repo.getMessages(a.id).isEmpty())
        assertTrue(store.pending().isEmpty())
    }

    @Test fun groupProgressCommitsBeforeToolsAndDoesNotConsumeFinalReply() = runTest {
        val repo = newRepository()
        val member = GroupMember(repo.ensureAssistant(), "A", "Phone")
        val store = repo.groups
        val id = store.create(GroupProfile("G", listOf(member)))
        val trigger = GroupEvent(text = "Review", mentions = listOf(member.id))
        store.append(id, trigger)
        val run = PendingGroupRun(id, member.id, UUID.randomUUID().toString(), trigger.id)
        val step = AgentMessage(role = MessageRole.ASSISTANT, content = "**Checking**",
            toolCalls = listOf(ToolCall("call", "inspect", "{}")), providerPayloadJson = "private")
        suspend fun record(row: AgentMessage) = store.record(id, member.id, trigger.id, row, run)
        val update = checkNotNull(record(step)).event(member, trigger.id)
        assertNotEquals(step.id, update.id)
        assertEquals(step.content, update.text)
        assertEquals(update, checkNotNull(store.get(id)).events.last())
        record(step)
        val oversized = step.copy(id = UUID.randomUUID().toString(), content = "字".repeat(180_000))
        assertNull(checkNotNull(record(oversized)).text)
        assertEquals(update, checkNotNull(store.get(id)).events.last())
        record(AgentMessage(role = MessageRole.TOOL, toolCallId = "call", content = "private result"))
        val late = step.copy(id = UUID.randomUUID().toString(), content = "Late progress")
        assertNull(store.record(id, member.id, trigger.id, late, run, allowProgress = { false }))
        assertEquals(late, store.work(id, member.id).single().records.last())
        assertEquals(update, checkNotNull(store.get(id)).events.last())
        val final = GroupEvent(id = run.runId, sender = member, triggerId = trigger.id, text = "Done")
        record(AgentMessage(role = MessageRole.ASSISTANT, content = final.text))
        store.publishLocal(run, final)
        assertEquals(listOf(trigger, update, final), checkNotNull(store.get(id)).events.drop(1))
    }

    @Test fun replayAfterInterleavedStepsKeepsStoppedMemberProgressAndPeerFinal() = runTest {
        val store = newRepository().groups
        val a = GroupMember("a", "A", "Phone")
        val b = GroupMember("b", "B", "VPS")
        val id = store.create(GroupProfile("Group", listOf(a, b)))
        val question = GroupEvent(text = "Review", mentions = listOf(a.id, b.id))
        store.append(id, question)
        fun step(sender: GroupMember) = GroupEvent(sender = sender, triggerId = question.id, text = "Checking", progress = true)
        val stopped = step(a)
        val beforeDisconnect = step(b)
        val renamed = b.copy(name = "Editor", device = "Work")
        val roster = GroupEvent(profile = GroupProfile("Group", listOf(a, renamed)))
        val afterReconnect = step(renamed)
        val final = GroupEvent(sender = renamed, triggerId = question.id, text = "Done")
        for (event in listOf(beforeDisconnect, stopped, roster, beforeDisconnect.copy(sender = renamed), afterReconnect, final)) {
            store.append(id, event)
        }
        assertTrue(runCatching { store.append(id, beforeDisconnect.copy(sender = a)) }.isFailure)
        assertTrue(runCatching { store.append(id, beforeDisconnect.copy(sender = renamed, text = "Changed")) }.isFailure)
        assertEquals(listOf(question, beforeDisconnect, stopped, roster, afterReconnect, final), checkNotNull(store.get(id)).events.drop(1))
    }

    @Test fun syncSnapshotChecksRosterAndGenerationOnEachRead() = runTest {
        val store = newRepository().groups
        val a = GroupMember("a", "A", "Phone")
        val b = GroupMember("b", "B", "VPS")
        val profile = GroupProfile("Group", listOf(a, b))
        val id = store.create(profile)
        val initial = checkNotNull(store.readSyncSnapshot(id, null))
        val removed = GroupEvent(profile = profile.copy(members = listOf(a)))
        store.append(id, removed)
        val current = checkNotNull(store.readSyncSnapshot(id, initial))
        assertEquals(setOf(a.id), current.memberIds)
        assertEquals(removed, current.thread.events.last())
        store.clear(id, removed.id)
        val reset = checkNotNull(store.readSyncSnapshot(id, current))
        assertNotEquals(initial.thread.events.first().id, reset.thread.events.single().id)
        assertEquals(setOf(a.id), reset.memberIds)
    }

    @Test fun clearingGroupReplacesGenerationAndRejectsUnconfirmedCompactions() = runTest {
        val repo = newRepository()
        val local = GroupMember(repo.ensureAssistant(), "A", "Phone")
        val remote = GroupMember(HostedId(UUID.randomUUID().toString(), UUID.randomUUID().toString()).key, "B", "VPS")
        val profile = GroupProfile("Group", listOf(local, remote), "Keep")
        val store = repo.groups
        val id = store.create(profile)
        val generation = store.authorizedGroups(local.id).single().events.first().id
        val item = GroupEvent(text = "old public record")
        store.append(id, item)
        store.record(id, local.id, item.id, question("old work"))
        store.saveDraft(id, GroupDraft("unsent", replyTo = item.id))
        val pending = PendingGroupRun(id, remote.id, UUID.randomUUID().toString(), item.id, compacting = true)
        store.track(pending)
        assertTrue(runCatching { store.clear(id, item.id) }.isFailure)
        assertEquals(pending, store.pending().single())
        store.forget(pending.runId)
        store.clear(id, item.id)
        val first = store.authorizedGroups(local.id).single().events.single()
        assertTrue(first.id != generation)
        assertEquals(profile, first.profile)
        assertTrue(store.work(id, local.id).isEmpty())
        assertEquals(GroupDraft("unsent"), store.loadDraft(id))
        store.append(id, GroupEvent(profile = profile.copy(members = listOf(remote))))
        assertTrue(store.authorizedGroups(local.id).isEmpty())
        assertTrue(runCatching { store.clear(id, first.id) }.isFailure)
    }

    @Test fun groupDraftSurvivesReopenAndCommitsAttachmentsOnlyWithSuccessfulSend() = runTest {
        val root = context.cacheDir.resolve(UUID.randomUUID().toString())
        val (group, draft, interrupted) = withFileRepository(root) { repo ->
            repo.openStorage()
            val member = GroupMember(repo.ensureAssistant(), "A", "Phone")
            val group = repo.groups.create(GroupProfile("G", listOf(member)))
            val previous = GroupEvent(text = "Context")
            repo.groups.append(group, previous)
            val copied = repo.attachmentStore.fileFor("${GROUP_DRAFT_FILE_PREFIX}kept.txt").apply { writeText("kept") }
            val interrupted = repo.attachmentStore.fileFor("${GROUP_DRAFT_FILE_PREFIX}interrupted.txt").apply { writeText("partial") }
            val draft = GroupDraft("Question", listOf(member.id), replyTo = previous.id,
                attachments = listOf(MessageAttachment(name = "kept.txt", mimeType = "text/plain", localPath = copied.path)))
            repo.groups.saveDraft(group, draft)
            Triple(group, draft, interrupted)
        }
        withFileRepository(root) { repo ->
            repo.openStorage()
            assertFalse(interrupted.exists())
            assertEquals(draft, repo.groups.loadDraft(group))
            val copied = File(draft.attachments.single().localPath)
            assertEquals("kept", copied.readText())
            val event = GroupEvent(text = draft.text, mentions = draft.mentions, replyTo = draft.replyTo,
                attachments = draft.attachments)
            assertTrue(runCatching { repo.groups.sendDraft(group, draft.copy(text = "stale"), event) }.isFailure)
            assertTrue(runCatching { repo.groups.sendDraft(group, draft, event.copy(replyTo = "missing")) }.isFailure)
            assertEquals(draft, repo.groups.loadDraft(group))
            assertEquals(2, repo.groups.get(group)!!.events.size)
            repo.groups.sendDraft(group, draft, event)
            assertEquals(GroupDraft(), repo.groups.loadDraft(group))
            assertEquals(event, repo.groups.get(group)!!.events.last())
            assertEquals("kept", copied.readText())
            repo.groups.delete(group)
            assertFalse(copied.exists())
            assertTrue(runCatching { repo.groups.saveDraft(group, draft) }.isFailure)
        }
    }

    @Test fun invalidRemoteBatchKeepsDraftAndDoesNotRestrictPhoneOnlySend() = runTest {
        val repo = newRepository()
        val local = GroupMember(repo.ensureAssistant(), "A", "Phone")
        val remote = GroupMember(HostedId(UUID.randomUUID().toString(), UUID.randomUUID().toString()).key, "B", "VPS")
        val group = repo.groups.create(GroupProfile("G", listOf(local, remote)))
        val empty = repo.attachmentStore.fileFor("${GROUP_DRAFT_FILE_PREFIX}empty.txt").apply { createNewFile() }
        val draft = GroupDraft("Question", listOf(remote.id), attachments = listOf(
            MessageAttachment(name = empty.name, mimeType = "text/plain", localPath = empty.path)))
        repo.groups.saveDraft(group, draft)
        val event = GroupEvent(text = draft.text, mentions = draft.mentions, attachments = draft.attachments,
            remoteAttachmentRecipients = listOf(remote.id))
        assertTrue(runCatching { repo.groups.sendDraft(group, draft, event) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(draft, repo.groups.loadDraft(group))
        assertEquals(1, checkNotNull(repo.groups.get(group)).events.size)
        val localDraft = draft.copy(mentions = listOf(local.id))
        repo.groups.saveDraft(group, localDraft)
        repo.groups.sendDraft(group, localDraft, event.copy(mentions = localDraft.mentions, remoteAttachmentRecipients = emptyList()))
        assertEquals(GroupDraft(), repo.groups.loadDraft(group))
        assertEquals(localDraft.attachments, checkNotNull(repo.groups.get(group)).events.last().attachments)
        assertTrue(empty.exists())
    }

    @Test fun groupDraftRemovalAndDeletionReleaseOnlyUnsharedFilesAndStayOutOfBackups() = runTest {
        val repo = newRepository()
        val owner = repo.ensureAssistant()
        val group = repo.groups.create(GroupProfile("G", listOf(GroupMember(owner, "A", "Phone"))))
        val peer = repo.groups.create(GroupProfile("Other", listOf(GroupMember(owner, "A", "Phone"))))
        fun attachment(name: String) = MessageAttachment(name = name, mimeType = "text/plain",
            localPath = repo.attachmentStore.fileFor(name).apply { writeText(name) }.path)
        val removed = attachment("group-remove.txt")
        val deleted = attachment("group-delete.txt")
        val shared = attachment("group-shared.txt")
        val draft = GroupDraft("Not published", everyone = true, attachments = listOf(removed, deleted, shared))
        val otherDraft = GroupDraft("Independent", attachments = listOf(shared))
        repo.groups.saveDraft(group, draft)
        repo.groups.saveDraft(peer, otherDraft)
        assertEquals(0, repo.backupManager.export(ByteArrayOutputStream(), includeSecrets = false).attachments)
        repo.groups.saveDraft(group, draft.copy(attachments = listOf(deleted, shared)))
        assertFalse(File(removed.localPath).exists())
        repo.groups.delete(group)
        assertFalse(File(deleted.localPath).exists())
        assertTrue(File(shared.localPath).isFile)
        assertEquals(otherDraft, repo.groups.loadDraft(peer))
        repo.groups.delete(peer)
        assertFalse(File(shared.localPath).exists())
    }

    @Test fun groupBackupRestoresAttachmentsAndDeletionKeepsFilesSharedWithOtherHistories() = runTest {
        val source = newRepository()
        val assistant = source.ensureAssistant()
        val member = GroupMember(assistant, "A", "Phone")
        val profile = GroupProfile("Engineering", listOf(member))
        val group = source.groups.create(profile)
        val workFile = source.attachmentStore.fileFor("only-in-work.txt").apply { writeText("private") }
        val common = source.attachmentStore.fileFor("shared.txt").apply { writeText("shared") }
        val workAttachment = MessageAttachment(name = "private.txt", mimeType = "text/plain", localPath = workFile.path)
        val sharedAttachment = MessageAttachment(name = "shared.txt", mimeType = "text/plain", localPath = common.path)
        val chat = AgentMessage(role = MessageRole.USER, content = "A private question", attachments = listOf(sharedAttachment))
        source.appendMessage(assistant, chat)
        val trigger = GroupEvent(text = "Review", mentions = listOf(member.id), attachments = listOf(sharedAttachment))
        source.groups.append(group, trigger)
        source.groups.record(group, member.id, trigger.id, AgentMessage(role = MessageRole.TOOL, attachments = listOf(workAttachment)))
        source.discardUnreferencedDraftFile(sharedAttachment)
        assertTrue(common.isFile)
        val archive = ByteArrayOutputStream()
        val summary = source.backupManager.export(archive, includeSecrets = false)
        assertEquals(1, summary.groups)
        assertEquals(2, summary.attachments)

        val restored = newRepository()
        val unrelated = restored.groups.create(profile.copy(title = "Other project"))
        restored.backupManager.import(archive.toByteArray().inputStream()) {}
        assertNotNull(restored.groups.get(unrelated))
        val restoredEvent = checkNotNull(restored.groups.get(group)).events.last()
        assertEquals(trigger.copy(attachments = emptyList()), restoredEvent.copy(attachments = emptyList()))
        val restoredCommon = File(restoredEvent.attachments.single().localPath)
        val restoredWork = File(restored.groups.work(group, member.id).single().records.single().attachments.single().localPath)
        assertEquals("shared", restoredCommon.readText())
        assertEquals("private", restoredWork.readText())
        assertEquals(restoredCommon.path, restored.getMessages(assistant).single().attachments.single().localPath)

        val old = File(restored.attachmentStore.pathFor("newer.txt")).apply { writeText("newer") }
        restored.groups.append(group, GroupEvent(text = "Not in backup", attachments = listOf(sharedAttachment.copy(localPath = old.path))))
        restored.backupManager.import(archive.toByteArray().inputStream()) {}
        assertFalse(old.exists())
        assertEquals(restoredEvent, checkNotNull(restored.groups.get(group)).events.last())
        restored.groups.delete(group)
        assertNull(restored.groups.get(group))
        assertTrue(restored.groups.work(group, member.id).isEmpty())
        assertFalse(restoredWork.exists())
        assertTrue(restoredCommon.exists())
        assertNotNull(restored.groups.get(unrelated))
        restored.deleteMessage(assistant, chat.id)
        assertFalse(restoredCommon.exists())
    }

    @Test fun inaccessibleGroupDownloadDoesNotPreventStorageOpeningOrCleaningOtherFragments() = runTest {
        val root = context.cacheDir.resolve(UUID.randomUUID().toString())
        val member = GroupMember(HostedId(UUID.randomUUID().toString(), UUID.randomUUID().toString()).key, "A", "VPS")
        val partial = withFileRepository(root) { repo ->
            repo.openStorage()
            val group = repo.groups.create(GroupProfile("G", listOf(member)))
            val trigger = GroupEvent(text = "Draw", mentions = listOf(member.id))
            repo.groups.append(group, trigger)
            val run = PendingGroupRun(group, member.id, UUID.randomUUID().toString(), trigger.id)
            repo.groups.track(run)
            val prefix = "group-${run.runId}_"
            val blocked = File(repo.attachmentStore.root, "${prefix}blocked").apply {
                check(mkdir())
                resolve("content").writeText("not an empty directory")
            }
            val removable = File(repo.attachmentStore.root, "${prefix}partial.png").apply { writeBytes(byteArrayOf(1)) }
            Triple(run, blocked, removable)
        }
        val (run, blocked, removable) = partial
        withFileRepository(root) { repo ->
            repo.openStorage()
            assertTrue(blocked.resolve("content").isFile)
            assertFalse(removable.exists())
            assertEquals(listOf(run), repo.groups.pending())
            assertNotNull(repo.groups.get(run.groupId))
        }
    }

    @Test fun failedGroupMediaDownloadCanResumeAfterRestartWithoutPartialPublication() = runTest {
        val root = context.cacheDir.resolve(UUID.randomUUID().toString())
        val member = GroupMember(HostedId(UUID.randomUUID().toString(), UUID.randomUUID().toString()).key, "A", "VPS")
        val trigger = GroupEvent(text = "Draw and speak", mentions = listOf(member.id))
        val picture = MessageAttachment(name = "image.png", mimeType = "image/png", localPath = "", kind = AttachmentKind.IMAGE, sizeBytes = 3)
        val audio = MessageAttachment(name = "voice.mp3", mimeType = "audio/mpeg", localPath = "", sizeBytes = 3, transcript = "hello")
        val file = MessageAttachment(name = "report.bin", mimeType = com.henry.dalapp.agent.GROUP_FILE_MIME, localPath = "", sizeBytes = 3)
        val reply = GroupEvent(sender = member, triggerId = trigger.id, attachments = listOf(picture, audio, file))
        val data = byteArrayOf(1, 2, 3)
        val base64 = java.util.Base64.getEncoder()
        val chunk = com.henry.dalapp.host.HostFileChunk(0, 3, base64.encodeToString(data),
            base64.encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(data)))
        val run = withFileRepository(root) { repo ->
            repo.openStorage()
            val group = repo.groups.create(GroupProfile("G", listOf(member)))
            repo.groups.append(group, trigger)
            val pending = PendingGroupRun(group, member.id, reply.id, trigger.id)
            repo.groups.track(pending)
            for (invalid in listOf(file.copy(localPath = "/not-local"), file.copy(name = "../not-local"),
                    file.copy(sizeBytes = MessageAttachment.MAX_BYTES + 1), file.copy(transcript = "spoof"))) {
                val forged = reply.copy(attachments = listOf(invalid))
                assertTrue(runCatching { repo.groups.publishHosted(pending, forged) { chunk } }.isFailure)
            }
            assertTrue(runCatching { repo.groups.publishHosted(pending, reply) {
                if (it.attachmentId == file.id) chunk.copy(digest = "wrong") else chunk
            } }.isFailure)
            assertEquals(trigger, repo.groups.get(group)!!.events.last())
            assertTrue(repo.attachmentStore.root.listFiles().orEmpty().isEmpty())
            // A killed process never reaches the download finally block.
            File(repo.attachmentStore.root, "group-${pending.runId}_partial.png").writeBytes(data)
            pending
        }
        withFileRepository(root) { repo ->
            repo.openStorage()
            assertEquals(run, repo.groups.pending().single())
            assertTrue(repo.attachmentStore.root.listFiles().orEmpty().isEmpty())
            repo.groups.publishHosted(run, reply) { request ->
                assertEquals(run.runId, request.groupRunId)
                chunk
            }
            assertTrue(repo.groups.pending().isEmpty())
            val committed = repo.groups.get(run.groupId)!!.events.single { it.id == reply.id }
            assertEquals(reply.attachments, committed.attachments.map { it.copy(localPath = "") })
            val files = committed.attachments.map { checkNotNull(repo.attachmentStore.resolveOwned(it.localPath)) }
            files.forEach { assertArrayEquals(data, it.readBytes()) }
            repo.groups.delete(run.groupId)
            assertTrue(files.none { it.exists() })
        }
    }

    @Test fun stoppedHostedRunCanOnlyPublishConfirmedMediaFromItsOriginalRun() = runTest {
        withFileRepository(context.cacheDir.resolve(UUID.randomUUID().toString())) { repo ->
            repo.openStorage()
            val member = GroupMember(HostedId(UUID.randomUUID().toString(), UUID.randomUUID().toString()).key, "A", "VPS")
            val group = repo.groups.create(GroupProfile("G", listOf(member)))
            val trigger = GroupEvent(text = "Draw", mentions = listOf(member.id))
            repo.groups.append(group, trigger)
            val picture = MessageAttachment(name = "image.png", mimeType = "image/png", localPath = "", kind = AttachmentKind.IMAGE, sizeBytes = 3)
            val reply = GroupEvent(sender = member, replyTo = trigger.id, triggerId = trigger.id, attachments = listOf(picture))
            val pending = PendingGroupRun(group, member.id, reply.id, trigger.id)
            repo.groups.track(pending)
            val data = byteArrayOf(1, 2, 3)
            val base64 = java.util.Base64.getEncoder()
            val chunk = com.henry.dalapp.host.HostFileChunk(0, 3, base64.encodeToString(data),
                base64.encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(data)))
            val automatic = reply.copy(text = "Completed")
            assertTrue(runCatching { repo.groups.publishHosted(pending, automatic) {
                repo.groups.stopPending(group)
                chunk
            } }.isFailure)
            val stopped = repo.groups.pending().single()
            assertEquals(pending.copy(stopping = true), stopped)
            assertTrue(repo.attachmentStore.root.listFiles().orEmpty().isEmpty())
            for (forged in listOf(reply.copy(text = "Private draft"), reply.copy(mentions = listOf(member.id)), reply.copy(replyTo = null))) {
                assertTrue(runCatching { repo.groups.publishHosted(stopped, forged) { error("Rejected before downloading") } }.isFailure)
            }
            assertEquals(trigger, repo.groups.get(group)!!.events.last())
            assertEquals(listOf(stopped), repo.groups.pending())
            repo.groups.publishHosted(stopped, reply) { request ->
                assertEquals(stopped.runId, request.groupRunId)
                assertEquals(picture.id, request.attachmentId)
                chunk
            }
            var extraDownloads = 0
            assertTrue(runCatching { repo.groups.publishHosted(stopped, reply) { extraDownloads++; chunk } }.isFailure)
            assertEquals(0, extraDownloads)
            assertEquals(1, repo.groups.get(group)!!.events.count { it.id == stopped.runId })
            assertEquals(reply, repo.groups.get(group)!!.events.last().let { it.copy(attachments = it.attachments.map { file -> file.copy(localPath = "") }) })
            assertTrue(repo.groups.pending().isEmpty())
        }
    }

    @Test fun groupReviewPublishesOnlyTheVerifiedReceiptAndDoesNotRecreateItsFile() = runTest {
        withFileRepository(context.cacheDir.resolve(UUID.randomUUID().toString())) { repo ->
            repo.openStorage()
            val member = GroupMember("phone", "A", "Phone")
            val trigger = GroupEvent(text = "Draw", mentions = listOf(member.id))
            val id = repo.groups.create(GroupProfile("G", listOf(member)))
            val earlier = trigger.copy(id = UUID.randomUUID().toString())
            repo.groups.append(id, earlier)
            repo.groups.append(id, trigger)
            val pending = PendingGroupRun(id, member.id, UUID.randomUUID().toString(), trigger.id)
            val turn = com.henry.dalapp.agent.GroupTurn(com.henry.dalapp.agent.GroupInput(repo.groups.get(id)!!, member.id, trigger.id))
            val file = repo.attachmentStore.fileFor("picture.png").apply { writeBytes(byteArrayOf(1, 2)) }
            val picture = MessageAttachment(name = file.name, mimeType = "image/png", localPath = file.path, kind = AttachmentKind.IMAGE)
            val row = AgentMessage(role = MessageRole.TOOL, toolName = com.henry.dalapp.agent.IMAGE_GENERATE_TOOL_NAME,
                toolStatus = ToolOutcomeStatus.SUCCEEDED, attachments = listOf(picture.copy(awaitingReview = true)))
            val first = com.henry.dalapp.agent.GroupTurn(turn.input.copy(triggerId = earlier.id))
            val prior = pending.copy(runId = UUID.randomUUID().toString(), triggerId = earlier.id)
            val old = row.copy(id = UUID.randomUUID().toString(), attachments = listOf(
                picture.copy(id = UUID.randomUUID().toString(), awaitingReview = true)))
            repo.groups.record(id, member.id, trigger.id, first.question, prior)
            repo.groups.record(id, member.id, trigger.id, old, prior)
            repo.groups.record(id, member.id, trigger.id, turn.question, pending)
            repo.groups.record(id, member.id, trigger.id, row, pending)
            assertTrue(repo.groups.pending().isEmpty())
            assertNull(turn.recoverMedia(repo.groups.work(id, member.id)))
            val plan = com.henry.dalapp.agent.ToolCall("check", com.henry.dalapp.agent.TASK_PLAN_TOOL_NAME,
                """{"goal":"Draw","steps":[{"title":"Draw","status":"completed"}],"criteria":[{"title":"Done","met":true}],"status":"completed"}""")
            repo.groups.record(id, member.id, trigger.id, AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(plan)), pending)
            val receipt = AgentMessage(role = MessageRole.TOOL, toolName = plan.name, toolCallId = plan.id,
                toolStatus = ToolOutcomeStatus.SUCCEEDED, content = plan.argumentsJson)
            assertTrue(runCatching { repo.groups.record(id, member.id, trigger.id, receipt, pending, setOf(old.id)) }.isFailure)
            assertTrue(repo.groups.pending().isEmpty())
            repo.groups.record(id, member.id, trigger.id, receipt, pending, setOf(row.id))
            assertNull(first.recoverMedia(repo.groups.work(id, member.id)))
            assertEquals(listOf(pending), repo.groups.pending())
            assertEquals(listOf(picture), turn.recoverMedia(repo.groups.work(id, member.id))?.attachments)
            val completed = checkNotNull(com.henry.dalapp.agent.TaskPlanTool.fromReceipt(receipt))
            for (status in listOf("active", "completed", "blocked")) {
                val next = completed.copy(status = status, reason = "Missing input".takeIf { status == "blocked" })
                val update = plan.copy(id = status, argumentsJson = com.henry.dalapp.agent.AgentJson.encodeToString(
                    com.henry.dalapp.agent.TaskPlan.serializer(), next))
                repo.groups.record(id, member.id, trigger.id, AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(update)), pending)
                repo.groups.record(id, member.id, trigger.id, receipt.copy(id = UUID.randomUUID().toString(),
                    toolCallId = update.id, content = update.argumentsJson), pending)
                assertEquals(status == "completed", pending in repo.groups.pending())
                assertEquals(status == "completed", turn.recoverMedia(repo.groups.work(id, member.id)) != null)
            }
        }
    }

    @Test fun localGroupMediaIsRecoverableAfterProcessDeathAndStopsWithoutAnRpc() = runTest {
        val root = context.cacheDir.resolve(UUID.randomUUID().toString())
        val member = GroupMember("phone", "A", "Phone")
        val trigger = GroupEvent(text = "Draw", mentions = listOf(member.id))
        val run = withFileRepository(root) { repo ->
            repo.openStorage()
            val id = repo.groups.create(GroupProfile("G", listOf(member)))
            repo.groups.append(id, trigger)
            val pending = PendingGroupRun(id, member.id, UUID.randomUUID().toString(), trigger.id)
            val turn = com.henry.dalapp.agent.GroupTurn(com.henry.dalapp.agent.GroupInput(repo.groups.get(id)!!, member.id, trigger.id))
            repo.groups.record(id, member.id, trigger.id, turn.question, pending)
            val file = repo.attachmentStore.fileFor("picture.png").apply { writeBytes(byteArrayOf(1, 2)) }
            val picture = MessageAttachment(name = file.name, mimeType = "image/png", localPath = file.path, kind = AttachmentKind.IMAGE)
            val row = AgentMessage(role = MessageRole.TOOL, toolName = com.henry.dalapp.agent.IMAGE_GENERATE_TOOL_NAME,
                toolStatus = ToolOutcomeStatus.SUCCEEDED, attachments = listOf(picture))
            repo.groups.record(id, member.id, trigger.id, row.copy(id = "preview", toolName = "read_image"), pending)
            assertTrue(repo.groups.pending().isEmpty())
            repo.groups.record(id, member.id, trigger.id, row, pending)
            val audio = repo.attachmentStore.fileFor("voice.mp3").apply { writeBytes(byteArrayOf(7, 8)) }
            val voice = MessageAttachment(name = audio.name, mimeType = "audio/mpeg", localPath = audio.path,
                transcript = "Hi", sizeBytes = audio.length())
            repo.groups.record(id, member.id, trigger.id, row.copy(id = "voice",
                toolName = com.henry.dalapp.agent.GENERATE_SPEECH_TOOL, attachments = listOf(voice)), pending)
            val snapshots = com.henry.dalapp.media.WorkspaceImageSnapshot(repo.attachmentStore)
            val document = snapshots.saveDocument("report.bin", com.henry.dalapp.agent.GROUP_FILE_MIME, byteArrayOf(3, 4))
            repo.groups.record(id, member.id, trigger.id, row.copy(id = "published-file",
                toolName = com.henry.dalapp.agent.PRESENT_TOOL_NAME, attachments = listOf(document)), pending)
            snapshots.receiptStored(listOf(document))
            val unpublished = snapshots.saveDocument("discard.bin", com.henry.dalapp.agent.GROUP_FILE_MIME, byteArrayOf(0))
            snapshots.discardPending()
            assertFalse(File(unpublished.localPath).exists())
            assertEquals(trigger, repo.groups.get(id)!!.events.last())
            assertTrue(repo.groups.stopPending(id).isEmpty())
            pending
        }
        withFileRepository(root) { repo ->
            repo.openStorage()
            val stopped = run.copy(stopping = true)
            assertEquals(stopped, repo.groups.pending().single())
            val thread = repo.groups.get(run.groupId)!!
            val turn = com.henry.dalapp.agent.GroupTurn(com.henry.dalapp.agent.GroupInput(thread, member.id, trigger.id))
            val media = checkNotNull(turn.recoverMedia(repo.groups.work(run.groupId, member.id)))
            assertEquals(listOf("picture.png", "voice.mp3", "report.bin"), media.attachments.map { it.name })
            val document = media.attachments.last()
            assertArrayEquals(byteArrayOf(3, 4), File(document.localPath).readBytes())
            val event = GroupEvent(id = run.runId, sender = member, replyTo = trigger.id, triggerId = trigger.id, attachments = media.attachments)
            val forged = event.copy(attachments = media.attachments.dropLast(1) + document.copy(name = "changed.bin"))
            assertTrue(runCatching { repo.groups.publishLocal(stopped, forged) }.isFailure)
            assertTrue(runCatching { repo.groups.publishLocal(stopped, event.copy(text = "draft")) }.isFailure)
            assertTrue(runCatching { repo.groups.publishLocal(run, event.copy(text = "late success")) }.isFailure)
            assertTrue(runCatching { repo.groups.publishLocal(run, event.copy(text = "late success", attachments = emptyList())) }.isFailure)
            assertEquals(trigger, repo.groups.get(run.groupId)!!.events.last())
            repo.groups.publishLocal(stopped, event)
            assertTrue(runCatching { repo.groups.publishLocal(stopped, event) }.isFailure)
            assertTrue(repo.groups.pending().isEmpty())
            assertEquals(event, repo.groups.get(run.groupId)!!.events.single { it.id == run.runId })
            val next = trigger.copy(id = UUID.randomUUID().toString())
            repo.groups.append(run.groupId, next)
            val interrupted = run.copy(runId = UUID.randomUUID().toString(), triggerId = next.id)
            val nextTurn = com.henry.dalapp.agent.GroupTurn(
                com.henry.dalapp.agent.GroupInput(repo.groups.get(run.groupId)!!, member.id, next.id),
            )
            repo.groups.record(run.groupId, member.id, next.id, nextTurn.question, interrupted)
            val layout = ReplyLayout(listOf(ReplyPart(ReplyKind.IMAGE)))
            val image = media.attachments.first()
            val native = AgentMessage(role = MessageRole.ASSISTANT, expression = layout, attachments = listOf(image))
            repo.groups.record(run.groupId, member.id, next.id, native, interrupted)
            assertEquals(interrupted, repo.groups.pending().single())
            assertTrue(repo.groups.stopPending(run.groupId).isEmpty())
            val declined = interrupted.copy(stopping = true)
            assertEquals(declined, repo.groups.pending().single())
            assertEquals(native, repo.groups.work(run.groupId, member.id).last().records.last())
            val pendingMedia = checkNotNull(nextTurn.recoverMedia(repo.groups.work(run.groupId, member.id)))
            assertEquals(listOf(image), pendingMedia.attachments)
            assertEquals(next, repo.groups.get(run.groupId)!!.events.last())
            repo.groups.forget(interrupted.runId)
            assertTrue(repo.groups.pending().isEmpty())
            val refused = event.copy(id = interrupted.runId, triggerId = next.id, replyTo = next.id, attachments = pendingMedia.attachments)
            assertTrue(runCatching { repo.groups.publishLocal(declined, refused) }.isFailure)
            assertEquals(next, repo.groups.get(run.groupId)!!.events.last())
        }
    }

    @Test fun unconfirmedRemoteRunSurvivesReopenButIsNotRestoredFromBackup() = runTest {
        val root = context.cacheDir.resolve(UUID.randomUUID().toString())
        val member = GroupMember(HostedId(UUID.randomUUID().toString(), UUID.randomUUID().toString()).key, "Review", "VPS")
        val archive = ByteArrayOutputStream()
        val (pending, peerRun) = withFileRepository(root) { repo ->
            repo.openStorage()
            val peer = member.copy(id = HostedId(UUID.randomUUID().toString(), UUID.randomUUID().toString()).key)
            val id = repo.groups.create(GroupProfile("Remote project", listOf(member, peer)))
            val trigger = GroupEvent(text = "Review", mentions = listOf(member.id, peer.id))
            repo.groups.append(id, trigger)
            val run = PendingGroupRun(id, member.id, UUID.randomUUID().toString(), trigger.id)
            repo.groups.track(run)
            assertTrue(runCatching { repo.groups.track(run.copy(runId = UUID.randomUUID().toString())) }.isFailure)
            val other = run.copy(memberId = peer.id, runId = UUID.randomUUID().toString())
            repo.groups.track(other)
            val stopping = run.copy(stopping = true)
            val stoppingPeer = other.copy(stopping = true)
            assertEquals(setOf(stopping, stoppingPeer), repo.groups.stopPending(id).toSet())
            assertEquals(setOf(stopping, stoppingPeer), repo.groups.stopPending(id).toSet())
            repo.backupManager.export(archive, includeSecrets = false)
            stopping to stoppingPeer
        }
        withFileRepository(root) { repo ->
            repo.openStorage()
            assertEquals(setOf(pending, peerRun), repo.groups.pending().toSet())
            repo.groups.forget(peerRun.runId)
            assertEquals(listOf(pending), repo.groups.pending())
            assertTrue(runCatching { repo.groups.delete(pending.groupId) }.isFailure)
            assertTrue(runCatching { repo.backupManager.import(archive.toByteArray().inputStream()) {} }
                .exceptionOrNull() is BackupRestoreBusyException)
            repo.groups.forget(pending.runId)
            assertTrue(repo.groups.stopPending(pending.groupId).isEmpty()) // A late stop cannot recreate a confirmed run.
            assertTrue(repo.groups.pending().isEmpty())
            repo.groups.delete(pending.groupId)
            assertNull(repo.groups.get(pending.groupId))
        }
        val restored = newRepository()
        restored.backupManager.import(archive.toByteArray().inputStream()) {}
        assertNotNull(restored.groups.get(pending.groupId))
        assertTrue(restored.groups.pending().isEmpty())
    }
    @Test fun groupBackupRejectsUnknownPrivateAnchorAndRepeatedPublicReply() = runTest {
        val repo = newRepository()
        val member = GroupMember(repo.ensureAssistant(), "Review", "Phone")
        val id = repo.groups.create(GroupProfile("Engineering", listOf(member)))
        val trigger = GroupEvent(text = "Review", mentions = listOf(member.id))
        repo.groups.append(id, trigger)
        val response = GroupEvent(sender = member, text = "Done", triggerId = trigger.id)
        repo.groups.append(id, response)
        val payload = repo.snapshotForBackup(includeSecrets = false)
        val group = payload.groups.single()
        val wrongAnchor = group.copy(work = mapOf(member.id to listOf(
            GroupWorkRecord("missing", AgentMessage(role = MessageRole.ASSISTANT)),
        )))
        val duplicate = group.copy(events = group.events + response.copy(id = UUID.randomUUID().toString()))
        for (invalid in listOf(wrongAnchor, duplicate)) {
            assertTrue(runCatching { repo.restoreFromBackup(payload.copy(groups = listOf(invalid))) }
                .exceptionOrNull() is BackupFormatException)
            assertEquals(group.events, repo.groups.get(id)?.events)
        }
    }
}
