package com.henry.dalapp.storage

import com.henry.dalapp.model.ThemeMode
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ProviderType
import com.henry.dalapp.agent.ModelListAuth
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.agent.WebSearchProvider
import com.henry.dalapp.env.SshEnvironmentConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** 备份是用户数据唯一的离机副本：保护往返完整性、篡改拒绝与密钥剔除。 */
class BackupCodecTest {

    @Test fun earlierFollowPreferenceCannotDisableFollowingOrRelaxOtherSettingsChecks() {
        val settings = DalappBackupCodec.decodeSettings("""{"autoScroll":false,"fontScale":1.2}""")
        assertEquals(AppSettings(fontScale = 1.2f), settings)
        for (invalid in listOf("""{"autoScroll":42}""", """{"autoScroll":true,"unknown":1}""")) {
            assertTrue(runCatching { DalappBackupCodec.decodeSettings(invalid) }.isFailure)
        }
    }

    private val attachmentBytes = byteArrayOf(1, 2, 3, 4, 5)

    private fun samplePayload(includeSecrets: Boolean) = DalappBackupPayload(
        conversations = listOf(
            ConversationBackupItem(
                id = "c1",
                title = "Trip",
                reasoningLevel = "AUTO",
                approvalMode = "ASK",
                createdAt = 1,
                updatedAt = 2,
                assistant = AssistantBackupProfile(identity = "Travel assistant", soul = "Concise"),
                messages = listOf(
                    AgentMessage(
                        id = "m1",
                        role = MessageRole.USER,
                        content = "hi",
                        attachments = listOf(
                            MessageAttachment(name = "a.png", mimeType = "image/png", localPath = "att_1.png", kind = AttachmentKind.IMAGE),
                        ),
                    ),
                ),
            ),
        ),
        profiles = listOf(
            ProviderProfile(id = "p1", name = "P", provider = ProviderType.ANTHROPIC,
                baseUrl = "https://models.example.invalid", apiKey = "sk-secret", modelListAuth = ModelListAuth.NATIVE,
                models = listOf(ProviderModel(id = "m-z", modelId = "z", supportsVision = false),
                    ProviderModel(id = "m-a", modelId = "a", temperature = 0.3)), updatedAt = 3),
            ProviderProfile(id = "p2", name = "Empty service", updatedAt = 4),
        ),
        mcpServers = listOf(McpServerConfig(id = "s1", name = "M", url = "https://m", headers = mapOf("Authorization" to "Bearer t"))),
        sshEnvironments = listOf(SshEnvironmentConfig(id = "e1", name = "E", host = "h", username = "u", password = "pw")),
        assistantMemories = mapOf("c1" to mapOf("people/me.md" to "# me")),
        assistantHome = AssistantBackupHome(user = "Shared profile"),
        skills = mapOf("demo" to "---\nname: demo\n---\nbody"),
        attachments = mapOf("att_1.png" to attachmentBytes),
        settings = AppSettings(
            themeMode = ThemeMode.DARK,
            webSearch = WebSearchConfig(provider = WebSearchProvider.TAVILY, apiKey = "tvly-secret"),
            imageGen = ImageGenConfig(provider = ImageGenProvider.OPENAI, apiKey = "img-secret"),
        ),
        includeSecrets = includeSecrets,
    )

    private val password = "only a test password"
    private fun encode(payload: DalappBackupPayload): ByteArray =
        ByteArrayOutputStream().also { DalappBackupCodec.write(payload, it, if (payload.includeSecrets) password else "") }.toByteArray()

    @Test
    fun versionQuestionMustBeTheFirstTextOnlyRowWithASeparateIdentity() {
        val payload = samplePayload(false)
        val conversation = payload.conversations.single()
        val question = conversation.messages.single()
        val snapshot = AgentMessage(role = MessageRole.USER, content = "earlier wording")
        val answer = AgentMessage(role = MessageRole.ASSISTANT, content = "answer to earlier wording")
        fun withVersion(rows: List<AgentMessage>, interrupted: Boolean = false): DalappBackupPayload =
            payload.copy(conversations = listOf(conversation.copy(replyVersions =
                mapOf(question.id to listOf(ReplyVersion("revision", rows, interrupted))))))

        DalappBackupCodec.validate(withVersion(listOf(snapshot, answer)))
        // Editing an unanswered question archives its earlier wording, even after successful replacement.
        for (interrupted in listOf(false, true)) {
            val wordingOnly = withVersion(listOf(snapshot), interrupted)
            val restored = DalappBackupCodec.read(ByteArrayInputStream(encode(wordingOnly)))
            assertEquals(wordingOnly.conversations.single().replyVersions, restored.conversations.single().replyVersions)
        }
        for (rows in listOf(listOf(answer, snapshot), listOf(snapshot.copy(id = question.id), answer),
            listOf(snapshot.copy(attachments = question.attachments), answer), listOf(snapshot, snapshot.copy(id = "extra"), answer))) {
            assertTrue(runCatching { DalappBackupCodec.validate(withVersion(rows)) }.exceptionOrNull() is BackupFormatException)
        }
    }

