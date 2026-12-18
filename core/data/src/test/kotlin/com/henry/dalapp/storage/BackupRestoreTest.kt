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
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.agent.WebSearchProvider
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.session.GenerationState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
        val chat = checkNotNull(generation.tryAcquireChatOperation())
        assertNull(generation.tryAcquireBackupRestore())
        chat()
        val restore = checkNotNull(generation.tryAcquireBackupRestore())
        chat()
        assertNull(generation.tryAcquireChatOperation())
        restore()
        checkNotNull(generation.tryAcquireChatOperation())()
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
