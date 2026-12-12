package com.henry.dalapp.storage

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MarkdownSkillRepository
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.RequestLogEntry
import com.henry.dalapp.agent.SkillMarkdownCodec
import com.henry.dalapp.env.SshEnvironmentConfig
import androidx.room.withTransaction
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

data class ConversationSummary(
    val id: String,
    val title: String,
    val presetId: String?,
    val reasoningLevel: ReasoningLevel,
    val approvalMode: ApprovalMode,
    val workspacePath: String,
    val pinned: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

data class UsageOverview(
    val totalRequests: Int,
    val totalPromptTokens: Long,
    val totalCompletionTokens: Long,
    val totalCachedTokens: Long,
    val totalReasoningTokens: Long,
) {
    val cacheHitRatio: Float
        get() = if (totalPromptTokens > 0L) (totalCachedTokens.toFloat() / totalPromptTokens.toFloat()).coerceIn(0f, 1f) else 0f
}

private fun ConversationEntity.toSummary(): ConversationSummary = ConversationSummary(
    id = id,
    title = title,
    presetId = presetId,
    reasoningLevel = runCatching { ReasoningLevel.valueOf(reasoningLevel) }.getOrDefault(ReasoningLevel.AUTO),
    approvalMode = runCatching { ApprovalMode.valueOf(approvalMode) }.getOrDefault(ApprovalMode.ASK),
    workspacePath = workspacePath,
    pinned = pinned,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

/**
 * 唯一会话与数据写入口：
 * 通过 writeMutex 串行化单会话消息追加/截断/删除，防止流式结束或并发切换时旧快照覆写新数据。
 */
class DalappRepository(
    private val db: DalappDatabase,
    val memoryRepo: MarkdownMemoryRepository,
    val skillRepo: MarkdownSkillRepository,
    val preferences: AppPreferencesStore,
    val attachmentStore: AttachmentStore,
) {
    private val writeMutex = Mutex()
    private val convDao = db.conversationDao()
    private val providerDao = db.providerProfileDao()
    private val logDao = db.requestLogDao()
    private val mcpDao = db.mcpServerDao()
    private val sshDao = db.sshEnvironmentDao()

    companion object {
        fun create(
            context: android.content.Context,
            memoryRoot: java.io.File,
            skillsRoot: java.io.File,
            attachmentsRoot: java.io.File,
        ): DalappRepository {
            val db = DalappDatabase.build(context)
            val memoryRepo = MarkdownMemoryRepository(memoryRoot, db.memoryDao())
            val skillRepo = MarkdownSkillRepository(skillsRoot)
            val prefs = AppPreferencesStore(context)
            return DalappRepository(db, memoryRepo, skillRepo, prefs, AttachmentStore(attachmentsRoot))
        }
    }

    fun observeConversations(): Flow<List<ConversationSummary>> =
        convDao.observeAll().map { list -> list.map { it.toSummary() } }

    fun observeMessages(conversationId: String): Flow<List<AgentMessage>> =
        convDao.observeMessages(conversationId).map { list -> list.map { it.toDomain() } }

    fun observeProviderProfiles(): Flow<List<ProviderProfile>> =
        combine(providerDao.observeProfiles(), providerDao.observeModels()) { profiles, models ->
            val modelsByProfile = models.groupBy { it.profileId }
            profiles.map { entity ->
                entity.toDomain(modelsByProfile[entity.id].orEmpty().map { it.toDomain() })
            }
        }

    fun observePresets(): Flow<List<ModelPreset>> =
        observeProviderProfiles().map { profiles -> profiles.flatMap { it.toPresets() } }

    suspend fun getProviderProfiles(): List<ProviderProfile> {
        val profiles = providerDao.getProfiles()
        val modelsByProfile = providerDao.getModels().groupBy { it.profileId }
        return profiles.map { entity ->
            entity.toDomain(modelsByProfile[entity.id].orEmpty().map { it.toDomain() })
        }
    }

    fun observeRequestLogs(): Flow<List<RequestLogEntry>> =
        logDao.observeRecent().map { list -> list.map { it.toDomain() } }

    fun observeMemories(): Flow<List<MemoryDocEntity>> =
        db.memoryDao().observeAll()

    fun observeUsageOverview(): Flow<UsageOverview> =
        logDao.observeRecent().map { rows ->
            UsageOverview(
                totalRequests = rows.size,
                totalPromptTokens = rows.sumOf { it.promptTokens.toLong() },
                totalCompletionTokens = rows.sumOf { it.completionTokens.toLong() },
                totalCachedTokens = rows.sumOf { it.cachedPromptTokens.toLong() },
                totalReasoningTokens = rows.sumOf { it.reasoningTokens.toLong() },
            )
        }

    suspend fun getConversation(id: String): ConversationSummary? = convDao.findById(id)?.toSummary()

    suspend fun getMessages(conversationId: String): List<AgentMessage> =
        convDao.getMessages(conversationId).map { it.toDomain() }

    suspend fun createConversation(
        title: String = "新对话",
        presetId: String? = null,
        reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
        approvalMode: ApprovalMode = ApprovalMode.ASK,
        workspacePath: String = "",
    ): ConversationSummary = writeMutex.withLock {
        val now = System.currentTimeMillis()
        val entity = ConversationEntity(
            id = UUID.randomUUID().toString(),
            title = title,
            presetId = presetId,
            reasoningLevel = reasoningLevel.name,
            approvalMode = approvalMode.name,
            workspacePath = workspacePath,
            createdAt = now,
            updatedAt = now,
        )
        convDao.upsert(entity)
        preferences.update { it.copy(lastConversationId = entity.id) }
        entity.toSummary()
    }

    suspend fun updateConversation(
        id: String,
        transform: (ConversationSummary) -> ConversationSummary,
    ): ConversationSummary? = writeMutex.withLock {
        val existing = convDao.findById(id)?.toSummary() ?: return@withLock null
        val next = transform(existing)
        convDao.upsert(
            ConversationEntity(
                id = next.id,
                title = next.title,
                presetId = next.presetId,
                reasoningLevel = next.reasoningLevel.name,
                approvalMode = next.approvalMode.name,
                workspacePath = next.workspacePath,
                pinned = next.pinned,
                createdAt = next.createdAt,
                updatedAt = System.currentTimeMillis(),
            ),
        )
        next
    }

    suspend fun deleteConversation(id: String) = writeMutex.withLock {
        val dropped = convDao.getMessages(id).flatMap { it.toDomain().attachments }
        convDao.deleteById(id)
        deleteUnreferencedAttachments(dropped)
    }

    suspend fun appendMessage(conversationId: String, message: AgentMessage) = writeMutex.withLock {
        // Guard: if conversation was deleted while a run was finishing, do NOT resurrect or orphan-insert
        if (convDao.findById(conversationId) == null) return@withLock
        val nextPos = convDao.maxPosition(conversationId) + 1
        convDao.upsertMessage(message.toEntity(conversationId, nextPos))
        convDao.touchConversation(conversationId, System.currentTimeMillis())
    }

    suspend fun replaceMessages(conversationId: String, messages: List<AgentMessage>) = writeMutex.withLock {
        if (convDao.findById(conversationId) == null) return@withLock
        val before = convDao.getMessages(conversationId).flatMap { it.toDomain().attachments }
        val entities = messages.mapIndexed { idx, msg -> msg.toEntity(conversationId, idx) }
        convDao.replaceMessages(conversationId, entities, System.currentTimeMillis())
        val kept = messages.flatMap { m -> m.attachments.map { it.localPath } }.toSet()
        deleteUnreferencedAttachments(before.filterNot { it.localPath in kept })
    }

    /** 附件文件随最后一条引用它的消息一起删除。文件名为随机 id，按名称计数引用即可。 */
    private suspend fun deleteUnreferencedAttachments(candidates: List<com.henry.dalapp.agent.MessageAttachment>) {
        for (att in candidates) {
            val file = attachmentStore.resolveOwned(att.localPath) ?: continue
            if (convDao.countAttachmentReferences(file.name) == 0) file.delete()
        }
    }

    suspend fun updateMessageTranslation(messageId: String, translation: String?) = writeMutex.withLock {
        convDao.updateTranslation(messageId, translation)
    }

    suspend fun saveProviderProfile(profile: ProviderProfile) {
        val stamped = profile.copy(updatedAt = System.currentTimeMillis())
        val modelEntities = stamped.models.mapIndexed { idx, m -> m.toEntity(stamped.id, idx) }
        providerDao.saveProfileWithModels(stamped.toEntity(), modelEntities)
    }

    suspend fun deleteProviderProfile(id: String) {
        providerDao.deleteProfileById(id)
    }

    suspend fun deleteProviderModel(modelId: String) {
        providerDao.deleteModelById(modelId)
    }

    suspend fun recordRequestLog(entry: RequestLogEntry) {
        logDao.insert(entry.toEntity())
        logDao.trimToLatest200()
    }

    suspend fun clearRequestLogs() {
        logDao.clearAll()
    }

    // ---- MCP Servers ----

    fun observeMcpServers(): Flow<List<McpServerConfig>> =
        mcpDao.observeAll().map { list -> list.map { it.toDomain() } }

    suspend fun saveMcpServer(server: McpServerConfig) {
        mcpDao.upsert(server.copy(updatedAt = System.currentTimeMillis()).toEntity())
    }

    suspend fun deleteMcpServer(id: String) {
        mcpDao.deleteById(id)
    }

    // ---- SSH Environments ----

    fun observeSshEnvironments(): Flow<List<SshEnvironmentConfig>> =
        sshDao.observeAll().map { list -> list.map { it.toDomain() } }

    suspend fun saveSshEnvironment(config: SshEnvironmentConfig) {
        sshDao.upsert(config.copy(updatedAt = System.currentTimeMillis()).toEntity())
    }

    suspend fun deleteSshEnvironment(id: String) {
        sshDao.deleteById(id)
    }

    // ---- Full-text message search & Verified Backup ----

    suspend fun searchMessages(query: String): List<MessageSearchHit> {
        val cleaned = query.trim()
        if (cleaned.isEmpty()) return emptyList()
        return convDao.searchMessagesByContent(escapeLike(cleaned))
    }

    private fun escapeLike(raw: String): String =
        raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    val backupManager: DalappBackupManager by lazy { DalappBackupManager(this) }

    internal suspend fun snapshotForBackup(includeSecrets: Boolean): DalappBackupPayload = writeMutex.withLock {
        val convs = convDao.getAll().map { c ->
            ConversationBackupItem(
                id = c.id,
                title = c.title,
                presetId = c.presetId,
                reasoningLevel = c.reasoningLevel,
                approvalMode = c.approvalMode,
                workspacePath = c.workspacePath,
                pinned = c.pinned,
                createdAt = c.createdAt,
                updatedAt = c.updatedAt,
                messages = convDao.getMessages(c.id).map { it.toDomain() },
            )
        }
        val attachments = LinkedHashMap<String, ByteArray>()
        for (msg in convs.flatMap { it.messages }) {
            for (att in msg.attachments) {
                val file = attachmentStore.resolveOwned(att.localPath) ?: continue
                attachments.getOrPut(file.name) { file.readBytes() }
            }
        }
        val memories = LinkedHashMap<String, String>()
        for (path in memoryRepo.listPaths()) {
            memoryRepo.readMemory(path)?.let { memories[path] = it }
        }
        DalappBackupPayload(
            conversations = convs,
            presets = getProviderProfiles().flatMap { it.toPresets() },
            mcpServers = mcpDao.getAll().map { it.toDomain() },
            sshEnvironments = sshDao.getAll().map { it.toDomain() },
            memories = memories,
            skills = skillRepo.listSkills().associate { it.id to SkillMarkdownCodec.format(it) },
            attachments = attachments,
            settings = preferences.current().forBackup(),
            includeSecrets = includeSecrets,
        )
    }

    /**
     * 合并式恢复：同 id 覆盖，本机多出的数据保留。
     * 备份不含密钥时，已有条目的密钥保持不变，不会被空值覆盖。
     *
     * 原子性：附件/记忆/技能文件先整体暂存再替换，随后写设置，最后在单个 Room 事务中写数据库。
     * 任一步失败时，已替换的文件与设置都回滚到恢复前；回滚本身失败抛 [RestoreIncompleteException]。
     */
    internal suspend fun restoreFromBackup(payload: DalappBackupPayload) = writeMutex.withLock {
        val files = StagedFileWrites()
        for ((name, bytes) in payload.attachments) files.put(attachmentStore.fileFor(name), bytes)
        val memoryRows = payload.memories.map { (path, body) ->
            val (file, row) = memoryRepo.prepareRestore(path, body)
            files.put(file, body.toByteArray(Charsets.UTF_8))
            row
        }
        for ((id, raw) in payload.skills) {
            val (file, text) = skillRepo.prepareSave(SkillMarkdownCodec.parse(id, raw))
            files.put(file, text.toByteArray(Charsets.UTF_8))
        }

        val settingsBefore = preferences.current()
        val applied = files.apply()
        var settingsWritten = false
        try {
            preferences.update { current -> mergeRestoredSettings(current, payload) }
            settingsWritten = true
            db.withTransaction { restoreRows(payload, memoryRows) }
        } catch (e: Throwable) {
            // 取消也要回滚完；回滚不可再被取消打断。
            withContext(NonCancellable) {
                var settingsRollbackFailure: Throwable? = null
                if (settingsWritten) {
                    try {
                        preferences.update { settingsBefore }
                    } catch (rollbackError: Throwable) {
                        settingsRollbackFailure = rollbackError
                    }
                }
                applied.rollback(e)
                if (settingsRollbackFailure != null) {
                    throw RestoreIncompleteException(e).apply { addSuppressed(settingsRollbackFailure) }
                }
            }
            throw e
        }
        applied.finish()
    }

    private fun mergeRestoredSettings(current: AppSettings, payload: DalappBackupPayload): AppSettings {
        val restored = payload.settings.copy(lastConversationId = current.lastConversationId)
        if (payload.includeSecrets) return restored
        return restored.copy(
            webSearch = restored.webSearch.copy(apiKey = current.webSearch.apiKey),
            imageGen = restored.imageGen.copy(apiKey = current.imageGen.apiKey),
        )
    }

    private suspend fun restoreRows(payload: DalappBackupPayload, memoryRows: List<MemoryDocEntity>) {
        for (item in payload.conversations) {
            convDao.upsert(
                ConversationEntity(
                    id = item.id,
                    title = item.title,
                    presetId = item.presetId,
                    reasoningLevel = item.reasoningLevel,
                    approvalMode = item.approvalMode,
                    workspacePath = item.workspacePath,
                    pinned = item.pinned,
                    createdAt = item.createdAt,
                    updatedAt = item.updatedAt,
                ),
            )
            val entities = item.messages.mapIndexed { idx, msg ->
                msg.copy(
                    attachments = msg.attachments.map { att ->
                        att.copy(localPath = attachmentStore.pathFor(java.io.File(att.localPath).name))
                    },
                ).toEntity(item.id, idx)
            }
            convDao.replaceMessages(item.id, entities, item.updatedAt)
        }
        val groupedProfiles = groupPresetsIntoProfiles(payload.presets)
        for (profile in groupedProfiles) {
            val existingProfile = providerDao.findProfileById(profile.id)
            val resolvedKey = if (payload.includeSecrets || existingProfile == null) {
                profile.apiKey
            } else {
                SecretCipher.decrypt(existingProfile.apiKey)
            }
            val mergedProfile = profile.copy(apiKey = resolvedKey)
            providerDao.upsertProfile(mergedProfile.toEntity())
            val existingModels = providerDao.getModelsForProfile(mergedProfile.id)
            var nextSort = existingModels.maxOfOrNull { it.sortOrder }?.plus(1) ?: 0
            for (model in mergedProfile.models) {
                val existingModel = existingModels.firstOrNull { it.id == model.id }
                val order = existingModel?.sortOrder ?: nextSort++
                providerDao.upsertModel(model.toEntity(mergedProfile.id, order))
            }
        }
        for (mcp in payload.mcpServers) {
            val keep = if (payload.includeSecrets) null else mcpDao.findById(mcp.id)?.toDomain()
            mcpDao.upsert((keep?.let { mcp.copy(headers = it.headers) } ?: mcp).toEntity())
        }
        for (ssh in payload.sshEnvironments) {
            val keep = if (payload.includeSecrets) null else sshDao.findById(ssh.id)?.toDomain()
            val merged = keep?.let {
                ssh.copy(password = it.password, privateKeyPem = it.privateKeyPem, passphrase = it.passphrase)
            } ?: ssh
            sshDao.upsert(merged.toEntity())
        }
        val memoryDao = db.memoryDao()
        for (row in memoryRows) memoryDao.upsert(row)
    }

    internal fun groupPresetsIntoProfiles(presets: List<ModelPreset>): List<ProviderProfile> {
        val grouped = LinkedHashMap<String, MutableList<ModelPreset>>()
        for (preset in presets) {
            val key = preset.providerProfileId?.takeIf { it.isNotBlank() }
                ?: "${preset.provider.name}\u0000${preset.baseUrl.trim().trimEnd('/')}\u0000${preset.apiKey}"
            grouped.getOrPut(key) { ArrayList() }.add(preset)
        }
        return grouped.map { (_, items) ->
            val first = items.first()
            val profileId = first.providerProfileId?.takeIf { it.isNotBlank() }
                ?: UUID.nameUUIDFromBytes("${first.provider.name}|${first.baseUrl.trim().trimEnd('/')}".toByteArray()).toString()
            ProviderProfile(
                id = profileId,
                name = first.providerName.ifBlank { first.name.ifBlank { first.provider.label } },
                provider = first.provider,
                baseUrl = first.baseUrl,
                apiKey = first.apiKey,
                modelListAuth = first.modelListAuth,
                models = items.map { p ->
                    ProviderModel(
                        id = p.id,
                        modelId = p.model,
                        displayName = p.name.ifBlank { p.model },
                        contextLength = p.contextLength,
                        maxOutputTokens = p.maxOutputTokens,
                        supportsVision = p.supportsVision,
                        supportsReasoning = p.supportsReasoning,
                        supportsTools = p.supportsTools,
                        reasoningLevel = p.reasoningLevel,
                        temperature = p.temperature,
                    )
                },
                updatedAt = items.maxOfOrNull { it.updatedAt } ?: System.currentTimeMillis(),
            )
        }
    }
}

/** 聊天附件与生成图片的唯一落盘目录；备份/恢复只认此目录内的文件。 */
class AttachmentStore(val root: java.io.File) {
    init {
        if (!root.exists()) root.mkdirs()
    }

    fun pathFor(fileName: String): String = java.io.File(root, fileName).absolutePath

    fun resolveOwned(localPath: String): java.io.File? {
        val file = java.io.File(localPath).canonicalFile
        return file.takeIf { it.isFile && it.parentFile == root.canonicalFile }
    }

    /** 目录内文件名对应的目标文件；名称逃逸出目录时拒绝。 */
    fun fileFor(fileName: String): java.io.File {
        val target = java.io.File(root, fileName).canonicalFile
        require(target.parentFile == root.canonicalFile) { "Invalid attachment name: $fileName" }
        return target
    }
}