    @Test
    fun importedAttributionMustDescribeOneIncomingPhoneQuestion() {
        val payload = samplePayload(false)
        val recipient = payload.conversations.single()
        val source = com.henry.dalapp.agent.DelegationSource("job", "former", "Former", com.henry.dalapp.agent.DelegationDevice.PHONE)
        val received = AgentMessage(role = MessageRole.USER, content = "Review", delegationSource = source)
        fun withMessages(vararg messages: AgentMessage) = payload.copy(conversations =
            listOf(recipient.copy(messages = recipient.messages + messages)))
        val delegated = withMessages(received)
        DalappBackupCodec.validate(delegated)
        val answer = ReplyVersion("version", listOf(AgentMessage(role = MessageRole.ASSISTANT, content = "Done")), false)
        for (invalid in listOf(
            delegated.copy(conversations = listOf(delegated.conversations.single().copy(
                replyVersions = mapOf(received.id to listOf(answer)),
            ))),
            withMessages(received.copy(role = MessageRole.ASSISTANT)),
            withMessages(received.copy(delegationSource = source.copy(assistantId = recipient.id))),
            withMessages(received.copy(delegationSource = source.copy(device = com.henry.dalapp.agent.DelegationDevice.SERVER))),
            withMessages(received, received.copy(id = "duplicate")),
        )) {
            assertTrue(runCatching { DalappBackupCodec.validate(invalid) }.exceptionOrNull() is BackupFormatException)
        }
    }

    @Test
    fun assistantConsentNeverTravelsWithTheBackup() {
        for (secrets in listOf(true, false)) {
            val payload = samplePayload(secrets)
            val ssh = payload.sshEnvironments.single().copy(
                assistantHostKey = "SHA256:${"A".repeat(43)}", assistantIds = setOf("assistant-a", "assistant-b"),
            )
            val bytes = encode(payload.copy(sshEnvironments = listOf(ssh)))
            val restored = DalappBackupCodec.read(ByteArrayInputStream(bytes), if (secrets) password else "").sshEnvironments.single()
            assertEquals(ssh.copy(assistantHostKey = null, assistantIds = emptySet(), password = if (secrets) ssh.password else ""), restored)
        }
    }

    @Test
    fun roundTripPreservesAllContentIncludingAttachments() {
        val original = samplePayload(includeSecrets = true)
        val decoded = DalappBackupCodec.read(ByteArrayInputStream(encode(original)), if (original.includeSecrets) password else "")
        assertEquals("hi", decoded.conversations.single().messages.single().content)
        assertEquals("a.png", decoded.conversations.single().messages.single().attachments.single().name)
        assertEquals(original.profiles, decoded.profiles)
        assertEquals(AssistantBackupProfile("Travel assistant", "Concise", expression = AssistantBackupExpression()),
            decoded.conversations.single().assistant)
        assertEquals("# me", decoded.assistantMemories.getValue("c1")["people/me.md"])
        assertEquals("Shared profile", decoded.assistantHome.user)
        assertEquals(setOf("demo"), decoded.skills.keys)
        assertArrayEquals(attachmentBytes, decoded.attachments["att_1.png"])
        assertEquals(ThemeMode.DARK, decoded.settings.themeMode)
        assertEquals(WebSearchProvider.TAVILY, decoded.settings.webSearch.provider)
        assertEquals("tvly-secret", decoded.settings.webSearch.apiKey)
        assertTrue(decoded.includeSecrets)
    }

    @Test
    fun ordinaryBackupsCannotLeakCredentialsInEndpointParameters() {
        val sample = samplePayload(false)
        val payload = sample.copy(mcpServers = sample.mcpServers.map { it.copy(url = "https://example.org?access_token=private") })
        assertTrue(runCatching { encode(payload) }.exceptionOrNull() is BackupFormatException)
        val bytes = ByteArrayOutputStream().also { DalappBackupCodec.write(payload, it, password) }.toByteArray()
        val server = DalappBackupCodec.read(bytes.inputStream(), password).mcpServers.single()
        assertEquals(payload.mcpServers.single().url, server.url)
        assertTrue(server.headers.isEmpty())
    }

