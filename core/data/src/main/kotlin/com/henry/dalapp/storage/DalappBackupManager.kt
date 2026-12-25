package com.henry.dalapp.storage

import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.agent.VoiceBinding
import com.henry.dalapp.agent.isDelegationEvent
import com.henry.dalapp.agent.isDelegationResume
import com.henry.dalapp.agent.delegationResultId
import com.henry.dalapp.agent.delegationResultMessage
import com.henry.dalapp.agent.validDelegationBoundary
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.env.SshEnvironmentConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

const val DALAPP_BACKUP_FORMAT = "dalapp-backup-v6"
private const val BACKUP_WITHOUT_FRIEND_EXPRESSION = "dalapp-backup-v5"
private val SUPPORTED_FORMATS = setOf(DALAPP_BACKUP_FORMAT, BACKUP_WITHOUT_FRIEND_EXPRESSION)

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
data class AssistantBackupHome(val user: String)

@Serializable
data class AssistantBackupProfile(
    val identity: String,
    val soul: String,
    val delegations: List<Delegation> = emptyList(),
    // Only a V5 import omits this. It must not erase expression fields added after that format.
    val expression: AssistantBackupExpression? = null,
)

@Serializable
data class AssistantBackupExpression(
    val gender: String = "",
    val appearance: String = "",
    val voice: VoiceBinding? = null,
    val portraits: List<PortraitRef> = emptyList(),
) {
    internal constructor(expression: FriendExpression) : this(
        expression.gender, expression.appearance, expression.voice, expression.portraits,
    )

    internal fun restore() = FriendExpression(gender = gender, appearance = appearance, voice = voice, portraits = portraits)
        .withoutPermissions()
}

@Serializable
data class ConversationBackupItem(
    val id: String,
    val title: String,
    val presetId: String? = null,
    val reasoningLevel: String,
    val approvalMode: String,
    // Read older portable backups that predate manual ordering.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val pinned: Boolean = false,
    val createdAt: Long,
    val updatedAt: Long,
    val messages: List<AgentMessage> = emptyList(),
    val replyVersions: Map<String, List<ReplyVersion>> = emptyMap(),
    val assistant: AssistantBackupProfile,
    val received: List<List<AgentMessage>> = emptyList(),
    val sidebarPosition: Int? = null,
)

/** 备份内容的内存表示。附件以文件名 → 字节保存，消息中的 localPath 在恢复时重写到本机附件目录。 */
data class DalappBackupPayload(
    val conversations: List<ConversationBackupItem> = emptyList(),
    val profiles: List<ProviderProfile> = emptyList(),
    val mcpServers: List<McpServerConfig> = emptyList(),
    val sshEnvironments: List<SshEnvironmentConfig> = emptyList(),
    val skills: Map<String, String> = emptyMap(),
    val attachments: Map<String, ByteArray> = emptyMap(),
    val settings: AppSettings = AppSettings(),
    val includeSecrets: Boolean = false,
    val assistantMemories: Map<String, Map<String, String>> = emptyMap(),
    val assistantHome: AssistantBackupHome = AssistantBackupHome(""),
    val sharedMemories: Map<String, String> = emptyMap(),
    val groups: List<GroupBackupItem> = emptyList(),
    val assistantPortraits: Map<String, Map<String, ByteArray>> = emptyMap(),
)

data class BackupSummary(
    val conversations: Int,
    val profiles: Int,
    val memories: Int,
    val skills: Int,
    val mcpServers: Int,
    val sshEnvironments: Int,
    val attachments: Int,
    val includeSecrets: Boolean,
    val groups: Int = 0,
    val portraits: Int = 0,
)

private fun DalappBackupPayload.summary() = BackupSummary(
    conversations = conversations.size,
    profiles = profiles.size,
    memories = assistantMemories.values.sumOf { it.size } + sharedMemories.size,
    skills = skills.size,
    mcpServers = mcpServers.size,
    sshEnvironments = sshEnvironments.size,
    attachments = attachments.size,
    groups = groups.size,
    portraits = assistantPortraits.values.sumOf { it.size },
    includeSecrets = includeSecrets,
)

class BackupFormatException(message: String) : IllegalArgumentException(message)
class BackupRestoreBusyException(message: String) : IllegalStateException(message)

