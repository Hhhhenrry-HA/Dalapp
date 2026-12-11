package com.henry.dalapp.storage

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MarkdownSkillRepository
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.RequestLogEntry
import com.henry.dalapp.env.SshEnvironmentConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
) {
    private val writeMutex = Mutex()
    private val convDao = db.conversationDao()
    private val presetDao = db.modelPresetDao()
    private val logDao = db.requestLogDao()
    private val mcpDao = db.mcpServerDao()
    private val sshDao = db.sshEnvironmentDao()

    companion object {
        fun create(
            context: android.content.Context,
            memoryRoot: java.io.File,
            skillsRoot: java.io.File,
        ): DalappRepository {
            val db = DalappDatabase.build(context)
            val memoryRepo = MarkdownMemoryRepository(memoryRoot, db.memoryDao())
            val skillRepo = MarkdownSkillRepository(skillsRoot)
            val prefs = AppPreferencesStore(context)
            return DalappRepository(db, memoryRepo, skillRepo, prefs)
        }
    }

    fun observeConversations(): Flow<List<ConversationSummary>> =
        convDao.observeAll().map { list -> list.map { it.toSummary() } }

    fun observeMessages(conversationId: String): Flow<List<AgentMessage>> =
        convDao.observeMessages(conversationId).map { list -> list.map { it.toDomain() } }

    fun observePresets(): Flow<List<ModelPreset>> =
        presetDao.observeAll().map { list -> list.map { it.toDomain() } }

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
        convDao.deleteById(id)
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
        val entities = messages.mapIndexed { idx, msg -> msg.toEntity(conversationId, idx) }
        convDao.replaceMessages(conversationId, entities, System.currentTimeMillis())
    }

    suspend fun updateMessageTranslation(messageId: String, translation: String?) = writeMutex.withLock {
        convDao.updateTranslation(messageId, translation)
    }

    suspend fun savePreset(preset: ModelPreset) {
        presetDao.upsert(preset.copy(updatedAt = System.currentTimeMillis()).toEntity())
    }

    suspend fun deletePreset(id: String) {
        presetDao.deleteById(id)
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
}