    @Test
    fun credentialsRequirePasswordAndAuthenticatedContents() {
        val payload = samplePayload(true)
        val output = ByteArrayOutputStream()
        assertTrue(runCatching { DalappBackupCodec.write(payload, output) }.exceptionOrNull() is BackupFormatException)
        assertEquals(0, output.size())
        val bytes = encode(payload)
        for (wrong in listOf("", "another password")) {
            assertTrue(runCatching { DalappBackupCodec.read(bytes.inputStream(), wrong) }.exceptionOrNull() is BackupFormatException)
        }
        val modified = rewrite(bytes) { name, value ->
            assertFalse(value.decodeToString().contains("tvly-secret"))
            if (name == "settings.json") value[0] = (value[0].toInt() xor 1).toByte()
            value
        }
        assertTrue(runCatching { DalappBackupCodec.read(modified.inputStream(), password) }.exceptionOrNull() is BackupFormatException)
    }

    @Test
    fun secretsAreStrippedWhenNotIncluded() {
        val original = samplePayload(includeSecrets = false)
        val decoded = DalappBackupCodec.read(ByteArrayInputStream(encode(original)), if (original.includeSecrets) password else "")
        assertEquals(original.profiles.map { it.copy(apiKey = "") }, decoded.profiles)
        assertTrue(decoded.mcpServers.single().headers.isEmpty())
        assertEquals("", decoded.sshEnvironments.single().password)
        assertEquals("", decoded.settings.webSearch.apiKey)
        assertEquals("", decoded.settings.imageGen.apiKey)
        assertEquals(ImageGenProvider.OPENAI, decoded.settings.imageGen.provider)
        assertEquals(false, decoded.includeSecrets)
    }

    @Test(expected = BackupFormatException::class)
    fun backupCannotReferenceMissingAttachment() {
        encode(samplePayload(false).copy(attachments = emptyMap()))
    }

    @Test(expected = BackupFormatException::class)
    fun backupCannotPlaceTheSameModelInTwoServices() {
        val payload = samplePayload(false)
        val a = payload.profiles.first()
        val b = payload.profiles.last().copy(models = listOf(a.models.first()))
        encode(payload.copy(profiles = listOf(a, b)))
    }

    @Test
    fun rejectsEarlierFormatsEvenWhenTheChecksumsMatch() {
        val current = encode(samplePayload(includeSecrets = false))
        for (format in listOf("dalapp-backup-v2", "dalapp-backup-v3", "dalapp-backup-v4")) {
            val earlier = rewrite(current) { name, bytes ->
                if (name == "manifest.json") bytes.decodeToString().replace(DALAPP_BACKUP_FORMAT, format).encodeToByteArray()
                else bytes
            }
            assertTrue(runCatching { DalappBackupCodec.read(earlier.inputStream()) }.exceptionOrNull() is BackupFormatException)
        }
    }

    @Test(expected = BackupFormatException::class)
    fun tamperedEntryIsRejected() {
        DalappBackupCodec.read(ByteArrayInputStream(rewrite(encode(samplePayload(false))) { name, bytes ->
            if (name == "conversations.json") String(bytes).replace("\"hi\"", "\"HI\"").toByteArray() else bytes
        }))
    }

    @Test(expected = BackupFormatException::class)
    fun extraUnlistedEntryIsRejected() {
        DalappBackupCodec.read(ByteArrayInputStream(rewrite(encode(samplePayload(false)), extra = "memories/evil.md" to "x".toByteArray())))
    }

    @Test(expected = BackupFormatException::class)
    fun pathTraversalEntryIsRejected() {
        DalappBackupCodec.read(ByteArrayInputStream(rewrite(encode(samplePayload(false)), extra = "memories/../../etc.md" to "x".toByteArray())))
    }

    @Test(expected = BackupFormatException::class)
    fun nonBackupZipIsRejected() {
        val bytes = ByteArrayOutputStream().also { bos ->
            ZipOutputStream(bos).use { it.putNextEntry(ZipEntry("readme.txt")); it.write(1); it.closeEntry() }
        }.toByteArray()
        DalappBackupCodec.read(ByteArrayInputStream(bytes))
    }

    private fun rewrite(
        zip: ByteArray,
        extra: Pair<String, ByteArray>? = null,
        transform: (String, ByteArray) -> ByteArray = { _, b -> b },
    ): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    val data = transform(e.name, zis.readBytes())
                    zos.putNextEntry(ZipEntry(e.name))
                    zos.write(data)
                    zos.closeEntry()
                }
            }
            extra?.let { (n, b) ->
                zos.putNextEntry(ZipEntry(n))
                zos.write(b)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
