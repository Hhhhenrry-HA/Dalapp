package com.henry.dalapp.storage

import android.content.Context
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
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupRestoreTest {
    private lateinit var db: DalappDatabase
    private lateinit var repo: DalappRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = context.cacheDir
        db = Room.inMemoryDatabaseBuilder(context, DalappDatabase::class.java).build()
        repo = DalappRepository(db, MarkdownMemoryRepository(root.resolve("memory"), db.memoryDao()),
            MarkdownSkillRepository(root.resolve("skills")), AppPreferencesStore(context),
            AttachmentStore(root.resolve("attachments")))
    }

    @After
    fun tearDown() = db.close()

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