/** 备份中的应用设置：凭据按 includeSecrets 剔除；本机界面指针（上次打开的对话）不属于备份。 */
internal fun AppSettings.forBackup(): AppSettings = copy(lastConversationId = null, assistantSidebarOrder = null)

internal fun AppSettings.withoutSecrets(): AppSettings =
    copy(webSearch = webSearch.withoutSecrets(), imageGen = imageGen.withoutSecrets())

internal fun ConversationBackupItem.backupMessages(): Sequence<AgentMessage> =
    messages.asSequence() + received.asSequence().flatten() + replyVersions.values.asSequence().flatten().flatMap { it.messages.asSequence() }

private fun ConversationBackupItem.backupAttachmentNames(): Sequence<String> =
    (backupMessages().flatMap { it.attachments.asSequence() } + assistant.delegations.asSequence().flatMap { it.images.asSequence() })
        .map { it.localPath }.filter(String::isNotEmpty)

/** Exports the current format; admits the last pre-expression format only at the import boundary. */
object DalappBackupCodec {
    private val json = Json(AgentJson) { ignoreUnknownKeys = false }
    private val backupFormatPrefix = SUPPORTED_FORMATS.joinToString("|", "(?:", ")") { Regex.escape(it) }.let {
        Regex("""^\{\s*"format"\s*:\s*"$it"\s*,""")
    }

    /** Classifies the writer's bounded archive prefix; only [read] validates a restorable backup. */
    fun matchesArchivePrefix(prefix: ByteArray): Boolean = try {
        ZipInputStream(prefix.inputStream(0, minOf(prefix.size, 8 * 1024))).use { zip ->
            when (zip.nextEntry?.name) {
                BackupProtection.HEADER -> {
                    java.io.DataInputStream(zip).readFully(ByteArray(BackupProtection.SALT_BYTES))
                    zip.read() == -1 && zip.nextEntry?.name == ENTRY_MANIFEST
                }
                ENTRY_MANIFEST -> {
                    // The writer emits `format` first, even when the manifest is very large.
                    val head = ByteArray(256)
                    var length = 0
                    while (length < head.size) {
                        val count = zip.read(head, length, head.size - length)
                        if (count == -1) break
                        length += count
                    }
                    backupFormatPrefix.containsMatchIn(head.decodeToString(endIndex = length))
                }
                else -> false
            }
        }
    } catch (_: java.io.IOException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }

