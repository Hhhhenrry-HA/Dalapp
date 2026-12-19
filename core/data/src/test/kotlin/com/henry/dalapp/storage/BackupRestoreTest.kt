package com.henry.dalapp.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.MarkdownSkillRepository
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.MemoryDescription
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.agent.WebSearchProvider
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.LocalShellPort
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.env.WorkspaceEndpoint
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
    private lateinit var db: DalappDatabase
    private lateinit var repo: DalappRepository
    private lateinit var memoryRoot: File
    private lateinit var store: DataStore<Preferences>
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
        db = Room.inMemoryDatabaseBuilder(context, DalappDatabase::class.java).build()
        memoryRoot = root.resolve("memory-${UUID.randomUUID()}")
        repo = DalappRepository(db, MarkdownMemoryRepository(memoryRoot, db.memoryDao()),
            MarkdownSkillRepository(root.resolve("skills")), preferences,
            AttachmentStore(root.resolve("attachments")))
    }

    @After
    fun tearDown() {
        preferenceScope.cancel()
        db.close()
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
    fun residentProfileSavesCompareAgainstLegacyValuesAndPreserveOtherPreferences() = runTest {
        val unrelated = stringPreferencesKey("unrelated_fixture")
        store.edit {
            it[stringPreferencesKey("assistant_name")] = "旧助手"
            it[stringPreferencesKey("persona_prompt")] = "  保留风格\n"
            it[unrelated] = "unchanged"
        }
        val preferences = repo.preferences
        val legacy = ResidentProfile(name = "旧助手", soul = "  保留风格\n")
        assertEquals(legacy, preferences.current().residentProfile)
        val owner = repo.ensureAssistant()
        assertEquals(legacy, repo.profileFor(owner))
        val candidates = listOf(legacy.copy(user = "更新后的用户资料"), legacy.copy(identity = "更新后的助手身份"))

        val accepted = candidates.map { candidate -> async { repo.replaceProfile(owner, legacy, candidate) } }.awaitAll()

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
        backupManager.import(archive.toByteArray().inputStream())

        assertEquals(profile, repo.profileFor(owner))
        assertEquals(note, memory.readMemory("user.md"))
        assertEquals(note, repo.observeMemories(owner).first().single().body)
        assertEquals(directory, memory.directory().listing)
    }

    @Test
    fun v7SshProfilesSurviveUpgradeWithoutGrantingDeviceAccess() {
        // The v7 table as created by migration 1→2; no later migration touched it until 7→8.
        val sql = db.openHelper.writableDatabase
        sql.execSQL("DROP TABLE ssh_environments")
        sql.execSQL("""CREATE TABLE ssh_environments (
            id TEXT NOT NULL, name TEXT NOT NULL, host TEXT NOT NULL, port INTEGER NOT NULL,
            username TEXT NOT NULL, authType TEXT NOT NULL, encryptedPassword TEXT NOT NULL,
            encryptedPrivateKeyPem TEXT NOT NULL, encryptedPassphrase TEXT NOT NULL, remoteRootDir TEXT NOT NULL,
            updatedAt INTEGER NOT NULL, PRIMARY KEY(id))""")
        sql.execSQL("""INSERT INTO ssh_environments VALUES
            ('home','Home','home.invalid',2222,'user','PASSWORD','existing','','','/data',42)""")
        DalappDatabase.sshApprovalMigration.migrate(sql)
        sql.query("SELECT id, port, encryptedPassword, remoteRootDir, assistantHostKey FROM ssh_environments").use { rows ->
            assertTrue(rows.moveToFirst())
            assertEquals("home", rows.getString(0))
            assertEquals(2222, rows.getInt(1))
            assertEquals("existing", rows.getString(2))
            assertEquals("/data", rows.getString(3))
            assertTrue(rows.isNull(4))
        }
    }

    @Test
    fun manualOnlySelectionHasNoImplicitTargetAndEstimatesDoNotReserveSsh() = runTest {
        val manual = SshEnvironmentConfig(id = "manual", name = "Private", host = "hidden.invalid", username = "user")
        val allowed = manual.copy(id = "home", name = "Home", assistantHostKey = "SHA256:fixture")
        db.sshEnvironmentDao().upsert(allowed.toEntity())
        val phone = WorkspaceEndpoint(LocalDirectoryWorkspace(memoryRoot), LocalShellPort(memoryRoot))
        for (selected in listOf(manual.id, "missing")) {
            AssistantWorkspaces(repo, phone, selected, listOf(allowed, manual)).use { turn ->
                assertFalse(turn.selectedStatus.ready)
                val catalog = Json.parseToJsonElement(turn.tools.description).jsonObject
                assertEquals(JsonNull, catalog["defaultWorkspace"])
                assertEquals(listOf(JsonPrimitive("local"), JsonPrimitive("home")),
                    catalog.getValue("workspaces").jsonArray.map { it.jsonObject["workspace"] })
                assertFalse(turn.tools.description.contains(manual.host))
                assertFalse(turn.tools.description.contains(checkNotNull(allowed.assistantHostKey)))
                val read = turn.tools.createTools().single { it.definition.name == ToolNames.READ }
                checkNotNull(repo.reserveAssistantSsh(allowed))
                repo.releaseAssistantSsh(allowed.id)
                assertTrue(read.prepare(Json.parseToJsonElement("""{"path":"file"}""").jsonObject).failure != null)
                // Preparation reserves the SSH profile, but a read does not touch the network until invoked.
                val pending = read.prepare(Json.parseToJsonElement("""{"workspace":"home","path":"file"}""").jsonObject)
                assertNull(pending.failure)
                assertFalse(repo.deleteSshEnvironment(allowed.id))
            }
            checkNotNull(repo.reserveAssistantSsh(allowed))
            repo.releaseAssistantSsh(allowed.id)
        }
    }

    @Test
    fun aTurnChecksCurrentConsentAndProtectsOnlyTheDeviceInUse() = runTest {
        val manual = SshEnvironmentConfig(id = "one", name = "Home", host = "one.invalid", username = "user")
        db.sshEnvironmentDao().upsert(manual.toEntity())
        assertNull(repo.reserveAssistantSsh(manual))
        val allowed = manual.copy(assistantHostKey = "SHA256:fixture")
        assertTrue(repo.saveSshEnvironment(allowed, manual))
        val original = repo.observeSshEnvironments().first().single()
        assertTrue(original.assistantAllowed)
        assertNull(repo.reserveAssistantSsh(original.copy(host = "elsewhere.invalid")))
        val first = checkNotNull(repo.reserveAssistantSsh(original))
        val second = checkNotNull(repo.reserveAssistantSsh(original))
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
        assertNull(checkNotNull(db.sshEnvironmentDao().findById(original.id)).assistantHostKey)
        assertNull(repo.reserveAssistantSsh(original))
        val stale = runCatching { repo.saveSshEnvironment(original.copy(name = "stale"), original) }
        assertTrue(stale.exceptionOrNull() is DalappRepository.SshEditConflict)
        assertTrue(repo.deleteSshEnvironment(original.id))
        assertNull(repo.reserveAssistantSsh(original))
    }

    @Test
    fun noSecretBackupCannotReuseCredentialsAtChangedDestinations() = runTest {
        val preset = ModelPreset(id = "model", name = "Test model", providerProfileId = "provider", baseUrl = "https://old.example.invalid")
        val mcp = McpServerConfig(id = "mcp", name = "MCP", url = "https://old.example.invalid/mcp")
        val ssh = SshEnvironmentConfig(id = "ssh", name = "SSH", host = "ssh.example.invalid", username = "old-account")
        val settings = AppSettings(
            webSearch = WebSearchConfig(provider = WebSearchProvider.TAVILY, endpointOverride = "https://old.example.invalid/search"),
            imageGen = ImageGenConfig(provider = ImageGenProvider.OPENAI, baseUrl = "https://old.example.invalid"),
        )
        val seed = "fixture-only"
        db.providerProfileDao().upsertProfile(ProviderProfileEntity("provider", "Provider", preset.provider.name,
            "https://current.example.invalid", seed, "BEARER", 1))
        db.mcpServerDao().upsert(mcp.copy(url = "https://current.example.invalid/mcp").toEntity()
            .copy(encryptedHeadersJson = "{\"Authorization\":\"$seed\"}"))
        db.sshEnvironmentDao().upsert(ssh.copy(username = "current-account").toEntity()
            .copy(encryptedPassword = seed, encryptedPrivateKeyPem = seed, encryptedPassphrase = seed))

        repo.restoreFromBackup(DalappBackupPayload(presets = listOf(preset), mcpServers = listOf(mcp),
            sshEnvironments = listOf(ssh), settings = settings))

        val restoredProfile = checkNotNull(db.providerProfileDao().findProfileById("provider"))
        assertEquals(preset.baseUrl, restoredProfile.baseUrl)
        assertEquals("", restoredProfile.apiKey)
        val restoredMcp = checkNotNull(db.mcpServerDao().findById(mcp.id)).toDomain()
        assertEquals(mcp.url, restoredMcp.url)
        assertEquals(emptyMap<String, String>(), restoredMcp.headers)
        val restoredSsh = checkNotNull(db.sshEnvironmentDao().findById(ssh.id)).toDomain()
        assertEquals(ssh.username, restoredSsh.username)
        assertEquals(listOf("", "", ""), listOf(restoredSsh.password, restoredSsh.privateKeyPem, restoredSsh.passphrase))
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
        noKeys.update { it.copy(assistantName = "before", imageGen = it.imageGen.copy(quality = "medium")) }
        assertEquals("medium", noKeys.current().imageGen.quality)
        val web = WebSearchConfig(WebSearchProvider.EXA, "original-key", maxResults = 8)
            .selectProvider(WebSearchProvider.TAVILY)
        val image = ImageGenConfig(provider = ImageGenProvider.GEMINI, apiKey = "original-image-key")
        repo.preferences.update { it.copy(webSearch = web, imageGen = image) }
        val before = store.data.first().asMap()
        assertFalse(before.values.any { it.toString().contains("original-") })
        val locked = noKeys.settings.first()
        assertTrue(locked.webSearchUnavailable && locked.imageGenUnavailable)
        assertTrue(runCatching { noKeys.current() }.exceptionOrNull() is ProviderSettingsUnavailable)
        noKeys.update { it.copy(assistantName = "after") }
        assertTrue(runCatching {
            noKeys.update { it.copy(webSearch = it.webSearch.selectProvider(WebSearchProvider.EXA)) }
        }.exceptionOrNull() is ProviderSettingsUnavailable)
        val broken = AppPreferencesStore(store, ProviderPreferences(::seal) { "{bad" })
        assertTrue(runCatching {
            broken.update { it.copy(imageGen = it.imageGen.selectProvider(ImageGenProvider.OPENAI)) }
        }.exceptionOrNull() is ProviderSettingsUnavailable)
        val restored = repo.preferences.current()
        assertEquals("after", restored.assistantName)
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
    fun singleProviderPreferencesMoveToTheirOwnProfilesOnFirstSwitch() = runTest {
        val webKey = stringPreferencesKey("web_search_api_key_enc")
        val imageKey = stringPreferencesKey("image_gen_api_key_enc")
        val count = intPreferencesKey("web_search_max_results")
        store.edit {
            it[stringPreferencesKey("web_search_provider")] = "TAVILY"
            it[webKey] = seal("legacy-search")
            it[count] = 3
            it[stringPreferencesKey("image_gen_provider")] = "GEMINI"
            it[imageKey] = seal("legacy-image")
            it[stringPreferencesKey("image_gen_model")] = "custom-model"
        }
        repo.preferences.update { it.copy(
            webSearch = it.webSearch.selectProvider(WebSearchProvider.EXA),
            imageGen = it.imageGen.selectProvider(ImageGenProvider.NONE),
        ) }
        val saved = repo.preferences.current()
        assertEquals("", saved.webSearch.apiKey)
        assertEquals(WebSearchConfig().maxResults, saved.webSearch.maxResults)
        assertEquals("", saved.imageGen.apiKey)
        val original = saved.webSearch.selectProvider(WebSearchProvider.TAVILY)
        assertEquals("legacy-search", original.apiKey)
        assertEquals(3, original.maxResults)
        val gemini = saved.imageGen.selectProvider(ImageGenProvider.GEMINI)
        assertEquals("legacy-image", gemini.apiKey)
        assertEquals("custom-model", gemini.model)
        val migrated = store.data.first()
        assertNull(migrated[webKey])
        assertNull(migrated[imageKey])
        assertNull(migrated[count])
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
        val local = mapOf("note.md" to "localnoteword", "topic.md/child.md" to "localchildword")
        for ((path, text) in local) assertTrue(repo.memoryRepo.saveIfCurrent(path, text, null))
        val before = repo.observeMemories().first()
        val pathsBefore = memoryPaths()
        val settingsBefore = repo.preferences.current()
        val bytes = ByteArrayOutputStream()
        DalappBackupCodec.write(
            DalappBackupPayload(
                memories = linkedMapOf("new/fresh.md" to "newnoteword", "note" to "firsttopicword", conflict),
                settings = settingsBefore.copy(assistantName = "Restored assistant"),
            ),
            bytes,
        )
        val payload = DalappBackupCodec.read(bytes.toByteArray().inputStream())

        assertTrue(runCatching { repo.restoreFromBackup(payload) }.exceptionOrNull() is IOException)
        assertEquals(pathsBefore, memoryPaths())
        assertEquals(local, repo.snapshotForBackup(includeSecrets = false).memories)
        assertEquals(settingsBefore, repo.preferences.current())
        assertEquals(before, repo.observeMemories().first())
        val dao = db.memoryDao()
        for ((path, word) in local) {
            assertEquals(listOf(path), dao.searchFts("\"$word\"").map { it.path })
            assertEquals(listOf(path), dao.searchLike(word).map { it.path })
        }
        assertTrue(dao.searchFts("\"firsttopicword\"").isEmpty())
        assertTrue(dao.searchLike("newnoteword").isEmpty())
    }

    private fun memoryPaths(): Set<String> = memoryRoot.walkTopDown()
        .drop(1).map { it.relativeTo(memoryRoot).invariantSeparatorsPath }.toSet()

    @Test
    fun replacingHistoryKeepsDraftAndDropsReadingMarkForRemovedMessage() = runTest {
        val old = AgentMessage(id = "old-message", role = MessageRole.USER, content = "before restore")
        db.conversationDao().startConversation(ConversationEntity("conversation", "Old"),
            listOf(old.toEntity("conversation", 0)))
        val file = repo.attachmentStore.fileFor("draft.txt").apply { writeText("unsent") }
        val draft = LocalDraft("conversation", "next question", listOf(
            MessageAttachment(name = file.name, mimeType = "text/plain", localPath = file.path),
        ))
        repo.saveDraft(draft)
        repo.saveReadingMark(ReadingMark("conversation", old.id, 0, 42, false, null, 0))
        val replacement = ConversationBackupItem("conversation", "Restored", reasoningLevel = "AUTO",
            approvalMode = "ASK", createdAt = 1, updatedAt = 1,
            messages = listOf(old.copy(id = "archived-message", content = "older transcript")))

        repo.restoreFromBackup(DalappBackupPayload(conversations = listOf(replacement)))

        assertEquals(replacement.messages, repo.getMessages(replacement.id))
        assertEquals(listOf(draft), repo.loadDrafts())
        assertEquals("unsent", file.readText())
        assertEquals(emptyList<ReadingMark>(), repo.loadReadingMarks())
    }
}
