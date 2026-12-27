package com.henry.dalapp.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.ModelListAuth
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderType
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.MemoryDescription
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.agent.RequestLogEntry
import com.henry.dalapp.agent.TokenUsage
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.agent.WebSearchProvider
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.session.AssistantWorkspaces
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import com.henry.dalapp.session.GenerationState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupRestoreTest {
    private lateinit var db: LocalDatabases
    private lateinit var repo: DalappRepository
    private lateinit var memoryRoot: File
    private lateinit var store: DataStore<Preferences>
    private var revokeWorkspaceAccess: (Set<String>) -> Unit = {}
    private var resetHistory: suspend (Set<String>) -> Unit = {}
    private val preferenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // A reversible test envelope exercises real DataStore reads and writes without AndroidKeyStore.
    private fun seal(plain: String) = "fixture:" + Base64.getEncoder().encodeToString(plain.encodeToByteArray())
    private fun open(raw: String) = Base64.getDecoder().decode(raw.removePrefix("fixture:")).decodeToString()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = context.cacheDir
        val file = root.resolve("${UUID.randomUUID()}.preferences_pb")
        store = PreferenceDataStoreFactory.create(scope = preferenceScope) { file }
        val preferences = AppPreferencesStore(store, ProviderPreferences(::seal, ::open))
        db = memoryDatabases(context)
        memoryRoot = root.resolve("memory-${UUID.randomUUID()}")
        repo = DalappRepository(db, AssistantDirectories(memoryRoot, db.main.memoryDao()),
            root.resolve("skills-${UUID.randomUUID()}"), preferences,
            AttachmentStore(root.resolve("attachments-${UUID.randomUUID()}")),
            revokeWorkspaceAccess = { revokeWorkspaceAccess(it) }, onChatHistoryImported = { resetHistory(it) })
    }

    @After
    fun tearDown() {
        preferenceScope.cancel()
        db.close()
    }

    @Test
    fun reservedAndUnusableAssistantKeysAreRejectedBeforeReplacingHistory() = runTest {
        val owner = repo.ensureAssistant()
        val original = repo.snapshotForBackup(includeSecrets = false).conversations.single { it.id == owner }
        for (key in listOf("self", "x".repeat(257), "task-run:one", "group:one", "host:a:b", "a b")) {
            val archive = DalappBackupPayload(conversations = listOf(original.copy(id = key)))
            assertTrue(runCatching { repo.restoreFromBackup(archive) }.exceptionOrNull() is BackupFormatException)
        }
        assertTrue(db.main.localChatDao().pendingResets().isEmpty())
        assertEquals(owner, repo.ensureAssistant())
    }

    @Test
    fun interruptedReadResetIsReplayedFromTheCommittedDatabaseOnNextOpen() = runTest {
        val owner = repo.ensureAssistant()
        val group = repo.groups.create(com.henry.dalapp.agent.GroupProfile("Team", listOf(
            com.henry.dalapp.agent.GroupMember(owner, "Owner", "Phone"))))
        val archive = ByteArrayOutputStream().also { repo.backupManager.export(it, false) }.toByteArray()
        resetHistory = { throw java.io.IOException() }
        repo.backupManager.import(archive.inputStream()) {}
        assertTrue(repo.restoreResetFailure.value is java.io.IOException)
        db.main.localChatDao().queueResets(listOf(PendingChatReset("self"), PendingChatReset("x".repeat(257)),
            PendingChatReset("task-run:one"), PendingChatReset("host:a:b"), PendingChatReset("group-work:one")))
        val replay = mutableListOf<Set<String>>()
        val reopened = DalappRepository(db, AssistantDirectories(memoryRoot, db.main.memoryDao()),
            memoryRoot.resolveSibling("reopened-skills"), repo.preferences, repo.attachmentStore,
            onChatHistoryImported = { replay.add(it) })
        reopened.openStorage()
        reopened.retryRestoreReset()
        assertEquals(listOf(setOf(owner, com.henry.dalapp.agent.groupConversation(group))), replay)
        assertNull(reopened.restoreResetFailure.value)
        assertTrue(db.main.localChatDao().pendingResets().isEmpty())
    }

    @Test
    fun repeatedRestorePreservesLocalDraftReceiptsAndOnlyReclaimsUnownedHistoryFiles() = runTest {
        val owner = repo.ensureAssistant()
        val group = repo.groups.create(com.henry.dalapp.agent.GroupProfile("Team", listOf(
            com.henry.dalapp.agent.GroupMember(owner, "Owner", "Phone"))))
        val archive = ByteArrayOutputStream().also { repo.backupManager.export(it, false) }.toByteArray()
        fun file(name: String) = MessageAttachment(name = name, mimeType = "text/plain",
            localPath = repo.attachmentStore.fileFor(name).apply { writeText(name) }.path)
        val orphan = file("replaced-history.txt")
        val shared = file("kept-by-draft.txt")
        val outgoing = com.henry.dalapp.agent.GroupEvent(text = "old anchor", attachments = listOf(shared))
        repo.groups.append(group, outgoing)
        val draft = GroupDraft(text = "unsent", replyTo = outgoing.id, attachments = listOf(shared))
        repo.groups.saveDraft(group, draft, "group-share")
        repo.appendMessage(owner, AgentMessage(role = MessageRole.USER, content = "replaced",
            attachments = listOf(orphan, shared)))
        val phoneDraft = LocalDraft(owner, "also unsent", emptyList())
        repo.saveDraft(phoneDraft, "phone-share")

        repeat(2) {
            repo.backupManager.import(archive.inputStream()) {}
            assertEquals(draft.copy(replyTo = null), repo.groups.loadDraft(group))
            assertEquals(phoneDraft, repo.loadDrafts().single())
            assertTrue(repo.receivedDraft(com.henry.dalapp.agent.groupConversation(group), "group-share"))
            assertTrue(repo.receivedDraft(owner, "phone-share"))
            assertTrue(File(shared.localPath).isFile)
            assertFalse(File(orphan.localPath).exists())
        }
    }

    @Test
    fun restoringADeletedSkillCannotInheritAnOfflineGrantOrPartiallyApplyTheBackup() = runTest {
        val owner = repo.ensureAssistant()
        val profile = repo.profileFor(owner)
        val doc = com.henry.dalapp.agent.SkillDocument("reserved", "Guide", "Review", "Steps")
        val catalog = com.henry.dalapp.session.SkillCatalog(repo)
        val saved = catalog.save(null, doc)
        val archive = ByteArrayOutputStream().also { repo.backupManager.export(it, false) }.toByteArray()
        catalog.delete(saved)
        val changed = profile.copy(identity = "Keep until the entire restore is allowed")
        assertTrue(repo.replaceProfile(owner, profile, changed))
        val rejected = runCatching {
            repo.backupManager.import(archive.inputStream()) { id ->
                if (id == doc.id) throw com.henry.dalapp.agent.SkillEditException(id)
            }
        }.exceptionOrNull()
        assertTrue(rejected is com.henry.dalapp.agent.SkillEditException)
        assertNull(repo.skillRepo.readSkill(doc.id))
        assertFalse(catalog.skills.value.any { it.id == doc.id })
        assertEquals(changed, repo.profileFor(owner))
        repo.backupManager.import(archive.inputStream()) {}
        val restored = catalog.skills.value.single { it.id == doc.id }
        assertEquals(doc.body, restored.body)
        assertEquals(repo.skillRepo.readSkill(doc.id), restored)
        assertEquals(profile, repo.profileFor(owner))
        repo.backupManager.import(archive.inputStream()) { error("An existing skill is an edit") }
    }

    @Test
    fun manualSidebarOrderMigratesAndRestoresOnlyLocalRanks() = runTest {
        val first = repo.createAssistant("Alpha")
        val pinned = repo.createAssistant("Zulu")
        val dao = db.main.conversationDao()
        dao.upsert(checkNotNull(dao.findById(pinned)).copy(pinned = true))
        repo.openStorage()
        suspend fun savedOrder() = repo.preferences.settings.first().assistantSidebarOrder
        assertEquals(listOf(pinned, first), savedOrder())

        val remoteId = UUID.randomUUID().toString()
        val remote = com.henry.dalapp.host.HostedId(UUID.randomUUID().toString(), remoteId)
        val other = com.henry.dalapp.host.HostedId(UUID.randomUUID().toString(), remoteId)
        repo.reconcileAssistantSidebar(listOf(remote, other))
        val mounted = listOf(pinned, first, remote.key, other.key)
        assertEquals(mounted, savedOrder())
        repeat(2) { repo.moveAssistantInSidebar(remote.key, upward = true, visible = mounted) }
        repo.moveAssistantInSidebar(first, upward = true, visible = mounted)
        assertEquals(listOf(remote.key, first, pinned, other.key), savedOrder())

        val bytes = ByteArrayOutputStream()
        DalappBackupCodec.write(repo.snapshotForBackup(false), bytes)
        val backup = DalappBackupCodec.read(bytes.toByteArray().inputStream())
        assertNull(backup.settings.assistantSidebarOrder)
        assertEquals(listOf(first, pinned), backup.conversations.sortedBy { it.sidebarPosition }.map { it.id })
        repo.moveAssistantInSidebar(first, upward = false, visible = mounted)
        assertEquals(listOf(remote.key, pinned, first, other.key), savedOrder())
        repo.restoreFromBackup(backup)
        assertEquals(listOf(remote.key, first, pinned, other.key), savedOrder())

        val new = repo.createAssistant("Aardvark")
        repo.reconcileAssistantSidebar(listOf(other, remote))
        assertEquals(listOf(remote.key, first, pinned, other.key, new), savedOrder())
        repo.reconcileAssistantSidebar(listOf(other), preserveServers = setOf(remote.server))
        assertEquals(listOf(remote.key, first, pinned, other.key, new), savedOrder())
        repo.reconcileAssistantSidebar(listOf(other))
        assertEquals(listOf(first, pinned, other.key, new), savedOrder())
    }

    @Test
    fun deletionAndRestoreMustWithdrawOnlyAffectedWorkspaceOwnersBeforeMutation() = runTest {
        val owner = repo.ensureAssistant()
        val other = repo.createAssistant("Unrelated", "", "")
        val oldTitle = repo.profileFor(owner).name
        val workspace = File(repo.workspaceFor(owner).status.rootPath)
        val existing = workspace.resolve("local.txt").apply { writeText("existing workspace") }
        val snapshot = repo.snapshotForBackup(false)
        val record = snapshot.conversations.single { it.id == owner }
        val restored = snapshot.copy(conversations = listOf(record.copy(title = "Restored owner")))
        val observed = mutableListOf<Set<String>>()
        val unavailable = IOException("Could not withdraw access")
        var failWithdrawal = true
        revokeWorkspaceAccess = { owners ->
            observed += owners.toSet()
            assertEquals("existing workspace", existing.readText())
            if (failWithdrawal) throw unavailable
        }
        assertTrue(runCatching { repo.restoreFromBackup(restored) }.exceptionOrNull() is IOException)
        assertEquals(oldTitle, repo.profileFor(owner).name)
        assertTrue(runCatching { repo.deleteConversation(owner) }.exceptionOrNull() is IOException)
        assertEquals(oldTitle, repo.profileFor(owner).name)

        failWithdrawal = false
        repo.restoreFromBackup(restored)
        assertEquals("Restored owner", repo.profileFor(owner).name)
        repo.deleteConversation(owner)
        assertFalse(existing.exists())
        assertEquals("Unrelated", repo.profileFor(other).name)
        assertEquals(List(4) { setOf(owner) }, observed)
    }

    @Test
    fun diagnosticsKeepStatsButDropLegacyAndIncomingSecrets() = runTest {
        val raw = "sensitive-fixture"
        val event = com.henry.dalapp.agent.RequestLogEntry(provider = com.henry.dalapp.agent.ProviderType.OPENAI_COMPATIBLE,
            model = "m", url = raw, requestBodyPreview = raw, responsePreview = raw, errorMessage = raw, statusCode = 403)
        val dao = db.main.requestLogDao()
        dao.insert(event.toEntity().copy(url = raw, requestBodyPreview = raw, responsePreview = raw, errorMessage = raw))
        repo.openStorage()
        repo.recordRequestLog(event.copy(id = "new"))
        val logs = dao.observeRecent().first()
        assertEquals(2, logs.size)
        for (row in logs) {
            assertFalse(row.toString().contains(raw))
            assertEquals(403, row.statusCode)
            assertTrue(row.errorMessage != null)
        }
    }

    @Test
    fun diagnosticsDistinguishMeasuredZeroFromUnknownWithoutReinterpretingLegacyRows() = runTest {
        fun entry(id: String, cached: Int?) = RequestLogEntry(id = id, provider = ProviderType.OPENAI_COMPATIBLE,
            model = "m", url = "", usage = TokenUsage(promptTokens = 100, cachedPromptTokens = cached))
        // Older writers stored 0 for both omitted cache and measured zero.
        db.main.requestLogDao().insert(entry("legacy", null).toEntity().copy(cachedPromptTokens = 0))
        repo.recordRequestLog(entry("new-unknown", null))
        repo.recordRequestLog(entry("new-zero", 0))
        repo.recordRequestLog(entry("new-hit", 70))
        repo.recordRequestLog(entry("new-invalid", 101))

        val stored = repo.observeRequestLogs().first().associateBy { it.id }
        assertEquals(5, stored.size)
        for (id in listOf("legacy", "new-unknown", "new-invalid")) {
            assertEquals(100, stored.getValue(id).usage?.promptTokens)
            assertNull(stored.getValue(id).usage?.cachedPromptTokens)
        }
        assertEquals(0, stored.getValue("new-zero").usage?.cachedPromptTokens)
        assertEquals(70, stored.getValue("new-hit").usage?.cachedPromptTokens)
        val overview = repo.observeUsageOverview().first()
        assertEquals(500L, overview.totalPromptTokens)
        assertEquals(70L, overview.totalCachedTokens)
    }

    @Test
    fun restoreAndChatExcludeEachOtherUntilTheirOwnLeaseIsReleased() {
        val generation = GenerationState()
        val caller = checkNotNull(generation.tryAcquireChatOperation("caller"))
        val research = checkNotNull(generation.tryAcquireChatOperation("research"))
        val design = checkNotNull(generation.tryAcquireChatOperation("design"))
        assertNull(generation.tryAcquireChatOperation("research"))
        caller()
        val nextTurn = checkNotNull(generation.tryAcquireChatOperation("caller"))
        caller()
        assertNull(generation.tryAcquireChatOperation("caller"))
        nextTurn()
        design()
        assertNull(generation.tryAcquireBackupRestore())
        research()
        val restore = checkNotNull(generation.tryAcquireBackupRestore())
        research()
        assertNull(generation.tryAcquireChatOperation("caller"))
        restore()
        checkNotNull(generation.tryAcquireChatOperation("caller"))()
    }

    @Test
    fun residentProfileUpdatesUseCompareAndSetAndPreserveOtherPreferences() = runTest {
        val unrelated = stringPreferencesKey("unrelated_fixture")
        store.edit { it[unrelated] = "unchanged" }
        val owner = repo.createAssistant("助手", "当前身份", "  保留风格\n")
        val current = repo.profileFor(owner)
        val candidates = listOf(current.copy(user = "更新后的用户资料"), current.copy(identity = "更新后的助手身份"))

        val accepted = candidates.map { candidate -> async { repo.replaceProfile(owner, current, candidate) } }.awaitAll()

        assertEquals(1, accepted.count { it })
        assertEquals(candidates[accepted.indexOf(true)], repo.profileFor(owner))
        assertEquals("unchanged", store.data.first()[unrelated])
    }

    @Test
    fun secretlessBackupRestoresClearedResidentProfileWithoutConfusingItWithUserMemory() = runTest {
        val profile = ResidentProfile(name = "本机助手", identity = "资料整理员\n", soul = "  简洁而准确\n", user = "我的常驻资料\n")
        val owner = repo.ensureAssistant()
        val memory = repo.memoryFor(owner)
        assertTrue(repo.replaceProfile(owner, ResidentProfile(), profile))
        val note = MemoryDescription.compose("旅行约定", "另外保存的普通记忆", "")
        assertTrue(memory.saveIfCurrent("user.md", note, null))
        val directory = memory.directory().listing
        assertTrue("旅行约定" in directory)
        assertFalse("另外保存的普通记忆" in directory)
        val backupManager = DalappBackupManager(repo)
        val archive = ByteArrayOutputStream()
        backupManager.export(archive, includeSecrets = false)

        assertTrue(repo.replaceProfile(owner, profile, ResidentProfile()))
        assertEquals(ResidentProfile(), repo.profileFor(owner))
        assertTrue(memory.saveIfCurrent("user.md", "导出后修改的版本", note))
        assertFalse("旅行约定" in memory.directory().listing)
        backupManager.import(archive.toByteArray().inputStream()) {}

        assertEquals(profile, repo.profileFor(owner))
        assertEquals(note, memory.readMemory("user.md"))
        assertEquals(note, repo.observeMemories(owner).first().single().body)
        assertEquals(directory, memory.directory().listing)
    }

    @Test
    fun manualOnlySelectionHasNoImplicitTargetAndEstimatesDoNotReserveSsh() = runTest {
        val owner = repo.ensureAssistant()
        val other = repo.createAssistant("另一位助手")
        val manual = SshEnvironmentConfig(id = "manual", name = "Private", host = "hidden.invalid", username = "user")
        val allowed = manual.copy(id = "home", name = "Home", assistantHostKey = "SHA256:${"A".repeat(43)}", assistantIds = setOf(owner))
        db.services.sshEnvironmentDao().upsert(allowed.toEntity())
        val phone = LocalDirectoryWorkspace(memoryRoot)
        AssistantWorkspaces(repo, phone, other, allowed.id, listOf(allowed, manual), emptyList()).use { turn ->
            assertFalse(turn.selectedStatus.ready)
            val catalog = Json.parseToJsonElement(turn.tools.description).jsonObject
            assertEquals(listOf(JsonPrimitive("local")), catalog.getValue("workspaces").jsonArray.map { it.jsonObject["workspace"] })
        }
        for (selected in listOf(manual.id, "missing")) {
            AssistantWorkspaces(repo, phone, owner, selected, listOf(allowed, manual), emptyList()).use { turn ->
                assertFalse(turn.selectedStatus.ready)
                val catalog = Json.parseToJsonElement(turn.tools.description).jsonObject
                assertEquals(JsonNull, catalog["defaultWorkspace"])
                assertEquals(listOf(JsonPrimitive("local"), JsonPrimitive("home")),
                    catalog.getValue("workspaces").jsonArray.map { it.jsonObject["workspace"] })
                assertFalse(turn.tools.description.contains(manual.host))
                assertFalse(turn.tools.description.contains(checkNotNull(allowed.assistantHostKey)))
                val read = turn.tools.createTools().single { it.definition.name == ToolNames.READ }
                checkNotNull(repo.reserveAssistantSsh(allowed, owner))
                repo.releaseAssistantSsh(allowed.id)
                assertTrue(read.prepare(Json.parseToJsonElement("""{"path":"file"}""").jsonObject).failure != null)
                // Preparation reserves the SSH profile, but a read does not touch the network until invoked.
                val pending = read.prepare(Json.parseToJsonElement("""{"workspace":"home","path":"file"}""").jsonObject)
                assertNull(pending.failure)
                assertFalse(repo.deleteSshEnvironment(allowed.id))
            }
            checkNotNull(repo.reserveAssistantSsh(allowed, owner))
            repo.releaseAssistantSsh(allowed.id)
        }
    }

    @Test
    fun aTurnChecksCurrentConsentAndProtectsOnlyTheDeviceInUse() = runTest {
        val owner = repo.ensureAssistant()
        val other = repo.createAssistant("另一位助手")
        val manual = SshEnvironmentConfig(id = "one", name = "Home", host = "one.invalid", username = "user")
        db.services.sshEnvironmentDao().upsert(manual.toEntity())
        assertNull(repo.reserveAssistantSsh(manual, owner))
        val allowed = manual.copy(assistantHostKey = "SHA256:${"A".repeat(43)}", assistantIds = setOf(owner))
        assertTrue(repo.saveSshEnvironment(allowed, manual))
        val original = repo.observeSshEnvironments().first().single()
        assertTrue(original.assistantAllowed)
        assertTrue(original.allowsAssistant(owner))
        assertFalse(original.allowsAssistant(other))
        assertNull(repo.reserveAssistantSsh(original, other))
        assertNull(repo.reserveAssistantSsh(original.copy(host = "elsewhere.invalid"), owner))
        val first = checkNotNull(repo.reserveAssistantSsh(original, owner))
        val second = checkNotNull(repo.reserveAssistantSsh(original, owner))
        first.lock()
        try { assertFalse(second.tryLock()) } finally { first.unlock() }
        repo.releaseAssistantSsh(original.id)
        val backup = DalappBackupPayload(sshEnvironments = listOf(original))
        try {
            assertFalse(repo.saveSshEnvironment(original.copy(name = "changed"), original))
            assertFalse(repo.deleteSshEnvironment(original.id))
            assertTrue(repo.saveSshEnvironment(manual.copy(id = "two"), null))
            assertTrue(runCatching { repo.restoreFromBackup(backup) }.exceptionOrNull() is IllegalStateException)
        } finally {
            repo.releaseAssistantSsh(original.id)
        }
        repo.restoreFromBackup(backup)
        assertEquals(original.assistantHostKey, repo.observeSshEnvironments().first().single { it.id == original.id }.assistantHostKey)
        val restored = repo.observeSshEnvironments().first().single { it.id == original.id }
        assertFalse(restored.assistantAllowed)
        assertTrue(restored.assistantIds.isEmpty())
        assertNull(repo.reserveAssistantSsh(original, owner))
        val stale = runCatching { repo.saveSshEnvironment(original.copy(name = "stale"), original) }
        assertTrue(stale.exceptionOrNull() is DalappRepository.SshEditConflict)
        assertTrue(repo.deleteSshEnvironment(original.id))
        assertNull(repo.reserveAssistantSsh(original, owner))
    }

    @Test
    fun onlyCurrentExplicitGrantsCanReserveAnSshDevice() = runTest {
        val owner = repo.ensureAssistant()
        val manual = SshEnvironmentConfig(id = "srv", name = "Home", host = "home.invalid", username = "user")
        val hostKey = "SHA256:${"A".repeat(43)}"
        val row = manual.toEntity()
        for (invalid in listOf(hostKey, "{}", """{"version":2,"hostKey":"$hostKey","assistantIds":["$owner"]}""")) {
            db.services.sshEnvironmentDao().upsert(row.copy(assistantGrant = invalid))
            val stored = repo.observeSshEnvironments().first().single()
            assertEquals(manual, stored)
            assertNull(repo.reserveAssistantSsh(stored, owner))
        }

        assertTrue(runCatching { repo.saveSshEnvironment(manual.copy(assistantHostKey = "invalid", assistantIds = setOf(owner)), manual) }
            .exceptionOrNull() is IllegalArgumentException)

        val missing = UUID.randomUUID().toString()
        val dangling = manual.copy(assistantHostKey = hostKey, assistantIds = setOf(missing))
        assertTrue(runCatching { repo.saveSshEnvironment(dangling, manual) }.exceptionOrNull() is IllegalArgumentException)
        db.services.sshEnvironmentDao().upsert(dangling.toEntity())
        assertNull(repo.reserveAssistantSsh(dangling, missing))
    }

    @Test
    fun deletingAnAssistantRemovesOnlyItsDeviceGrantsAndStaleDraftCannotRegrant() = runTest {
        val owner = repo.ensureAssistant()
        val other = repo.createAssistant("另一位助手")
        val config = SshEnvironmentConfig(id = "shared", name = "Home", host = "home.invalid", username = "user",
            assistantHostKey = "SHA256:${"A".repeat(43)}", assistantIds = setOf(owner, other))
        assertTrue(repo.saveSshEnvironment(config, null))
        val before = repo.observeSshEnvironments().first().single()
        repo.deleteConversation(owner)
        val remaining = repo.observeSshEnvironments().first().single()
        assertEquals(setOf(other), remaining.assistantIds)
        assertEquals(before.assistantHostKey, remaining.assistantHostKey)
        assertNull(repo.reserveAssistantSsh(remaining, owner))
        assertNull(repo.reserveAssistantSsh(before, other))
        checkNotNull(repo.reserveAssistantSsh(remaining, other))
        repo.releaseAssistantSsh(remaining.id)
        assertTrue(runCatching { repo.saveSshEnvironment(before, before) }.exceptionOrNull() is DalappRepository.SshEditConflict)

        repo.deleteConversation(other)
        val manual = repo.observeSshEnvironments().first().single()
        assertEquals(remaining.copy(assistantIds = emptySet()), manual)
        assertFalse(manual.assistantAllowed)
        assertTrue(manual.hostVerified)
        for (pin in listOf(null, "SHA256:${"B".repeat(43)}")) {
            assertTrue(runCatching { repo.saveSshEnvironment(manual.copy(assistantHostKey = pin), manual) }
                .exceptionOrNull() is com.henry.dalapp.env.SshHostChanged)
        }
    }

    @Test
    fun noSecretBackupCannotReuseCredentialsAtChangedDestinations() = runTest {
        val profile = ProviderProfile(id = "provider", name = "Test provider", baseUrl = "https://old.example.invalid")
        val mcp = McpServerConfig(id = "mcp", name = "MCP", url = "https://old.example.invalid/mcp")
        val ssh = SshEnvironmentConfig(id = "ssh", name = "SSH", host = "ssh.example.invalid", username = "old-account")
        val settings = AppSettings(
            webSearch = WebSearchConfig(provider = WebSearchProvider.TAVILY, endpointOverride = "https://old.example.invalid/search"),
            imageGen = ImageGenConfig(provider = ImageGenProvider.OPENAI, baseUrl = "https://old.example.invalid"),
        )
        val seed = "fixture-only"
        val currentBase = "https://current.example.invalid"
        val currentMcp = mcp.copy(url = "$currentBase/mcp")
        val currentSsh = ssh.copy(username = "current-account")
        val encryptedHeaders = "fixture:$seed"
        val dao = db.services.providerProfileDao()
        dao.upsertProfile(ProviderProfileEntity("provider", "Provider", profile.provider.name,
            currentBase, seed, "BEARER", 1))
        db.services.mcpServerDao().upsert(currentMcp.toEntity().copy(encryptedHeadersJson = encryptedHeaders))
        db.services.sshEnvironmentDao().upsert(currentSsh.toEntity()
            .copy(encryptedPassword = seed, encryptedPrivateKeyPem = seed, encryptedPassphrase = seed))

        // Check ciphertext, not plaintext: the scope uses the real Android Keystore outside this test fixture.
        val noSecrets = repo.snapshotForBackup(false)
        assertEquals("", noSecrets.profiles.single().apiKey)
        assertTrue(noSecrets.mcpServers.single().headers.isEmpty())
        assertEquals("", noSecrets.sshEnvironments.single().password)
        repo.restoreFromBackup(noSecrets)
        assertEquals(seed, dao.findProfileById(profile.id)?.apiKey)
        assertEquals(encryptedHeaders, db.services.mcpServerDao().findById(mcp.id)?.encryptedHeadersJson)
        assertEquals(seed, db.services.sshEnvironmentDao().findById(ssh.id)?.encryptedPassword)

        repo.restoreFromBackup(DalappBackupPayload(profiles = listOf(profile), mcpServers = listOf(mcp),
            sshEnvironments = listOf(ssh), settings = settings))

        val restoredProfile = checkNotNull(db.services.providerProfileDao().findProfileById("provider"))
        assertEquals(profile.baseUrl, restoredProfile.baseUrl)
        assertEquals("", restoredProfile.apiKey)
        val restoredMcp = checkNotNull(db.services.mcpServerDao().findById(mcp.id)).toDomain()
        assertEquals(mcp.url, restoredMcp.url)
        assertEquals(emptyMap<String, String>(), restoredMcp.headers)
        val restoredSsh = checkNotNull(db.services.sshEnvironmentDao().findById(ssh.id)).toDomain()
        assertEquals(ssh.username, restoredSsh.username)
        assertEquals(listOf("", "", ""), listOf(restoredSsh.password, restoredSsh.privateKeyPem, restoredSsh.passphrase))
    }

    @Test
    fun restoreReplacesTheWholeModelListAndKeepsUnrelatedServices() = runTest {
        val first = ProviderModel(id = "z", modelId = "z-model", supportsVision = false, temperature = 0.2)
        val second = ProviderModel(id = "a", modelId = "a-model", supportsTools = false)
        val service = ProviderProfile(id = "service", name = "Models", provider = ProviderType.ANTHROPIC,
            baseUrl = "https://models.example.invalid", modelListAuth = ModelListAuth.NATIVE,
            models = listOf(first, second), updatedAt = 3)
        val empty = ProviderProfile(id = "empty", name = "No models", updatedAt = 2)
        repo.restoreFromBackup(DalappBackupPayload(profiles = listOf(service, empty)))
        val archive = ByteArrayOutputStream().also { repo.backupManager.export(it, false) }.toByteArray()

        val extraModel = ProviderModel(id = "extra", modelId = "local-only-model")
        repo.saveProviderProfile(service.copy(models = listOf(extraModel, second, first)))
        repo.saveProviderProfile(empty.copy(models = listOf(extraModel.copy(id = "another-extra"))))
        val other = ProviderProfile(id = "local-only", name = "Local service")
        repo.saveProviderProfile(other)
        repo.backupManager.import(archive.inputStream()) {}

        val restored = repo.getProviderProfiles().associateBy { it.id }
        assertEquals(setOf(service.id, empty.id, other.id), restored.keys)
        assertEquals(service, restored[service.id])
        assertEquals(empty, restored[empty.id])
    }

    @Test
    fun restoreCannotMoveAModelOutOfItsLocalService() = runTest {
        val model = ProviderModel(id = "owned-model", modelId = "model")
        val owner = ProviderProfile(id = "original", name = "Original", models = listOf(model))
        repo.saveProviderProfile(owner)
        val before = repo.getProviderProfiles()
        val incoming = owner.copy(id = "incoming", name = "Incoming")

        val failure = runCatching { repo.restoreFromBackup(DalappBackupPayload(profiles = listOf(incoming))) }.exceptionOrNull()

        assertTrue(failure is BackupFormatException)
        assertEquals(before, repo.getProviderProfiles())
    }

    @Test
    fun restoreRejectsMessageAndReplyVersionIdsOwnedByOtherAssistantsOrTaskLogs() = runTest {
        val owner = repo.ensureAssistant()
        val other = repo.createAssistant("Local owner")
        val question = AgentMessage(id = "other-question", role = MessageRole.USER, content = "Other assistant")
        val archived = AgentMessage(id = "archived-answer", role = MessageRole.ASSISTANT, content = "Earlier answer")
        assertTrue(repo.appendMessage(other, question))
        val version = ReplyVersion("other-version", listOf(archived), interrupted = false)
        db.main.replyVersionDao().insert(ReplyVersionRow(version.id, question.id, ReplyVersionRow.SUPERSEDED))
        db.main.replyVersionDao().insertMessages(listOf(archived.versionRow(version.id, 0)))
        val journalId = "task-journal"
        val taskMessage = question.copy(id = "task-message", content = "Task result")
        db.main.conversationDao().startConversation(ConversationEntity(journalId, "Task journal",
            journalHomeKey = repo.memoryFor(other).scope), listOf(taskMessage.toEntity(journalId, 0)))
        val item = repo.snapshotForBackup(false).conversations.single { it.id == owner }
        val ownQuestion = question.copy(id = "own-question")

        for (incoming in listOf(
            item.copy(id = journalId),
            item.copy(messages = listOf(taskMessage)),
            item.copy(messages = listOf(archived)),
            item.copy(messages = listOf(ownQuestion), replyVersions = mapOf(ownQuestion.id to
                listOf(version.copy(messages = listOf(archived.copy(id = "new-answer")))))),
        )) {
            assertTrue(runCatching { repo.restoreFromBackup(DalappBackupPayload(conversations = listOf(incoming))) }
                .exceptionOrNull() is BackupFormatException)
        }
        assertEquals(listOf(taskMessage), repo.getMessages(journalId))
        assertEquals(listOf(question), repo.getMessages(other))
        assertEquals(listOf(archived), db.main.replyVersionDao().messages(version.id).map { it.decode() })
        assertTrue(repo.getMessages(owner).isEmpty())
    }

    @Test
    fun attachmentsDeduplicateByContentAndReimportNeverOverwritesUnrelatedFiles() = runTest {
        val owner = repo.ensureAssistant()
        val first = repo.attachmentStore.fileFor("one.txt").apply { writeText("same") }
        val second = repo.attachmentStore.fileFor("two.txt").apply { writeText("same") }
        val input = AgentMessage(id = "files", role = MessageRole.USER, content = "import",
            attachments = listOf(first, second).map { MessageAttachment(name = it.name, mimeType = "text/plain", localPath = it.path) })
        assertTrue(repo.appendMessage(owner, input))
        val snapshot = repo.snapshotForBackup(false)
        val archivedFiles = snapshot.conversations.single().messages.single().attachments
        assertEquals(1, snapshot.attachments.size)
        assertEquals(listOf(snapshot.attachments.keys.single(), snapshot.attachments.keys.single()), archivedFiles.map { it.localPath })
        val incoming = snapshot.copy(attachments = mapOf("one.txt" to "same".encodeToByteArray(), "two.txt" to "same".encodeToByteArray()),
            conversations = listOf(snapshot.conversations.single().copy(messages =
                listOf(input.copy(attachments = input.attachments.map { it.copy(localPath = it.name) })))))
        first.writeText("unrelated contents")

        repo.restoreFromBackup(incoming)
        val restored = repo.getMessages(owner).single().attachments
        val filesAfterOneImport = repo.attachmentStore.root.list().orEmpty().toSet()
        repo.restoreFromBackup(incoming)

        assertEquals(1, restored.map { it.localPath }.toSet().size)
        assertEquals("same", File(restored.first().localPath).readText())
        assertEquals("unrelated contents", first.readText())
        assertEquals(restored, repo.getMessages(owner).single().attachments)
        assertEquals(filesAfterOneImport, repo.attachmentStore.root.list().orEmpty().toSet())
    }

    @Test
    fun roomFailureAfterFileAndSettingsWritesRollsBackNewAttachmentsAndMemory() = runTest {
        val owner = repo.ensureAssistant()
        val memory = repo.memoryFor(owner)
        assertTrue(memory.saveIfCurrent("note.md", "local memory", null))
        val local = AgentMessage(id = "keep", role = MessageRole.USER, content = "local history")
        assertTrue(repo.appendMessage(owner, local))
        val profile = ProviderProfile(id = "keep", name = "Local", models = listOf(ProviderModel(id = "m", modelId = "existing")))
        repo.saveProviderProfile(profile)
        val providers = db.services.providerProfileDao()
        val saved = providers.getProfiles().single().copy(apiKey = "fixture:key")
        providers.upsertProfile(saved)
        val device = SshEnvironmentConfig(id = "device", name = "Original", host = "local.invalid", username = "u",
            assistantHostKey = "SHA256:${"A".repeat(43)}", assistantIds = setOf(owner)).toEntity().copy(encryptedPassword = "fixture:password")
        db.services.sshEnvironmentDao().upsert(device)
        val snapshot = repo.snapshotForBackup(false)
        val attachment = MessageAttachment(name = "backup.txt", mimeType = "text/plain", localPath = "backup.txt")
        val incoming = local.copy(id = "reject-restore", attachments = listOf(attachment))
        val before = repo.preferences.current()
        val filesBefore = repo.attachmentStore.root.list().orEmpty().toSet()
        // Fail in the Room commit path, after the repository has applied the file writes and settings.
        db.main.openHelper.writableDatabase.execSQL("""CREATE TRIGGER backup_test_reject BEFORE INSERT ON messages
            WHEN NEW.id = 'reject-restore' BEGIN SELECT RAISE(ABORT, 'fixture'); END""")

        val failure = runCatching { repo.restoreFromBackup(snapshot.copy(
            conversations = listOf(snapshot.conversations.single().copy(messages = listOf(incoming))),
            profiles = listOf(profile.copy(baseUrl = "https://new.invalid", models = emptyList())),
            mcpServers = listOf(McpServerConfig(id = "new", name = "New", url = "https://new.invalid/mcp")),
            sshEnvironments = listOf(snapshot.sshEnvironments.single().copy(host = "changed.invalid")),
            attachments = mapOf(attachment.localPath to "backup attachment".encodeToByteArray()),
            assistantMemories = mapOf(owner to mapOf("note.md" to "backup memory")),
            settings = before.copy(sendOnEnter = !before.sendOnEnter),
        )) }.exceptionOrNull()

        assertTrue(failure != null && failure !is RestoreIncompleteException)
        assertEquals(saved, providers.getProfiles().single())
        assertEquals("m", providers.getModels().single().id)
        assertTrue(db.services.mcpServerDao().getAll().isEmpty())
        assertEquals(device, db.services.sshEnvironmentDao().getAll().single())
        assertEquals(listOf(local), repo.getMessages(owner))
        assertEquals("local memory", memory.readMemory("note.md"))
        assertEquals(before, repo.preferences.current())
        assertEquals(filesBefore, repo.attachmentStore.root.list().orEmpty().toSet())
    }

    @Test
    fun settingsKeepCredentialsOnlyForUnchangedDestinations() {
        val current = AppSettings(
            webSearch = WebSearchConfig(provider = WebSearchProvider.TAVILY, apiKey = "web-fixture"),
            imageGen = ImageGenConfig(provider = ImageGenProvider.OPENAI, apiKey = "image-fixture"),
        )
        val archived = current.copy(
            webSearch = current.webSearch.copy(apiKey = "", endpointOverride = "https://another.example.invalid/search"),
            imageGen = current.imageGen.copy(apiKey = "", size = "different"),
        )
        val restored = repo.mergeRestoredSettings(current, DalappBackupPayload(settings = archived))
        assertEquals("", restored.webSearch.apiKey)
        assertEquals(current.imageGen.apiKey, restored.imageGen.apiKey)
    }

    @Test
    fun perProviderProfilesPersistAcrossSwitchesAndStripAllSecretsInSecretlessBackups() = runTest {
        val configuredWeb = WebSearchConfig(WebSearchProvider.TAVILY, "tavily-key", "https://tavily.invalid", 2)
            .selectProvider(WebSearchProvider.EXA)
            .updateProfile(WebSearchProvider.EXA) { it.copy(apiKey = "exa-key", endpointOverride = "https://exa.invalid", maxResults = 8) }
        val configuredImage = ImageGenConfig(provider = ImageGenProvider.GEMINI,
            baseUrl = "https://gem.invalid", apiKey = "gem-key", model = "gem-custom", size = "2K")
            .selectProvider(ImageGenProvider.OPENAI)
            .updateProfile(ImageGenProvider.OPENAI) { it.copy(baseUrl = "https://oai.invalid", apiKey = "oai-key") }

        repo.preferences.update { it.copy(webSearch = configuredWeb, imageGen = configuredImage) }
        val reloaded = repo.preferences.current()
        assertEquals("exa-key", reloaded.webSearch.apiKey)
        assertEquals("tavily-key", reloaded.webSearch.selectProvider(WebSearchProvider.TAVILY).apiKey)
        assertEquals("https://tavily.invalid", reloaded.webSearch.selectProvider(WebSearchProvider.TAVILY).endpointOverride)
        assertEquals("oai-key", reloaded.imageGen.apiKey)
        assertEquals("gem-key", reloaded.imageGen.selectProvider(ImageGenProvider.GEMINI).apiKey)
        assertEquals("gem-custom", reloaded.imageGen.selectProvider(ImageGenProvider.GEMINI).model)

        assertEquals(8, reloaded.webSearch.maxResults)
        assertEquals(2, reloaded.webSearch.selectProvider(WebSearchProvider.TAVILY).maxResults)
        val bytes = ByteArrayOutputStream()
        DalappBackupCodec.write(DalappBackupPayload(settings = reloaded, includeSecrets = false), bytes)
        val backup = DalappBackupCodec.read(bytes.toByteArray().inputStream())
        val stripped = backup.settings
        assertEquals("", stripped.webSearch.apiKey)
        assertTrue(stripped.webSearch.profiles.values.all { it.apiKey.isEmpty() })
        assertEquals("", stripped.imageGen.apiKey)
        assertTrue(stripped.imageGen.profiles.values.all { it.apiKey.isEmpty() })

        val merged = repo.mergeRestoredSettings(reloaded, backup)
        assertEquals(2, merged.webSearch.selectProvider(WebSearchProvider.TAVILY).maxResults)
        assertEquals("exa-key", merged.webSearch.apiKey)
        assertEquals("tavily-key", merged.webSearch.selectProvider(WebSearchProvider.TAVILY).apiKey)
        assertEquals("oai-key", merged.imageGen.apiKey)
        assertEquals("gem-key", merged.imageGen.selectProvider(ImageGenProvider.GEMINI).apiKey)
    }

    @Test
    fun unrelatedUpdatesNeverEncryptEmptyMapsAndUnreadableProfilesCannotBeOverwritten() = runTest {
        val noKeys = AppPreferencesStore(store, ProviderPreferences(
            encrypt = { throw AssertionError("Unchanged profiles must not be encrypted") },
            decrypt = { "" },
        ))
        noKeys.update { it.copy(imageGen = it.imageGen.copy(mainModel = "main-fixture")) }
        assertEquals("main-fixture", noKeys.current().imageGen.mainModel)
        val web = WebSearchConfig(WebSearchProvider.EXA, "original-key", maxResults = 8)
            .selectProvider(WebSearchProvider.TAVILY)
        val image = ImageGenConfig(provider = ImageGenProvider.GEMINI, apiKey = "original-image-key")
        repo.preferences.update { it.copy(webSearch = web, imageGen = image) }
        val before = store.data.first().asMap()
        assertFalse(before.values.any { it.toString().contains("original-") })
        val locked = noKeys.settings.first()
        assertTrue(locked.webSearchUnavailable && locked.imageGenUnavailable)
        assertTrue(runCatching { noKeys.current() }.exceptionOrNull() is ProviderSettingsUnavailable)
        noKeys.update { it.copy(sendOnEnter = true) }
        assertTrue(runCatching {
            noKeys.update { it.copy(webSearch = it.webSearch.selectProvider(WebSearchProvider.EXA)) }
        }.exceptionOrNull() is ProviderSettingsUnavailable)
        val broken = AppPreferencesStore(store, ProviderPreferences(::seal) { "{bad" })
        assertTrue(runCatching {
            broken.update { it.copy(imageGen = it.imageGen.selectProvider(ImageGenProvider.OPENAI)) }
        }.exceptionOrNull() is ProviderSettingsUnavailable)
        val restored = repo.preferences.current()
        assertTrue(restored.sendOnEnter)
        assertEquals("original-key", restored.webSearch.selectProvider(WebSearchProvider.EXA).apiKey)
        assertEquals("original-image-key", restored.imageGen.apiKey)
    }

    @Test
    fun unreadableSearchDoesNotBlockImageEditsAndCanBeRetriedWithoutChangingPreferences() = runTest {
        val search = WebSearchConfig(WebSearchProvider.EXA, "stored-key")
        repo.preferences.update { it.copy(webSearch = search) }
        val profileKey = stringPreferencesKey("web_search_profiles")
        val ciphertext = checkNotNull(store.data.first()[profileKey])
        var locked = true
        val prefs = AppPreferencesStore(store, ProviderPreferences(::seal) { raw ->
            if (locked && raw == ciphertext) "" else open(raw)
        })
        prefs.update { it.copy(imageGen = it.imageGen.selectProvider(ImageGenProvider.OPENAI)) }
        val recovered = prefs.settings.first { snapshot ->
            if (locked) {
                assertTrue(snapshot.webSearchUnavailable)
                assertEquals(ImageGenProvider.OPENAI, snapshot.imageGen.provider)
                locked = false
                prefs.retryProviderSettings()
                false
            } else true
        }
        assertEquals(search.apiKey, recovered.webSearch.apiKey)
        assertEquals(ciphertext, store.data.first()[profileKey])
    }

    @Test
    fun validBackupCannotReplaceADirectoryOfLocalMemoriesWithAFile() = runTest {
        assertRejectedMemoryRestoreLeavesLocalStateUnchanged("topic.md" to "backup-topicword")
    }

    @Test
    fun validBackupCannotRestoreTwoEntriesToTheSameMarkdownPath() = runTest {
        assertRejectedMemoryRestoreLeavesLocalStateUnchanged("note.md" to "secondtopicword")
    }

    @Test
    fun validBackupCannotUseOneDestinationAsBothFileAndDirectory() = runTest {
        assertRejectedMemoryRestoreLeavesLocalStateUnchanged("note.md/child.md" to "nestedtopicword")
    }

    private suspend fun assertRejectedMemoryRestoreLeavesLocalStateUnchanged(conflict: Pair<String, String>) {
        val owner = repo.ensureAssistant()
        val memory = repo.memoryFor(owner)
        val local = mapOf("note.md" to "localnoteword", "topic.md/child.md" to "localchildword")
        for ((path, text) in local) assertTrue(memory.saveIfCurrent(path, text, null))
        val before = repo.observeMemories(owner).first()
        val pathsBefore = memoryPaths()
        val settingsBefore = repo.preferences.current()
        val backup = repo.snapshotForBackup(includeSecrets = false)
        val bytes = ByteArrayOutputStream()
        DalappBackupCodec.write(
            backup.copy(
                assistantMemories = mapOf(owner to linkedMapOf("new/fresh.md" to "newnoteword", "note" to "firsttopicword", conflict)),
                settings = settingsBefore.copy(sendOnEnter = !settingsBefore.sendOnEnter),
            ),
            bytes,
        )
        val payload = DalappBackupCodec.read(bytes.toByteArray().inputStream())

        assertTrue(runCatching { repo.restoreFromBackup(payload) }.exceptionOrNull() is IOException)
        assertEquals(pathsBefore, memoryPaths())
        assertEquals(local, repo.snapshotForBackup(includeSecrets = false).assistantMemories.getValue(owner))
        assertEquals(settingsBefore, repo.preferences.current())
        assertEquals(before, repo.observeMemories(owner).first())
        val dao = db.main.memoryDao()
        for ((path, word) in local) {
            assertEquals(listOf(path), dao.searchFts("\"$word\"", memory.scope).map { it.path })
            assertEquals(listOf(path), dao.searchLike(word, memory.scope).map { it.path })
        }
        assertTrue(dao.searchFts("\"firsttopicword\"", memory.scope).isEmpty())
        assertTrue(dao.searchLike("newnoteword", memory.scope).isEmpty())
    }

    private fun memoryPaths(): Set<String> = memoryRoot.walkTopDown()
        .drop(1).map { it.relativeTo(memoryRoot).invariantSeparatorsPath }.toSet()

    @Test
    fun replacingHistoryKeepsDraftAndDropsReadingMarkForRemovedMessage() = runTest {
        val owner = repo.ensureAssistant()
        val old = AgentMessage(id = "old-message", role = MessageRole.USER, content = "before restore")
        repo.saveQuestion(owner, old, "model")
        repo.completeRun(owner)
        val backup = repo.snapshotForBackup(includeSecrets = false)
        val file = repo.attachmentStore.fileFor("draft.txt").apply { writeText("unsent") }
        val draft = LocalDraft(owner, "next question", listOf(
            MessageAttachment(name = file.name, mimeType = "text/plain", localPath = file.path),
        ))
        repo.saveDraft(draft)
        repo.saveReadingMark(ReadingMark(owner, old.id, 0, 42, false, null, 0))
        val replacement = backup.conversations.single().copy(title = "Restored",
            messages = listOf(old.copy(id = "archived-message", content = "older transcript")))

        repo.restoreFromBackup(backup.copy(conversations = listOf(replacement)))

        assertEquals(replacement.messages, repo.getMessages(replacement.id))
        assertEquals(listOf(draft), repo.loadDrafts())
        assertEquals("unsent", file.readText())
        assertEquals(emptyList<ReadingMark>(), repo.loadReadingMarks())
    }
}
