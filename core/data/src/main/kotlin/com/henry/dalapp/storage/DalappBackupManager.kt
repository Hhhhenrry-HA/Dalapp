package com.henry.dalapp.storage

import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.env.SshEnvironmentConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

const val DALAPP_BACKUP_FORMAT = "dalapp-backup-v4"
private const val BACKUP_FORMAT_WITHOUT_ASSISTANTS = "dalapp-backup-v3"
private const val BACKUP_FORMAT_WITHOUT_VERSIONS = "dalapp-backup-v2"

private const val MAX_ENTRY_BYTES = 64L * 1024 * 1024
private const val MAX_TOTAL_BYTES = 512L * 1024 * 1024

@Serializable
data class BackupManifest(
    val format: String,
    val createdAt: Long,
    val includeSecrets: Boolean,
    val checksums: Map<String, String>,
)

@Serializable
data class AssistantBackupHome(val legacyDefaultId: String? = null)

@Serializable
data class AssistantBackupProfile(
    val identity: String,
    val soul: String,
    val delegations: List<Delegation> = emptyList(),
)

@Serializable
data class ConversationBackupItem(
    val id: String,
    val title: String,
    val presetId: String? = null,
    val reasoningLevel: String,
    val approvalMode: String,
    val workspacePath: String = "",
    val pinned: Boolean = false,
    val createdAt: Long,
    val updatedAt: Long,
    val messages: List<AgentMessage> = emptyList(),
    val replyVersions: Map<String, List<ReplyVersion>> = emptyMap(),
    val assistant: AssistantBackupProfile? = null,
)

/** 备份内容的内存表示。附件以文件名 → 字节保存，消息中的 localPath 在恢复时重写到本机附件目录。 */
data class DalappBackupPayload(
    val conversations: List<ConversationBackupItem> = emptyList(),
    val presets: List<ModelPreset> = emptyList(),
    val mcpServers: List<McpServerConfig> = emptyList(),
    val sshEnvironments: List<SshEnvironmentConfig> = emptyList(),
    val memories: Map<String, String> = emptyMap(),
    val skills: Map<String, String> = emptyMap(),
    val attachments: Map<String, ByteArray> = emptyMap(),
    val settings: AppSettings = AppSettings(),
    val includeSecrets: Boolean = false,
    val assistantMemories: Map<String, Map<String, String>> = emptyMap(),
    val assistantHome: AssistantBackupHome? = null,
    internal val legacyAssistantBackup: Boolean = false,
)

data class BackupSummary(
    val conversations: Int,
    val presets: Int,
    val memories: Int,
    val skills: Int,
    val mcpServers: Int,
    val sshEnvironments: Int,
    val attachments: Int,
    val includeSecrets: Boolean,
)

private fun DalappBackupPayload.summary() = BackupSummary(
    conversations = conversations.size,
    presets = presets.size,
    memories = memories.size + assistantMemories.values.sumOf { it.size },
    skills = skills.size,
    mcpServers = mcpServers.size,
    sshEnvironments = sshEnvironments.size,
    attachments = attachments.size,
    includeSecrets = includeSecrets,
)

class BackupFormatException(message: String) : IllegalArgumentException(message)

/** 备份中的应用设置：凭据按 includeSecrets 剔除；本机界面指针（上次打开的对话）不属于备份。 */
internal fun AppSettings.forBackup(): AppSettings = copy(lastConversationId = null)

internal fun AppSettings.withoutSecrets(): AppSettings =
    copy(webSearch = webSearch.withoutSecrets(), imageGen = imageGen.withoutSecrets())

/**
 * V4 adds explicit assistant ownership and separately scoped Markdown. V3 and V2 remain readable.
 * The codec is pure and verifies every entry before restore.
 */
object DalappBackupCodec {

