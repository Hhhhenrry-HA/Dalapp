package com.henry.dalapp.storage

import com.henry.dalapp.model.ThemeMode
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.agent.WebSearchProvider
import com.henry.dalapp.env.SshEnvironmentConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** 备份是用户数据唯一的离机副本：保护往返完整性、篡改拒绝与密钥剔除。 */
class BackupCodecTest {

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
                messages = listOf(
                    AgentMessage(
                        id = "m1",
                        role = MessageRole.USER,
                        content = "hi",
                        attachments = listOf(
                            MessageAttachment(name = "a.png", mimeType = "image/png", localPath = "/x/att_1.png", kind = AttachmentKind.IMAGE),
                        ),
                    ),
                ),
            ),
        ),
        presets = listOf(ModelPreset(id = "p1", name = "P", apiKey = "sk-secret")),
        mcpServers = listOf(McpServerConfig(id = "s1", name = "M", url = "https://m", headers = mapOf("Authorization" to "Bearer t"))),
        sshEnvironments = listOf(SshEnvironmentConfig(id = "e1", name = "E", host = "h", username = "u", password = "pw")),
        memories = mapOf("people/me.md" to "# me"),
        skills = mapOf("demo" to "---\nname: demo\n---\nbody"),
        attachments = mapOf("att_1.png" to attachmentBytes),
        settings = AppSettings(
            themeMode = ThemeMode.DARK,
            webSearch = WebSearchConfig(provider = WebSearchProvider.TAVILY, apiKey = "tvly-secret"),
            imageGen = ImageGenConfig(provider = ImageGenProvider.OPENAI, apiKey = "img-secret"),
        ),
        includeSecrets = includeSecrets,
    )

    private fun encode(payload: DalappBackupPayload): ByteArray =
        ByteArrayOutputStream().also { DalappBackupCodec.write(payload, it) }.toByteArray()

    @Test
    fun assistantConsentNeverTravelsWithTheBackup() {
        for (secrets in listOf(true, false)) {
            val payload = samplePayload(secrets)
            val ssh = payload.sshEnvironments.single().copy(assistantHostKey = "SHA256:fixture")
            val bytes = encode(payload.copy(sshEnvironments = listOf(ssh)))
            val restored = DalappBackupCodec.read(ByteArrayInputStream(bytes)).sshEnvironments.single()
            assertEquals(ssh.copy(assistantHostKey = null, password = if (secrets) ssh.password else ""), restored)
        }
    }

    @Test
    fun roundTripPreservesAllContentIncludingAttachments() {
        val decoded = DalappBackupCodec.read(ByteArrayInputStream(encode(samplePayload(includeSecrets = true))))
        assertEquals("hi", decoded.conversations.single().messages.single().content)
        assertEquals("a.png", decoded.conversations.single().messages.single().attachments.single().name)
        assertEquals("sk-secret", decoded.presets.single().apiKey)
        assertEquals("# me", decoded.memories["people/me.md"])
        assertEquals(setOf("demo"), decoded.skills.keys)
        assertArrayEquals(attachmentBytes, decoded.attachments["att_1.png"])
        assertEquals(ThemeMode.DARK, decoded.settings.themeMode)
        assertEquals(WebSearchProvider.TAVILY, decoded.settings.webSearch.provider)
        assertEquals("tvly-secret", decoded.settings.webSearch.apiKey)
        assertTrue(decoded.includeSecrets)
    }

    @Test
    fun secretsAreStrippedWhenNotIncluded() {
        val decoded = DalappBackupCodec.read(ByteArrayInputStream(encode(samplePayload(includeSecrets = false))))
        assertEquals("", decoded.presets.single().apiKey)
        assertTrue(decoded.mcpServers.single().headers.isEmpty())
        assertEquals("", decoded.sshEnvironments.single().password)
        assertEquals("", decoded.settings.webSearch.apiKey)
        assertEquals("", decoded.settings.imageGen.apiKey)
        assertEquals(ImageGenProvider.OPENAI, decoded.settings.imageGen.provider)
        val raw = String(encode(samplePayload(includeSecrets = false)), Charsets.ISO_8859_1)
        assertTrue(listOf("sk-secret", "Bearer t", "tvly-secret", "img-secret").none { raw.contains(it) })
    }

    @Test
    fun oldBackupsPreserveNameAndStyleWithoutPromotingOrdinaryUserMemory() {
        val expected = ResidentProfile(name = "旧助手", soul = "  原有风格\n")
        for (format in listOf("dalapp-backup-v2", "dalapp-backup-v3")) {
            val decoded = DalappBackupCodec.read(legacyBackup(format).inputStream())
            assertEquals(expected, decoded.settings.residentProfile)
            assertEquals(mapOf("user.md" to "普通记忆"), decoded.memories)
        }
    }

    // Frozen legacy archive entries, independent of today's AppSettings serializer.
    internal fun legacyBackup(format: String): ByteArray {
        val entries = linkedMapOf(
            "conversations.json" to "[]",
            "presets.json" to "[]",
            "mcp_servers.json" to "[]",
            "ssh_environments.json" to "[]",
            "settings.json" to """{"assistantName":"旧助手","personaPrompt":"  原有风格\n"}""",
            "memories/user.md" to "普通记忆",
        ).mapValues { (_, content) -> content.encodeToByteArray() }
        val checksums = entries.entries.joinToString(",") { (name, bytes) ->
            val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            "\"$name\":\"$sha256\""
        }
        val manifest = """{"format":"$format","createdAt":1,"includeSecrets":false,"checksums":{$checksums}}"""
        return ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                for ((name, bytes) in mapOf("manifest.json" to manifest.encodeToByteArray()) + entries) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        }.toByteArray()
    }

    @Test(expected = BackupFormatException::class)
    fun tamperedEntryIsRejected() {
        DalappBackupCodec.read(ByteArrayInputStream(rewrite(encode(samplePayload(true))) { name, bytes ->
            if (name == "conversations.json") String(bytes).replace("\"hi\"", "\"HI\"").toByteArray() else bytes
        }))
    }

    @Test(expected = BackupFormatException::class)
    fun extraUnlistedEntryIsRejected() {
        DalappBackupCodec.read(ByteArrayInputStream(rewrite(encode(samplePayload(true)), extra = "memories/evil.md" to "x".toByteArray())))
    }

    @Test(expected = BackupFormatException::class)
    fun pathTraversalEntryIsRejected() {
        DalappBackupCodec.read(ByteArrayInputStream(rewrite(encode(samplePayload(true)), extra = "memories/../../etc.md" to "x".toByteArray())))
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