    fun write(payload: DalappBackupPayload, output: OutputStream, password: String = ""): BackupSummary {
        validate(payload)
        if ((payload.includeSecrets || password.isNotEmpty()) && password.trim().length < 12) {
            throw BackupFormatException("请设置至少 12 位的备份密码。")
        }
        if (password.isEmpty() && (payload.profiles.any { it.baseUrl.hasPrivateUrlParts() } ||
            payload.mcpServers.any { it.url.hasPrivateUrlParts() } ||
            payload.settings.imageGen.syncedProfiles().values.any { it.baseUrl.hasPrivateUrlParts() } ||
            payload.settings.webSearch.syncedProfiles().values.any { it.endpointOverride.hasPrivateUrlParts() })) {
            throw BackupFormatException("服务地址含有可能泄露凭据的参数，请开启加密备份后再导出。")
        }
        val protection = password.takeIf { it.isNotEmpty() }?.let { BackupProtection(it) }
        val profiles = if (payload.includeSecrets) payload.profiles else payload.profiles.map { it.copy(apiKey = "") }
        val mcps = if (payload.includeSecrets) payload.mcpServers else payload.mcpServers.map { it.copy(headers = emptyMap()) }
        val sshes = payload.sshEnvironments.map { ssh ->
            (if (payload.includeSecrets) ssh else ssh.copy(password = "", privateKeyPem = "", passphrase = ""))
                .copy(assistantHostKey = null, assistantIds = emptySet())
        }
        val settings = (if (payload.includeSecrets) payload.settings else payload.settings.withoutSecrets()).forBackup()

        val entries = LinkedHashMap<String, ByteArray>()
        val conversations = payload.conversations.map { item ->
            if (item.assistant.expression != null) item
            else item.copy(assistant = item.assistant.copy(expression = AssistantBackupExpression()))
        }
        entries[ENTRY_CONVERSATIONS] = json.encodeToString(conversations).encodeToByteArray()
        if (payload.groups.isNotEmpty()) entries[ENTRY_GROUPS] = json.encodeToString(payload.groups).encodeToByteArray()
        entries[ENTRY_PROFILES] = json.encodeToString(profiles).encodeToByteArray()
        entries[ENTRY_MCP] = json.encodeToString(mcps).encodeToByteArray()
        entries[ENTRY_SSH] = json.encodeToString(sshes).encodeToByteArray()
        entries[ENTRY_SETTINGS] = json.encodeToString(settings).encodeToByteArray()
        entries[ENTRY_ASSISTANT_HOME] = json.encodeToString(payload.assistantHome).encodeToByteArray()
        for ((owner, documents) in payload.assistantMemories) {
            val folder = DIR_ASSISTANT_MEMORIES + requireSafeFileName(owner) + "/"
            for ((path, content) in documents) {
                entries[folder + requireSafeRelPath(path)] = content.toByteArray(Charsets.UTF_8)
            }
        }
        for ((path, content) in payload.sharedMemories) {
            entries[DIR_SHARED_MEMORIES + requireSafeRelPath(path)] = content.encodeToByteArray()
        }
        for ((id, content) in payload.skills) {
            entries[DIR_SKILLS + requireSafeFileName("$id.md")] = content.toByteArray(Charsets.UTF_8)
        }
        for ((name, bytes) in payload.attachments) {
            entries[DIR_ATTACHMENTS + requireSafeFileName(name)] = bytes
        }
        for ((owner, pictures) in payload.assistantPortraits) {
            val folder = DIR_ASSISTANT_PORTRAITS + requireSafeFileName(owner) + "/"
            for ((id, bytes) in pictures) entries[folder + requireSafeFileName(id)] = bytes
        }

        val manifest = BackupManifest(
            format = DALAPP_BACKUP_FORMAT,
            createdAt = System.currentTimeMillis(),
            includeSecrets = payload.includeSecrets,
            checksums = entries.mapValues { (_, bytes) -> sha256Hex(bytes) },
        )

        val manifestBytes = json.encodeToString(manifest).encodeToByteArray()
        val totalBytes = manifestBytes.size.toLong() + entries.values.sumOf { it.size.toLong() }
        if (manifestBytes.size > MAX_ENTRY_BYTES || entries.values.any { it.size > MAX_ENTRY_BYTES } || totalBytes > MAX_TOTAL_BYTES) {
            throw BackupFormatException("备份文件过大")
        }
        ZipOutputStream(output).use { zos ->
            if (protection != null) {
                zos.setLevel(java.util.zip.Deflater.NO_COMPRESSION)
                zos.putNextEntry(ZipEntry(BackupProtection.HEADER))
                zos.write(protection.salt)
                zos.closeEntry()
            }
            fun writeEntry(name: String, bytes: ByteArray) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(protection?.encrypt(name, bytes) ?: bytes)
                zos.closeEntry()
            }
            writeEntry(ENTRY_MANIFEST, manifestBytes)
            entries.forEach { (name, bytes) -> writeEntry(name, bytes) }
        }
        return payload.summary()
    }

    fun read(input: InputStream, password: String = ""): DalappBackupPayload {
        val files = readZipEntries(input, password)

        val manifestBytes = files.remove(ENTRY_MANIFEST)
            ?: throw BackupFormatException("不是 Dalapp 备份文件（缺少清单）")
        val manifest = runCatching { json.decodeFromString<BackupManifest>(String(manifestBytes, Charsets.UTF_8)) }
            .getOrElse { throw BackupFormatException("备份清单无法解析") }
        if (manifest.format !in SUPPORTED_FORMATS) {
            throw BackupFormatException("不支持的备份格式：${manifest.format}")
        }
        val legacy = manifest.format == BACKUP_WITHOUT_FRIEND_EXPRESSION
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

        val assistantMemories = LinkedHashMap<String, MutableMap<String, String>>()
        val assistantPortraits = LinkedHashMap<String, MutableMap<String, ByteArray>>()
        val sharedMemories = LinkedHashMap<String, String>()
        val skills = LinkedHashMap<String, String>()
        val attachments = LinkedHashMap<String, ByteArray>()
        for ((name, bytes) in files) {
            when {
                name in REQUIRED_ENTRIES || name == ENTRY_GROUPS -> Unit
                name.startsWith(DIR_ASSISTANT_MEMORIES) -> {
                    val relative = name.removePrefix(DIR_ASSISTANT_MEMORIES)
                    val owner = requireSafeFileName(relative.substringBefore('/'))
                    val path = requireSafeRelPath(relative.substringAfter('/', missingDelimiterValue = ""))
                    assistantMemories.getOrPut(owner) { LinkedHashMap() }[path] = String(bytes, Charsets.UTF_8)
                }
                !legacy && name.startsWith(DIR_ASSISTANT_PORTRAITS) -> {
                    val relative = name.removePrefix(DIR_ASSISTANT_PORTRAITS)
                    val owner = requireSafeFileName(relative.substringBefore('/'))
                    val id = requireSafeFileName(relative.substringAfter('/', missingDelimiterValue = ""))
                    val images = assistantPortraits.getOrPut(owner) { LinkedHashMap() }
                    if (images.size >= FriendExpression.MAX_PORTRAITS) throw BackupFormatException("备份中的好友参考图过多")
                    images[id] = bytes
                }
                name.startsWith(DIR_SHARED_MEMORIES) -> {
                    val path = requireSafeRelPath(name.removePrefix(DIR_SHARED_MEMORIES))
                    sharedMemories[path] = bytes.decodeToString(throwOnInvalidSequence = true)
                }
                name.startsWith(DIR_SKILLS) -> {
                    val file = requireSafeFileName(name.removePrefix(DIR_SKILLS))
                    if (!file.endsWith(".md")) throw BackupFormatException("非法技能条目：$name")
                    skills[file.removeSuffix(".md")] = String(bytes, Charsets.UTF_8)
                }
                name.startsWith(DIR_ATTACHMENTS) -> attachments[requireSafeFileName(name.removePrefix(DIR_ATTACHMENTS))] = bytes
                else -> throw BackupFormatException("不支持的备份条目：$name")
            }
        }

        return try {
            DalappBackupPayload(
                conversations = decodeIdentified(text(ENTRY_CONVERSATIONS)) { conversation ->
                    requireIds(conversation["messages"])
                    (conversation["replyVersions"] as? JsonObject)?.values.orEmpty().forEach { versions ->
                        requireIds(versions).forEach { requireIds(it["messages"]) }
                    }
                },
                profiles = decodeIdentified(text(ENTRY_PROFILES)) { requireIds(it["models"]) },
                mcpServers = decodeIdentified(text(ENTRY_MCP)),
                sshEnvironments = decodeIdentified(text(ENTRY_SSH)),
                settings = decodeSettings(text(ENTRY_SETTINGS)),
                skills = skills,
                attachments = attachments,
                includeSecrets = manifest.includeSecrets,
                assistantMemories = assistantMemories,
                sharedMemories = sharedMemories,
                groups = files[ENTRY_GROUPS]?.let { json.decodeFromString(String(it, Charsets.UTF_8)) } ?: emptyList(),
                assistantHome = json.decodeFromString(text(ENTRY_ASSISTANT_HOME)),
                assistantPortraits = assistantPortraits,
            ).also { payload ->
                if (payload.conversations.any { (it.assistant.expression == null) != legacy }) {
                    throw BackupFormatException("备份中的好友资料与格式版本不符")
                }
                if (legacy && (payload.conversations.any { item -> item.backupMessages().any { it.expression != null } } ||
                        payload.groups.any { group -> group.events.any { it.expression != null } ||
                            group.work.values.any { rows -> rows.any { it.message.expression != null } } })) {
                    throw BackupFormatException("备份中的答复布局与格式版本不符")
                }
                validate(payload)
            }
        } catch (_: kotlinx.serialization.SerializationException) {
            throw BackupFormatException("备份数据无法解析")
        }
    }

    // Earlier V5 exports included the retired follow switch. Keep other unknown fields strict.
    internal fun decodeSettings(text: String): AppSettings {
        val fields = json.parseToJsonElement(text) as? JsonObject ?: throw BackupFormatException("备份数据无法解析")
        fields["autoScroll"]?.let { json.decodeFromJsonElement<Boolean>(it) }
        return json.decodeFromJsonElement(JsonObject(fields - "autoScroll"))
    }

    private inline fun <reified T> decodeIdentified(text: String, children: (JsonObject) -> Unit = {}): T {
        val element = json.parseToJsonElement(text)
        requireIds(element).forEach(children)
        return json.decodeFromJsonElement(element)
    }

    private fun requireIds(element: kotlinx.serialization.json.JsonElement?): List<JsonObject> {
        if (element == null) return emptyList()
        val records = element as? JsonArray ?: throw BackupFormatException("备份中的记录列表无效")
        return records.map { row ->
            (row as? JsonObject)?.takeIf { "id" in it } ?: throw BackupFormatException("备份中的记录缺少编号")
        }
    }

    internal fun validate(payload: DalappBackupPayload) {
        fun uniqueIds(ids: List<String>) = ids.none(String::isBlank) && ids.size == ids.toSet().size
        if (!uniqueIds(payload.mcpServers.map { it.id }) || !uniqueIds(payload.sshEnvironments.map { it.id }) ||
            payload.sshEnvironments.any { it.id == com.henry.dalapp.env.LOCAL_WORKSPACE_ID }) {
            throw BackupFormatException("备份中的 MCP 或 SSH 设备编号无效")
        }
        if (!uniqueIds(payload.groups.map { it.id }) || payload.groups.any { !it.valid() }) {
            throw BackupFormatException("备份中的群聊记录无效")
        }
        val groupAttachments = payload.groups.asSequence().flatMap { it.attachments() }
            .map { it.localPath }.filter(String::isNotEmpty)
        val attachmentNames = (payload.conversations.asSequence().flatMap { it.backupAttachmentNames() } + groupAttachments)
            .map(::requireSafeFileName).toSet()
        if (attachmentNames != payload.attachments.keys) {
            throw BackupFormatException("备份中的附件与消息记录不匹配")
        }
        val profileIds = HashSet<String>()
        val modelIds = HashSet<String>()
        for (profile in payload.profiles) {
            if (profile.id.isBlank() || !profileIds.add(profile.id) ||
                profile.models.any { it.id.isBlank() || !modelIds.add(it.id) }) {
                throw BackupFormatException("备份中的模型服务或模型编号无效")
            }
        }
        val owners = HashSet<String>()
        val sidebarPositions = HashSet<Int>()
        for (conversation in payload.conversations) {
            if (!validPhoneAssistantId(conversation.id) || !owners.add(conversation.id)) {
                throw BackupFormatException("备份中的好友编号无效")
            }
            val expression = conversation.assistant.expression?.restore()
            val portraits = payload.assistantPortraits[conversation.id].orEmpty()
            val refs = expression?.portraits.orEmpty()
            if (expression?.valid() == false || refs.map { it.id }.toSet() != portraits.keys || refs.any { ref ->
                    val bytes = portraits.getValue(ref.id)
                    bytes.size > PortraitRef.MAX_BYTES || !ref.matches(bytes)
                }) {
                throw BackupFormatException("备份中的好友参考图与资料不匹配")
            }
            if (conversation.backupMessages().any { !it.validStoredMessage() ||
                    (it.expression != null && it.attachments.any { file -> file.localPath.isEmpty() }) }) {
                throw BackupFormatException("备份中的好友答复布局无效")
            }
            conversation.sidebarPosition?.let { position ->
                if (position < 0 || !sidebarPositions.add(position)) {
                    throw BackupFormatException("备份中的好友顺序无效")
                }
            }
            try {
                validateAssistantName(conversation.title)
                com.henry.dalapp.agent.ReasoningLevel.valueOf(conversation.reasoningLevel)
                com.henry.dalapp.agent.ApprovalMode.valueOf(conversation.approvalMode)
            } catch (_: IllegalArgumentException) { throw BackupFormatException("备份中的好友配置无效") }
        }
        if (sidebarPositions.isNotEmpty() && sidebarPositions.size != owners.size) {
            throw BackupFormatException("备份中的好友顺序不完整")
        }
        if (!owners.containsAll(payload.assistantPortraits.keys) || payload.assistantPortraits.values.any { it.isEmpty() }) {
            throw BackupFormatException("备份中的参考图没有对应好友")
        }
        if (!owners.containsAll(payload.assistantMemories.keys)) throw BackupFormatException("备份中的私有记忆没有对应好友")
        for ((path, body) in payload.sharedMemories) {
            requireSafeRelPath(path)
            if (com.henry.dalapp.model.WorkspacePath.segments(path) == null || !path.endsWith(".md", true) || '\u0000' in body) {
                throw BackupFormatException("共享记忆包含无效文件")
            }
        }
        validateReplyVersions(payload.conversations)
        val incoming = HashMap<String, Pair<String, String>>()
        for (conversation in payload.conversations) {
            for (message in conversation.backupMessages()) {
                val source = message.delegationSource ?: continue
                // The issuer and its receipt may already have been deleted. This is history, never a live grant.
                if (message.role != MessageRole.USER || source.device != com.henry.dalapp.agent.DelegationDevice.PHONE ||
                    source.imageReceiptDigest != null || source.assistantId == conversation.id || source.delegationId.isBlank() ||
                    !com.henry.dalapp.agent.ResidentProfile.validName(source.assistantName) ||
                    incoming.put(source.delegationId, source.assistantId to conversation.id) != null) {
                    throw BackupFormatException("备份中的委托来源无效")
                }
                requireSafeFileName(source.assistantId)
            }
        }
        val handoffs = HashSet<String>()
        val receiptIds = HashSet<String>()
        for (conversation in payload.conversations) {
            val cards = conversation.assistant.delegations
            val questions = conversation.messages.filter { it.role == MessageRole.USER && it.delegationSource == null }.associateBy { it.id }
            val returned = cards.filter { !it.status.active && it.id.isNotBlank() }.associateBy { delegationResultId(it.id) }
            for (message in conversation.backupMessages().filter { it.isDelegationEvent }) {
                val valid = if (message.isDelegationResume) message.validDelegationBoundary(questions) else {
                    val item = returned[message.id]
                    item != null && message.role == MessageRole.NOTICE && delegationResultMessage(item.handoff()).content == message.content
                }
                if (!valid) throw BackupFormatException("备份中的委托结果或续办记录无效")
            }
            if (cards.isEmpty()) continue
            val receipts = (DelegationReceipt.paired(conversation.messages) +
                conversation.replyVersions.values.asSequence().flatten().flatMap { DelegationReceipt.paired(it.messages) })
                .associateBy { it.messageId }
            for (item in cards) {
                // Returned work belongs to its issuer, even if the recipient has since been deleted.
                val participants = incoming[item.id]
                if (item.id.isBlank() || !handoffs.add(item.id) || item.ownerId != conversation.id ||
                    (participants != null && participants != (item.ownerId to item.targetId)) ||
                    item.targetId.isBlank() || item.targetId == conversation.id || item.detail.length > DelegationStore.MAX_DETAIL ||
                    !receiptIds.add(item.receiptId) || receipts[item.receiptId]?.matches(item) != true ||
                    item.images.any { it.kind != AttachmentKind.IMAGE || it.awaitingReview ||
                        it.localPath.isEmpty() && com.henry.dalapp.host.HostedId.parse(item.targetId) != null ||
                        item.status != DelegationStatus.SUCCEEDED }) {
                    throw BackupFormatException("备份中的委托记录与好友不匹配")
                }
            }
        }
    }

    private fun validateReplyVersions(conversations: List<ConversationBackupItem>) {
        val messageIds = HashSet<String>()
        val versionIds = HashSet<String>()
        for (conversation in conversations) {
            for (history in conversation.received) {
                if (history.firstOrNull()?.delegationSource == null || history.drop(1).any { it.role == MessageRole.USER } ||
                    history.any { it.id.isBlank() || !messageIds.add(it.id) }) throw BackupFormatException("备份中的好友通讯无效")
            }
            val questions = conversation.messages.filter { it.role == MessageRole.USER && it.delegationSource == null }
                .mapTo(HashSet()) { it.id }
            if (conversation.messages.any { it.id.isBlank() || !messageIds.add(it.id) }) {
                throw BackupFormatException("备份包含无效或重复的消息编号")
            }
            for ((questionId, versions) in conversation.replyVersions) {
                if (questionId !in questions || versions.isEmpty()) throw BackupFormatException("备份中的回复版本缺少原提问")
                for (version in versions) {
                    val messages = version.messages
                    if (version.id.isBlank() || !versionIds.add(version.id) || messages.isEmpty() ||
                        !messages.validVersionQuestion() ||
                        messages.any { it.id.isBlank() || !messageIds.add(it.id) }) {
                        throw BackupFormatException("备份中的回复版本无效")
                    }
                }
            }
        }
    }

    private fun readZipEntries(input: InputStream, password: String): MutableMap<String, ByteArray> {
        val files = LinkedHashMap<String, ByteArray>()
        var total = 0L
        var protection: BackupProtection? = null
        ZipInputStream(input).use { zis ->
            val buf = ByteArray(8192)
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) throw BackupFormatException("备份包含不支持的目录条目")
                val name = entry.name
                if (name.startsWith("/") || name.contains('\\') || name.split('/').any { it == ".." || it.isEmpty() }) {
                    throw BackupFormatException("非法备份路径：$name")
                }
                if (files.containsKey(name)) throw BackupFormatException("重复的备份条目：$name")
                val header = name == BackupProtection.HEADER
                if (header && (protection != null || files.isNotEmpty())) throw BackupFormatException("加密备份的文件头无效。")
                if (!header && protection == null && password.isNotEmpty()) throw BackupFormatException("这份备份没有加密，请留空密码。")
                val overhead = if (protection != null) BackupProtection.OVERHEAD else 0
                val limit = when {
                    header -> 16L
                    name.startsWith(DIR_ASSISTANT_PORTRAITS) -> PortraitRef.MAX_BYTES.toLong() + overhead
                    else -> MAX_ENTRY_BYTES + overhead
                }
                val out = ByteArrayOutputStream()
                var size = 0L
                while (true) {
                    val n = zis.read(buf)
                    if (n < 0) break
                    size += n
                    if (size > limit || total + size - overhead > MAX_TOTAL_BYTES) throw BackupFormatException("备份文件过大")
                    out.write(buf, 0, n)
                }
                if (header) {
                    if (password.isEmpty()) throw BackupFormatException("请输入导出时设置的备份密码。")
                    protection = BackupProtection(password, out.toByteArray())
                } else {
                    val data = out.toByteArray()
                    val plain = protection?.decrypt(name, data) ?: data
                    total += plain.size
                    files[name] = plain
                }
            }
        }
        return files
    }

    private fun requireSafeRelPath(raw: String): String {
        val parts = raw.split('/')
        if (raw.isBlank() || raw.any { it == '\\' || it.isISOControl() } || parts.any { it.isBlank() || it == "." || it == ".." }) {
            throw BackupFormatException("备份包含非法路径")
        }
        return raw
    }

    private fun requireSafeFileName(raw: String): String {
        if (raw.contains('/')) throw BackupFormatException("非法文件名：$raw")
        return requireSafeRelPath(raw)
    }

    internal fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private const val ENTRY_MANIFEST = "manifest.json"
    private const val ENTRY_CONVERSATIONS = "conversations.json"
    private const val ENTRY_GROUPS = "groups.json"
    private const val ENTRY_PROFILES = "profiles.json"
    private const val ENTRY_MCP = "mcp_servers.json"
    private const val ENTRY_SSH = "ssh_environments.json"
    private const val ENTRY_SETTINGS = "settings.json"
    private const val ENTRY_ASSISTANT_HOME = "assistant_home.json"
    private val REQUIRED_ENTRIES = setOf(ENTRY_CONVERSATIONS, ENTRY_PROFILES, ENTRY_MCP, ENTRY_SSH, ENTRY_SETTINGS, ENTRY_ASSISTANT_HOME)
    private const val DIR_ASSISTANT_MEMORIES = "assistant_memories/"
    private const val DIR_ASSISTANT_PORTRAITS = "assistant_portraits/"
    private const val DIR_SHARED_MEMORIES = "shared_memories/"
    private const val DIR_SKILLS = "skills/"
    private const val DIR_ATTACHMENTS = "attachments/"
}

class DalappBackupManager internal constructor(
    private val repo: DalappRepository,
) {
    suspend fun export(output: OutputStream, includeSecrets: Boolean, password: String = ""): BackupSummary = withContext(Dispatchers.IO) {
        DalappBackupCodec.write(repo.snapshotForBackup(includeSecrets), output, password)
    }

    /** Verify the archive before restore. A failed compensation is reported separately. */
    suspend fun import(input: InputStream, password: String = "", checkNewSkillId: (String) -> Unit): BackupSummary = withContext(Dispatchers.IO) {
        val payload = DalappBackupCodec.read(input, password)
        repo.restoreFromBackup(payload, checkNewSkillId)
        payload.summary()
    }
}