    fun write(payload: DalappBackupPayload, output: OutputStream): BackupSummary {
        validateAssistants(payload)
        val presets = if (payload.includeSecrets) payload.presets else payload.presets.map { it.copy(apiKey = "") }
        val mcps = if (payload.includeSecrets) payload.mcpServers else payload.mcpServers.map { it.copy(headers = emptyMap()) }
        val sshes = if (payload.includeSecrets) {
            payload.sshEnvironments
        } else {
            payload.sshEnvironments.map { it.copy(password = "", privateKeyPem = "", passphrase = "") }
        }
        val settings = if (payload.includeSecrets) payload.settings else payload.settings.withoutSecrets()

        val entries = LinkedHashMap<String, ByteArray>()
        entries[ENTRY_CONVERSATIONS] = AgentJson.encodeToString(payload.conversations).toByteArray(Charsets.UTF_8)
        entries[ENTRY_PRESETS] = AgentJson.encodeToString(presets).toByteArray(Charsets.UTF_8)
        entries[ENTRY_MCP] = AgentJson.encodeToString(mcps).toByteArray(Charsets.UTF_8)
        entries[ENTRY_SSH] = AgentJson.encodeToString(sshes).toByteArray(Charsets.UTF_8)
        entries[ENTRY_SETTINGS] = AgentJson.encodeToString(settings).toByteArray(Charsets.UTF_8)
        payload.assistantHome?.let { entries[ENTRY_ASSISTANT_HOME] = AgentJson.encodeToString(it).encodeToByteArray() }
        for ((path, content) in payload.memories) {
            entries[DIR_MEMORIES + requireSafeRelPath(path)] = content.toByteArray(Charsets.UTF_8)
        }
        for ((owner, documents) in payload.assistantMemories) {
            val folder = DIR_ASSISTANT_MEMORIES + requireSafeFileName(owner) + "/"
            for ((path, content) in documents) {
                entries[folder + requireSafeRelPath(path)] = content.toByteArray(Charsets.UTF_8)
            }
        }
        for ((id, content) in payload.skills) {
            entries[DIR_SKILLS + requireSafeFileName("$id.md")] = content.toByteArray(Charsets.UTF_8)
        }
        for ((name, bytes) in payload.attachments) {
            entries[DIR_ATTACHMENTS + requireSafeFileName(name)] = bytes
        }

        val manifest = BackupManifest(
            format = DALAPP_BACKUP_FORMAT,
            createdAt = System.currentTimeMillis(),
            includeSecrets = payload.includeSecrets,
            checksums = entries.mapValues { (_, bytes) -> sha256Hex(bytes) },
        )

        ZipOutputStream(output).use { zos ->
            zos.putNextEntry(ZipEntry(ENTRY_MANIFEST))
            zos.write(AgentJson.encodeToString(manifest).toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return payload.copy(presets = presets, mcpServers = mcps, sshEnvironments = sshes, settings = settings).summary()
    }

    fun read(input: InputStream): DalappBackupPayload {
        val files = readZipEntries(input)

        val manifestBytes = files.remove(ENTRY_MANIFEST)
            ?: throw BackupFormatException("不是 Dalapp 备份文件（缺少清单）")
        val manifest = runCatching { AgentJson.decodeFromString<BackupManifest>(String(manifestBytes, Charsets.UTF_8)) }
            .getOrElse { throw BackupFormatException("备份清单无法解析") }
        if (manifest.format !in setOf(DALAPP_BACKUP_FORMAT, BACKUP_FORMAT_WITHOUT_ASSISTANTS, BACKUP_FORMAT_WITHOUT_VERSIONS)) {
            throw BackupFormatException("不支持的备份格式：${manifest.format}")
        }
        if (files.keys != manifest.checksums.keys) {
            throw BackupFormatException("备份内容与清单不一致，文件可能已损坏")
        }
        for ((name, expected) in manifest.checksums) {
            if (!sha256Hex(files.getValue(name)).equals(expected, ignoreCase = true)) {
                throw BackupFormatException("备份校验失败：$name 已损坏或被修改")
            }
        }

        fun text(name: String) = files[name]?.let { String(it, Charsets.UTF_8) }
            ?: throw BackupFormatException("备份缺少 $name")

        val memories = LinkedHashMap<String, String>()
        val assistantMemories = LinkedHashMap<String, MutableMap<String, String>>()
        val skills = LinkedHashMap<String, String>()
        val attachments = LinkedHashMap<String, ByteArray>()
        for ((name, bytes) in files) {
            when {
                name.startsWith(DIR_MEMORIES) -> memories[requireSafeRelPath(name.removePrefix(DIR_MEMORIES))] = String(bytes, Charsets.UTF_8)
                name.startsWith(DIR_ASSISTANT_MEMORIES) -> {
                    if (manifest.format != DALAPP_BACKUP_FORMAT) throw BackupFormatException("Unexpected assistant memory entry")
                    val relative = name.removePrefix(DIR_ASSISTANT_MEMORIES)
                    val owner = requireSafeFileName(relative.substringBefore('/'))
                    val path = requireSafeRelPath(relative.substringAfter('/', missingDelimiterValue = ""))
                    assistantMemories.getOrPut(owner) { LinkedHashMap() }[path] = String(bytes, Charsets.UTF_8)
                }
                name.startsWith(DIR_SKILLS) -> {
                    val file = requireSafeFileName(name.removePrefix(DIR_SKILLS))
                    if (!file.endsWith(".md")) throw BackupFormatException("非法技能条目：$name")
                    skills[file.removeSuffix(".md")] = String(bytes, Charsets.UTF_8)
                }
                name.startsWith(DIR_ATTACHMENTS) -> attachments[requireSafeFileName(name.removePrefix(DIR_ATTACHMENTS))] = bytes
            }
        }

        return try {
            DalappBackupPayload(
                conversations = AgentJson.decodeFromString<List<ConversationBackupItem>>(text(ENTRY_CONVERSATIONS))
                    .map {
                        when (manifest.format) {
                            BACKUP_FORMAT_WITHOUT_VERSIONS -> it.copy(replyVersions = emptyMap(), assistant = null)
                            BACKUP_FORMAT_WITHOUT_ASSISTANTS -> it.copy(assistant = null)
                            else -> it
                        }
                    }
                    .also(::validateReplyVersions),
                presets = AgentJson.decodeFromString(text(ENTRY_PRESETS)),
                mcpServers = AgentJson.decodeFromString(text(ENTRY_MCP)),
                sshEnvironments = AgentJson.decodeFromString(text(ENTRY_SSH)),
                settings = AgentJson.decodeFromString(text(ENTRY_SETTINGS)),
                memories = memories,
                skills = skills,
                attachments = attachments,
                includeSecrets = manifest.includeSecrets,
                assistantMemories = assistantMemories,
                assistantHome = if (manifest.format == DALAPP_BACKUP_FORMAT) files[ENTRY_ASSISTANT_HOME]
                    ?.let { AgentJson.decodeFromString<AssistantBackupHome>(it.decodeToString()) } else null,
                legacyAssistantBackup = manifest.format != DALAPP_BACKUP_FORMAT,
            ).also(::validateAssistants)
        } catch (e: kotlinx.serialization.SerializationException) {
            throw BackupFormatException("备份数据无法解析：${e.message}")
        }
    }

    internal fun validateAssistants(payload: DalappBackupPayload) {
        val ids = HashSet<String>()
        val owners = HashSet<String>()
        for (conversation in payload.conversations) {
            if (conversation.id.isBlank() || !ids.add(conversation.id)) throw BackupFormatException("Invalid conversation identity")
            if (conversation.assistant != null) {
                requireSafeFileName(conversation.id)
                try { validateAssistantName(conversation.title) }
                catch (_: IllegalArgumentException) { throw BackupFormatException("Invalid assistant name") }
                owners += conversation.id
            }
        }
        if (!owners.containsAll(payload.assistantMemories.keys)) throw BackupFormatException("Assistant memory has no owner")
        val handoffs = HashSet<String>()
        for (conversation in payload.conversations) {
            val cards = conversation.assistant?.delegations.orEmpty()
            if (cards.isEmpty()) continue
            val receipts = (DelegationReceipt.paired(conversation.messages) +
                conversation.replyVersions.values.asSequence().flatten().flatMap { DelegationReceipt.paired(it.messages) })
                .associateBy { it.messageId }
            for (item in cards) {
                // Returned work belongs to its issuer, even if the recipient has since been deleted.
                if (item.id.isBlank() || !handoffs.add(item.id) || item.ownerId != conversation.id ||
                    item.targetId.isBlank() || item.targetId == conversation.id || item.detail.length > DelegationStore.MAX_DETAIL ||
                    receipts[item.receiptId]?.matches(item) != true ||
                    item.images.any { it.kind != AttachmentKind.IMAGE || item.status != DelegationStatus.SUCCEEDED }) {
                    throw BackupFormatException("备份中的委托记录与助手不匹配")
                }
            }
        }
    }

    private fun validateReplyVersions(conversations: List<ConversationBackupItem>) {
        val messageIds = HashSet<String>()
        val versionIds = HashSet<String>()
        for (conversation in conversations) {
            val questions = conversation.messages.filter { it.role == MessageRole.USER }.mapTo(HashSet()) { it.id }
            if (conversation.messages.any { !messageIds.add(it.id) }) throw BackupFormatException("备份包含重复的消息编号")
            for ((questionId, versions) in conversation.replyVersions) {
                if (questionId !in questions || versions.isEmpty()) throw BackupFormatException("备份中的回复版本缺少原提问")
                for (version in versions) {
                    if (!versionIds.add(version.id) || version.messages.isEmpty() ||
                        version.messages.any { it.role == MessageRole.USER || !messageIds.add(it.id) }) {
                        throw BackupFormatException("备份中的回复版本无效")
                    }
                }
            }
        }
    }

    private fun readZipEntries(input: InputStream): MutableMap<String, ByteArray> {
        val files = LinkedHashMap<String, ByteArray>()
        var total = 0L
        ZipInputStream(input).use { zis ->
            val buf = ByteArray(8192)
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = entry.name
                if (name.startsWith("/") || name.contains('\\') || name.split('/').any { it == ".." || it.isEmpty() }) {
                    throw BackupFormatException("非法备份路径：$name")
                }
                if (files.containsKey(name)) throw BackupFormatException("重复的备份条目：$name")
                val out = ByteArrayOutputStream()
                var size = 0L
                while (true) {
                    val n = zis.read(buf)
                    if (n < 0) break
                    size += n
                    total += n
                    if (size > MAX_ENTRY_BYTES || total > MAX_TOTAL_BYTES) throw BackupFormatException("备份文件过大")
                    out.write(buf, 0, n)
                }
                files[name] = out.toByteArray()
            }
        }
        return files
    }

    private fun requireSafeRelPath(raw: String): String {
        val parts = raw.split('/')
        if (raw.isBlank() || raw.contains('\\') || parts.any { it.isBlank() || it == "." || it == ".." }) {
            throw BackupFormatException("非法路径：$raw")
        }
        return raw
    }

    private fun requireSafeFileName(raw: String): String {
        if (raw.contains('/')) throw BackupFormatException("非法文件名：$raw")
        return requireSafeRelPath(raw)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private const val ENTRY_MANIFEST = "manifest.json"
    private const val ENTRY_CONVERSATIONS = "conversations.json"
    private const val ENTRY_PRESETS = "presets.json"
    private const val ENTRY_MCP = "mcp_servers.json"
    private const val ENTRY_SSH = "ssh_environments.json"
    private const val ENTRY_SETTINGS = "settings.json"
    private const val ENTRY_ASSISTANT_HOME = "assistant_home.json"
    private const val DIR_MEMORIES = "memories/"
    private const val DIR_ASSISTANT_MEMORIES = "assistant_memories/"
    private const val DIR_SKILLS = "skills/"
    private const val DIR_ATTACHMENTS = "attachments/"
}

class DalappBackupManager internal constructor(
    private val repo: DalappRepository,
) {
    suspend fun export(output: OutputStream, includeSecrets: Boolean): BackupSummary = withContext(Dispatchers.IO) {
        DalappBackupCodec.write(repo.snapshotForBackup(includeSecrets), output)
    }

    /** 先完整读取并校验，校验通过后才写入；文件、设置与数据库任一步失败都整体回滚。 */
    suspend fun import(input: InputStream): BackupSummary = withContext(Dispatchers.IO) {
        val payload = DalappBackupCodec.read(input)
        repo.restoreFromBackup(payload)
        payload.summary()
    }
}
