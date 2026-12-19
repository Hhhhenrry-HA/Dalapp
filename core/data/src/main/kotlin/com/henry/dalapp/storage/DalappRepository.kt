package com.henry.dalapp.storage

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MarkdownSkillRepository
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.RequestLogEntry
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.agent.SkillMarkdownCodec
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolReceipts
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.tasks.RunStatus
import com.henry.dalapp.tasks.ScheduledTask
import com.henry.dalapp.tasks.TaskStore
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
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
    val isAssistant: Boolean = false,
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

private fun ConversationEntity.toSummary(isAssistant: Boolean = false): ConversationSummary = ConversationSummary(
    id = id,
    title = title,
    presetId = presetId,
    reasoningLevel = runCatching { ReasoningLevel.valueOf(reasoningLevel) }.getOrDefault(ReasoningLevel.AUTO),
    approvalMode = runCatching { ApprovalMode.valueOf(approvalMode) }.getOrDefault(ApprovalMode.ASK),
    workspacePath = workspacePath,
    pinned = pinned,
    createdAt = createdAt,
    updatedAt = updatedAt,
    isAssistant = isAssistant,
)

/**
 * 唯一会话与数据写入口：
 * 通过 writeMutex 串行化单会话消息追加/截断/删除，防止流式结束或并发切换时旧快照覆写新数据。
 */
class DalappRepository(
    private val db: DalappDatabase,
    internal val memoryRepo: MarkdownMemoryRepository,
    val skillRepo: MarkdownSkillRepository,
    val preferences: AppPreferencesStore,
    val attachmentStore: AttachmentStore,
) {
    private val writeMutex = Mutex()

    /** Skill edits and backup snapshots/restores share the same exclusion boundary. */
    internal suspend fun <T> editSkills(block: MarkdownSkillRepository.() -> T): T =
        withContext(kotlinx.coroutines.Dispatchers.IO) { writeMutex.withLock { skillRepo.block() } }
    private val convDao = db.conversationDao()
    private val versions = db.replyVersionDao()
    private val local = db.localChatDao()
    private val providerDao = db.providerProfileDao()
    private val logDao = db.requestLogDao()
    private val mcpDao = db.mcpServerDao()
    private val sshDao = db.sshEnvironmentDao()
    private val taskDao = db.taskDao()
    private val assistants = db.assistantDao()
    private val handoffDao = db.delegationDao()
    private val memoryDao = db.memoryDao()
    private val assistantMemory = java.util.concurrent.ConcurrentHashMap<String, MarkdownMemoryRepository>()
    private var assistantStorageOpened = false
    val taskStore: TaskStore = TaskStore(db, writeMutex)
    val delegations = DelegationStore(db, writeMutex)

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
        assistants.observeConversations().map { list -> list.map { it.conversation.toSummary(it.isAssistant) } }

    /** Bootstrap without claiming a historical conversation. Only a once-per-install copy of legacy data. */
    suspend fun ensureAssistant(): String = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            openAssistantMemory()
            assistants.all().firstOrNull()?.conversationId ?: run {
                val legacySettings = preferences.settings.first()
                if (assistants.home() != null) {
                    createAssistantLocked(ResidentProfile(), legacySettings.defaultPresetId)
                } else {
                    val old = legacySettings.residentProfile
                    memoryRepo.files.exclusive {
                        createAssistantLocked(old.copy(name = legacyAssistantName(old.name)), legacySettings.defaultPresetId,
                            seed = old.user to memoryRepo.snapshotLocked()).also { cleanLegacyAssistant() }
                    }
                }
            }
        }
    }

    suspend fun createAssistant(name: String, identity: String = "", soul: String = ""): String = withContext(Dispatchers.IO) {
        val profile = ResidentProfile(validateAssistantName(name), identity, soul)
        // Complete the legacy transition even when a caller uses create before app bootstrap.
        ensureAssistant()
        writeMutex.withLock { createAssistantLocked(profile, preferences.settings.first().defaultPresetId) }
    }

    private suspend fun openAssistantMemory() {
        if (!assistantStorageOpened) {
            val rows = assistants.all()
            memoryRepo.cleanUnusedRoots(rows.mapTo(HashSet()) { it.memoryKey })
            for (row in rows) assistantMemory[row.conversationId] = memoryRepo.forAssistant(row.memoryKey)
            assistantStorageOpened = true
        }
        if (assistants.home()?.legacyCleanupPending == true) memoryRepo.files.exclusive { cleanLegacyAssistant() }
    }

    /** Clear only after the default assistant and its full copy are durable; retry on next startup. */
    private suspend fun cleanLegacyAssistant() {
        val home = assistants.home()?.takeIf { it.legacyCleanupPending } ?: return
        memoryRepo.clearLegacyDocuments()
        preferences.update { it.withoutLegacyAssistant() }
        db.withTransaction {
            memoryDao.deleteScope("")
            assistants.saveHome(home.copy(legacyCleanupPending = false))
        }
    }

    private fun AppSettings.withoutLegacyAssistant(): AppSettings =
        copy(assistantName = ResidentProfile.DEFAULT_NAME, assistantIdentity = "", personaPrompt = "", userProfile = "")

    private suspend fun createAssistantLocked(profile: ResidentProfile, presetId: String?,
                                              seed: Pair<String, Map<String, String>>? = null): String {
        val id = UUID.randomUUID().toString()
        val row = AssistantRow(id, profile.identity, profile.soul, UUID.randomUUID().toString())
        val workspace = memoryRepo.forAssistant(row.memoryKey)
        val files = StagedFileWrites()
        val memoryRows = stageMemory(files, workspace, seed?.second.orEmpty())
        // Do not lose the mapping if cancellation arrives just after the Room commit.
        withContext(NonCancellable) {
            val applied = files.apply()
            try {
                db.withTransaction {
                    convDao.upsert(ConversationEntity(id = id, title = profile.name, presetId = presetId))
                    assistants.insert(row)
                    if (seed != null) {
                        assistants.saveHome(AssistantHomeRow(user = seed.first, seededId = id, legacyCleanupPending = true))
                        local.draft("")?.let { draft ->
                            local.save(draft.copy(owner = id))
                            local.clearDraft("")
                        }
                    }
                    memoryDao.applyDocumentChanges(memoryRows.map { it.path }, memoryRows, workspace.scope)
                }
            } catch (error: Throwable) {
                applied.rollback(error)
                workspace.retire()
                throw error
            }
            assistantMemory[id] = workspace
            applied.finish()
        }
        return id
    }

    suspend fun profileFor(owner: String): ResidentProfile =
        checkNotNull(assistants.profile(owner)) { "Assistant does not exist" }.profile()

    fun observeProfile(owner: String): Flow<ResidentProfile> = assistants.observeProfile(owner).map {
        checkNotNull(it) { "Assistant does not exist" }.profile()
    }

    suspend fun replaceProfile(owner: String, expected: ResidentProfile, replacement: ResidentProfile): Boolean = writeMutex.withLock {
        db.withTransaction {
            val current = assistants.profile(owner) ?: return@withTransaction false
            if (current.profile() != expected) return@withTransaction false
            val nextName = validateAssistantName(replacement.name)
            val row = checkNotNull(assistants.find(owner))
            val conversation = checkNotNull(convDao.findById(owner))
            if (nextName != current.name) convDao.upsert(conversation.copy(title = nextName))
            if (current.identity != replacement.identity || current.soul != replacement.soul) {
                assistants.update(row.copy(identity = replacement.identity, soul = replacement.soul))
            }
            if (current.user != replacement.user) assistants.saveHome(checkNotNull(assistants.home()).copy(user = replacement.user))
            true
        }
    }

    fun memoryFor(owner: String): MarkdownMemoryRepository =
        checkNotNull(assistantMemory[owner]) { "Assistant workspace is unavailable" }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeMemories(owner: String): Flow<List<MemoryDocEntity>> =
        assistants.observeMemoryKey(owner).flatMapLatest { key ->
            if (key == null) flowOf(emptyList()) else memoryDao.observeAll(key)
        }

    private fun legacyAssistantName(name: String) = name.filterNot(Char::isISOControl).trim().take(ResidentProfile.MAX_NAME_LENGTH)
        .ifBlank { ResidentProfile.DEFAULT_NAME }

    private suspend fun stageMemory(files: StagedFileWrites, workspace: MarkdownMemoryRepository,
                                    documents: Map<String, String>): List<MemoryDocEntity> = documents.map { (path, body) ->
        val (file, row) = workspace.prepareRestore(path, body)
        files.put(file, body.encodeToByteArray())
        row
    }

    fun observeMessages(conversationId: String): Flow<List<AgentMessage>> =
        convDao.observeMessages(conversationId).map { list -> list.map { it.toDomain() } }

    fun observeReplyVersions(conversationId: String): Flow<Map<String, List<ReplyVersion>>> =
        versions.observe(conversationId).map { it.historyByQuestion() }

    fun observeRegenerationDraft(conversationId: String): Flow<RegenerationDraft?> =
        versions.observe(conversationId).map { it.asDraft() }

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

    internal fun observeMemories(): Flow<List<MemoryDocEntity>> =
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

    suspend fun getConversation(id: String): ConversationSummary? =
        assistants.conversation(id)?.let { it.conversation.toSummary(it.isAssistant) }

    suspend fun getMessages(conversationId: String): List<AgentMessage> =
        convDao.getMessages(conversationId).map { it.toDomain() }

    suspend fun loadDrafts() = local.drafts().map { it.decode() }
    suspend fun loadReadingMarks() = local.positions()

    suspend fun saveReadingMark(mark: ReadingMark) = writeMutex.withLock {
        if (convDao.findById(mark.owner) != null) local.save(mark)
    }

    suspend fun saveDraft(draft: LocalDraft) = writeMutex.withLock {
        if (draft.owner != null && convDao.findById(draft.owner) == null) return@withLock
        val old = local.draft(draft.owner.orEmpty())?.decode()
        if (draft.text.isEmpty() && draft.attachments.isEmpty()) local.clearDraft(draft.owner.orEmpty())
        else local.save(draft.row())
        deleteUnreferencedAttachments(old?.attachments.orEmpty() - draft.attachments.toSet())
    }

    class PendingSummary(val message: AgentMessage, history: List<AgentMessage>) {
        init { require(message.role == MessageRole.CHECKPOINT && history.isNotEmpty()) }
        internal val sourceIds = history.map { it.id }
    }

    class HistoryChanged : Exception()

    private suspend fun appendSummary(id: String, summary: PendingSummary) {
        if (convDao.getMessages(id).map { it.id } != summary.sourceIds || local.isRunning(id)) throw HistoryChanged()
        convDao.appendToHistory(id, summary.message.toEntity(id, 0))
    }

    suspend fun saveSummary(id: String, summary: PendingSummary) = writeMutex.withLock {
        db.withTransaction { appendSummary(id, summary) }
    }

    /** Only the active branch may commit a cut. Regeneration keeps its markers with the candidate. */
    suspend fun saveRunSummary(id: String, summary: PendingSummary) = writeMutex.withLock {
        db.withTransaction {
            if (!local.isRunning(id)) throw HistoryChanged()
            val history = convDao.getMessages(id)
            val draft = versions.draft(id)
            val ids = if (draft == null) history.map { it.id } else {
                val question = history.indexOfLast { it.id == draft.questionId }
                if (question < 0) throw HistoryChanged()
                history.take(question + 1).map { it.id } + versions.messages(draft.id).map { it.id }
            }
            if (ids != summary.sourceIds) throw HistoryChanged()
            if (draft == null) convDao.appendToHistory(id, summary.message.toEntity(id, 0))
            else appendVersionMessage(draft.id, summary.message)
        }
    }

    /** Once a previously unconfigured assistant has a conversation, another assistant's
     * model selection must not reroute this history. Bind in the question transaction. */
    private suspend fun bindAssistantPreset(id: String, presetId: String) {
        val row = checkNotNull(convDao.findById(id))
        if (row.presetId == null) convDao.upsert(row.copy(presetId = presetId))
        else check(row.presetId == presetId) { "Assistant model changed" }
    }

    /** Saving a question transfers its files from the editor to history in the same transaction. */
    suspend fun saveQuestion(
        conversationId: String?,
        question: AgentMessage,
        title: String,
        presetId: String,
        reasoning: ReasoningLevel,
        approval: ApprovalMode,
        workspacePath: String,
        checkpoint: PendingSummary? = null,
    ): String = writeMutex.withLock {
        require(checkpoint == null || conversationId != null)
        db.withTransaction {
            val id = conversationId ?: UUID.randomUUID().toString()
            if (conversationId != null) {
                check(!local.isRunning(id) && versions.draft(id) == null) { "Conversation already running" }
                if (assistants.find(id) != null) bindAssistantPreset(id, presetId)
                if (checkpoint != null) appendSummary(id, checkpoint)
                convDao.appendToHistory(id, question.toEntity(id, 0))
            } else {
                val parent = ConversationEntity(
                    id = id, title = title, presetId = presetId, reasoningLevel = reasoning.name,
                    approvalMode = approval.name, workspacePath = workspacePath,
                )
                convDao.startConversation(parent, listOf(question.toEntity(id, 0)))
            }
            local.clearDraft(conversationId.orEmpty())
            local.start(InflightRow(id))
            id
        }
    }

    /** Delegations and edited resubmissions leave the unsent composer draft and selection alone. */
    suspend fun appendAssistantQuestion(expected: ConversationSummary, question: AgentMessage, presetId: String): Unit = writeMutex.withLock {
        require(question.role == MessageRole.USER && expected.isAssistant)
        val id = expected.id
        db.withTransaction {
            val current = getConversation(id)
            check(current != null && current.isAssistant &&
                current.createdAt == expected.createdAt && current.title == expected.title &&
                current.presetId == expected.presetId && current.reasoningLevel == expected.reasoningLevel &&
                current.approvalMode == expected.approvalMode && current.workspacePath == expected.workspacePath) {
                "Assistant or configured execution settings changed"
            }
            check(!local.isRunning(id) && versions.draft(id) == null) { "Assistant already running" }
            bindAssistantPreset(id, presetId)
            convDao.appendToHistory(id, question.toEntity(id, 0))
            local.start(InflightRow(id))
        }
    }

    /** Append only this occurrence's question; the result inbox is independent of the chat editor. */
    suspend fun startTaskQuestion(
        task: ScheduledTask,
        runId: String,
        question: AgentMessage,
        reasoning: ReasoningLevel,
        workspacePath: String,
    ): String = writeMutex.withLock {
        require(question.role == MessageRole.USER)
        db.withTransaction {
            val plan = checkNotNull(taskDao.getTask(task.id))
            val run = checkNotNull(taskDao.getRun(runId))
            check(plan.revision == task.revision && run.taskId == task.id &&
                run.status == RunStatus.RUNNING && run.conversationId == null) { "Task occurrence cannot start a result conversation" }
            val spec = plan.task().spec
            check(spec.usesModel)
            val id = plan.conversationId ?: UUID.randomUUID().toString()
            if (plan.conversationId == null) {
                val parent = ConversationEntity(
                    id = id, title = spec.title, presetId = spec.presetId, reasoningLevel = reasoning.name,
                    approvalMode = spec.approval.name, workspacePath = workspacePath,
                )
                convDao.startConversation(parent, listOf(question.toEntity(id, 0)))
                taskDao.linkTask(task.id, id)
            } else {
                check(!local.isRunning(id) && versions.draft(id) == null)
                convDao.appendToHistory(id, question.toEntity(id, 0))
            }
            local.start(InflightRow(id))
            taskDao.linkRun(runId, id)
            id
        }
    }

    /** Park only between model requests, after the whole tool batch is durable. */
    suspend fun parkTask(runId: String, expected: List<AgentMessage>) = writeMutex.withLock {
        db.withTransaction {
            val run = checkNotNull(taskDao.getRun(runId))
            val id = checkNotNull(run.conversationId)
            check(run.status == RunStatus.RUNNING)
            val turn = convDao.latestTurn(id).map { it.toDomain() }
            // Model-only compaction records and loop hints are not part of the journal.
            check(turn.map { it.id } == expected.filterNot { it.role == MessageRole.CHECKPOINT }.map { it.id })
            val cursor = turn.batchCursor()
            check(cursor != run.cursor && local.finish(id) == 1)
            taskDao.update(run.copy(status = RunStatus.CONTINUING, cursor = cursor))
        }
    }

    suspend fun resumeTaskQuestion(runId: String, cursor: String): List<AgentMessage> = writeMutex.withLock {
        db.withTransaction {
            val run = checkNotNull(taskDao.getRun(runId))
            val id = checkNotNull(run.conversationId)
            check(run.status == RunStatus.RUNNING && run.cursor == cursor && !local.isRunning(id) && versions.draft(id) == null)
            val turn = convDao.latestTurn(id).map { it.toDomain() }
            check(turn.batchCursor() == cursor)
            local.start(InflightRow(id))
            turn
        }
    }

    private fun List<AgentMessage>.batchCursor(): String {
        check(firstOrNull()?.role == MessageRole.USER && lastOrNull()?.role == MessageRole.TOOL)
        val receipts = ToolReceipts(this)
        for (row in drop(1)) when (row.role) {
            MessageRole.ASSISTANT -> check(row.toolCalls.isNotEmpty() && row.toolCalls.size == receipts[row.id].size)
            MessageRole.TOOL -> check(receipts.isAttached(row) && when (row.toolStatus) {
                ToolOutcomeStatus.SUCCEEDED, ToolOutcomeStatus.FAILED,
                ToolOutcomeStatus.SKIPPED -> true
                else -> false
            })
            else -> error("Not a completed tool batch")
        }
        val identity = joinToString("\u0000") { it.id }
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest(identity.encodeToByteArray()))
    }

    suspend fun branchConversation(
        sourceId: String,
        questionId: String,
        editedText: String?,
        title: String,
    ): String = writeMutex.withLock {
        db.withTransaction {
            check(assistants.find(sourceId) == null) { "An assistant cannot branch into another conversation" }
            val source = checkNotNull(convDao.findById(sourceId))
            val branch = source.branchThrough(convDao.getMessages(sourceId), questionId, editedText, title)
            convDao.startConversation(branch.first, branch.second)
            local.start(InflightRow(branch.first.id))
            branch.first.id
        }
    }

    /** Reserve the latest turn and return the exact input history for its replacement run. */
    suspend fun beginRegeneration(
        conversationId: String,
        questionId: String,
        expectedReplyTailId: String,
    ): List<AgentMessage>? = writeMutex.withLock {
        db.withTransaction {
            if (local.isRunning(conversationId)) return@withTransaction null
            val history = convDao.getMessages(conversationId).map { it.toDomain() }
            val index = history.latestReplaceableQuestionIndex(AgentMessage::role) ?: return@withTransaction null
            if (history[index].id != questionId || history.last().id != expectedReplyTailId) return@withTransaction null
            val candidate = ReplyVersionRow(UUID.randomUUID().toString(), questionId, ReplyVersionRow.DRAFT)
            versions.insert(candidate)
            val boundary = history.subList(index + 1, history.size).rewindMarker()
            if (boundary != null) appendVersionMessage(candidate.id, boundary)
            local.start(InflightRow(conversationId))
            history.take(index + 1) + listOfNotNull(boundary)
        }
    }

    suspend fun checkpointReply(id: String, reply: AgentMessage) = writeMutex.withLock {
        local.checkpoint(id, reply.id, reply.content)
    }

    /** Append local delivery prelude messages to main history or the active regeneration draft. */
    suspend fun appendPrelude(conversationId: String, messages: List<AgentMessage>) = writeMutex.withLock {
        if (messages.isEmpty()) return@withLock
        db.withTransaction {
            if (convDao.findById(conversationId) == null) return@withTransaction
            val draft = versions.draft(conversationId)
            if (draft != null) {
                for (message in messages) appendVersionMessage(draft.id, message)
            } else {
                for (message in messages) convDao.appendToHistory(conversationId, message.toEntity(conversationId, 0))
            }
        }
    }

    /** A committed answer and the corresponding journal update are indivisible on process exit. */
    suspend fun commitReply(id: String, reply: AgentMessage) = writeMutex.withLock {
        db.withTransaction {
            val draft = versions.draft(id)
            if (draft != null) {
                if (reply.toolCalls.isEmpty()) {
                    promoteRegeneration(id, draft, reply)
                } else {
                    appendVersionMessage(draft.id, reply)
                    local.checkpoint(id, null, "")
                }
            } else {
                convDao.appendToHistory(id, reply.toEntity(id, 0))
                if (reply.toolCalls.isEmpty()) local.finish(id) else local.checkpoint(id, null, "")
            }
        }
    }

    /** Finish a normally completed run, promoting any regeneration draft concluded by a terminal tool. */
    suspend fun completeRun(id: String) = writeMutex.withLock {
        db.withTransaction {
            val draft = versions.draft(id)
            if (draft != null) {
                promoteRegeneration(id, draft, reply = null)
            } else {
                local.finish(id)
            }
        }
    }

    private suspend fun appendVersionMessage(versionId: String, message: AgentMessage) {
        versions.insertMessages(listOf(message.versionRow(versionId, versions.maxPosition(versionId) + 1)))
    }

    /** Keep the prior answer in the main transcript until a complete replacement exists. */
    private suspend fun promoteRegeneration(conversationId: String, draft: ReplyVersionRow, reply: AgentMessage?) {
        val history = convDao.getMessages(conversationId)
        val question = checkNotNull(history.lastOrNull { it.role == MessageRole.USER.name })
        check(question.id == draft.questionId)
        val superseded = ReplyVersionRow(UUID.randomUUID().toString(), question.id, ReplyVersionRow.SUPERSEDED)
        versions.insert(superseded)
        val oldSuffix = history.filter { it.position > question.position }
        versions.insertMessages(oldSuffix.mapIndexed { index, row -> row.toDomain().versionRow(superseded.id, index) })
        val updatedSuffix = versions.messages(draft.id).map { it.decode() } + listOfNotNull(reply)
        convDao.deleteFromPosition(conversationId, question.position + 1)
        convDao.insertMessages(updatedSuffix.mapIndexed { index, message -> message.toEntity(conversationId, question.position + 1 + index) })
        convDao.touchConversation(conversationId, System.currentTimeMillis())
        versions.delete(draft.id)
        local.finish(conversationId)
    }

    private suspend fun interruptRegeneration(draft: ReplyVersionRow, partial: AgentMessage?, notice: AgentMessage?) {
        val saved = versions.messages(draft.id)
        if (partial != null && saved.none { it.id == partial.id }) appendVersionMessage(draft.id, partial)
        if (notice != null) appendVersionMessage(draft.id, notice)
        if (saved.isEmpty() && partial == null && notice == null) {
            versions.delete(draft.id)
        } else {
            versions.updateState(draft.id, ReplyVersionRow.INTERRUPTED)
        }
    }

    suspend fun finishRun(id: String, partial: AgentMessage? = null, notice: AgentMessage? = null) = writeMutex.withLock {
        db.withTransaction {
            if (local.finish(id) == 0) return@withTransaction
            val retained = partial?.takeIf { it.isStreaming && (it.content.isNotBlank() || it.thoughts.isNotEmpty()) }
                ?.copy(isStreaming = false, toolCalls = emptyList())
            val draft = versions.draft(id)
            if (draft != null) {
                interruptRegeneration(draft, retained, notice)
            } else {
                if (retained != null) convDao.appendToHistory(id, retained.toEntity(id, 0))
                if (notice != null) convDao.appendToHistory(id, notice.toEntity(id, 0))
            }
        }
    }

    /** Called on cold start only. No request, approval or external operation is replayed. */
    suspend fun recoverInterruptedRuns(reason: String): List<String> = writeMutex.withLock {
        db.withTransaction {
            local.unfinished().map { row ->
                val id = row.owner
                val recovered = row.replyId?.takeIf { row.body.isNotBlank() }?.let {
                    AgentMessage(id = it, role = MessageRole.ASSISTANT, content = row.body)
                }
                val notice = AgentMessage(role = MessageRole.NOTICE, content = reason, isError = true)
                val draft = versions.draft(id)
                if (draft != null) {
                    interruptRegeneration(draft, recovered, notice)
                } else {
                    if (recovered != null) convDao.appendToHistory(id, recovered.toEntity(id, 0))
                    convDao.appendToHistory(id, notice.toEntity(id, 0))
                }
                local.finish(id)
                id
            }
        }
    }

    suspend fun updateConversation(
        id: String,
        transform: (ConversationSummary) -> ConversationSummary,
    ): ConversationSummary? = writeMutex.withLock {
        val existing = getConversation(id) ?: return@withLock null
        val next = transform(existing)
        require(next.id == existing.id && next.isAssistant == existing.isAssistant)
        val title = if (existing.isAssistant) validateAssistantName(next.title) else next.title
        if (existing.isAssistant && local.isRunning(id)) {
            check(next.presetId == existing.presetId && next.approvalMode == existing.approvalMode &&
                next.reasoningLevel == existing.reasoningLevel && next.workspacePath == existing.workspacePath) { "Assistant already running" }
        }
        convDao.upsert(
            ConversationEntity(
                id = next.id,
                title = title,
                presetId = next.presetId,
                reasoningLevel = next.reasoningLevel.name,
                approvalMode = next.approvalMode.name,
                workspacePath = next.workspacePath,
                pinned = next.pinned,
                createdAt = existing.createdAt,
                updatedAt = System.currentTimeMillis(),
            ),
        )
        getConversation(id)
    }

    suspend fun deleteConversation(id: String) = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val assistant = assistants.find(id)
            if (assistant != null) {
                if (delegations.involves(id)) throw HandoffInProgress()
                check(!local.isRunning(id)) { "Assistant already running" }
            }
            val remove: suspend () -> List<com.henry.dalapp.agent.MessageAttachment> = { deleteConversationLocked(id, assistant) }
            val dropped = if (assistant == null) remove() else {
                openAssistantMemory()
                val memory = memoryFor(id)
                memory.files.exclusive {
                    withContext(NonCancellable) {
                        memory.quarantine()
                        val files = try { remove() }
                        catch (error: Throwable) {
                            try { memory.undoQuarantine() }
                            catch (rollback: Exception) { throw RestoreIncompleteException(error).apply { addSuppressed(rollback) } }
                            throw error
                        }
                        assistantMemory.remove(id)
                        memory.retire()
                        files
                    }
                }
            }
            deleteUnreferencedAttachments(dropped)
        }
    }

    private suspend fun deleteConversationLocked(id: String, assistant: AssistantRow?): List<com.henry.dalapp.agent.MessageAttachment> {
        val archived = versions.get(id).mapNotNull { it.decode() }
        val dropped = convDao.getMessages(id).flatMap { it.toDomain().attachments } + archived.flatMap { it.attachments }
        val unsent = local.draft(id)?.decode()?.attachments.orEmpty()
        val delivered = handoffDao.owned(id).flatMap { it.model().images }
        db.withTransaction {
            local.clearDraft(id)
            local.clearPosition(id)
            local.finish(id)
            if (assistant != null) {
                taskStore.retireAssistant(id)
                assistants.home()?.takeIf { it.seededId == id }?.let { assistants.saveHome(it.copy(seededId = null)) }
                memoryDao.deleteScope(assistant.memoryKey)
            }
            convDao.deleteById(id)
        }
        return dropped + unsent + delivered
    }

    suspend fun appendMessage(conversationId: String, message: AgentMessage, handoff: Delegation? = null): Boolean = writeMutex.withLock {
        // Guard: if conversation was deleted while a run was finishing, do NOT resurrect or orphan-insert
        if (convDao.findById(conversationId) == null) return@withLock false
        db.withTransaction {
            val draft = versions.draft(conversationId)
            if (draft != null) {
                check(message.role == MessageRole.TOOL)
                appendVersionMessage(draft.id, message)
            } else {
                convDao.appendToHistory(conversationId, message.toEntity(conversationId, 0))
            }
            if (handoff != null) {
                val turn = if (draft == null) convDao.latestTurn(conversationId).map { it.toDomain() }
                    else versions.messages(draft.id).map { it.decode() }
                check(handoff.ownerId == conversationId && DelegationReceipt.paired(turn).any {
                    it.messageId == message.id && it.matches(handoff)
                })
                delegations.enqueue(handoff, message.id)
            }
            true
        }
    }

    class HandoffInProgress : IllegalStateException()

    suspend fun deleteMessage(conversationId: String, messageId: String) = writeMutex.withLock {
        if (assistants.find(conversationId) != null) check(!local.isRunning(conversationId)) { "Assistant already running" }
        val history = convDao.getMessages(conversationId)
        val targetIndex = history.indexOfFirst { it.id == messageId }
        if (targetIndex < 0) return@withLock
        val target = history[targetIndex]
        val domainHistory = history.map { it.toDomain() }
        val pairedIds = mutableSetOf<String>()
        val targetPrelude = com.henry.dalapp.agent.DeliverResponseProtocol.findPreludeContaining(domainHistory, messageId)
        if (targetPrelude != null) {
            pairedIds.addAll(targetPrelude.ids)
        } else if (target.role == MessageRole.ASSISTANT.name) {
            val receipts = ToolReceipts(domainHistory)
            receipts[messageId].values.mapTo(pairedIds) { it.id }
            val precedingPrelude = if (targetIndex >= 4) {
                com.henry.dalapp.agent.DeliverResponseProtocol.matchPreludeAt(domainHistory, targetIndex - 4)
            } else null
            if (precedingPrelude != null) {
                val tailAssistant = domainHistory.drop(targetIndex + 1)
                    .takeWhile { it.role != MessageRole.USER && it.role != MessageRole.CHECKPOINT }
                    .any { it.role == MessageRole.ASSISTANT }
                if (!tailAssistant) pairedIds.addAll(precedingPrelude.ids)
            }
        }
        if (versions.draft(conversationId) != null) return@withLock
        val removed = history.filter {
            it.id == messageId || it.id in pairedIds ||
                (it.position > target.position && it.role == MessageRole.CHECKPOINT.name && target.role != MessageRole.NOTICE.name)
        }
        val archived = if (target.role == MessageRole.USER.name) {
            versions.get(conversationId).filter { it.questionId == target.id }.mapNotNull { it.decode() }
        } else emptyList()
        val removedIds = removed.mapTo(hashSetOf()) { it.id }
        archived.mapTo(removedIds) { it.id }
        val cards = handoffDao.owned(conversationId).filter { it.receiptId in removedIds }
        if (cards.any { it.status.active }) throw HandoffInProgress()
        db.withTransaction {
            for (card in cards) handoffDao.remove(conversationId, card.id)
            convDao.deleteMessages(conversationId, removed.map { it.id })
            convDao.touchConversation(conversationId, System.currentTimeMillis())
        }
        deleteUnreferencedAttachments(removed.flatMap { it.toDomain().attachments } + archived.flatMap { it.attachments } +
            cards.flatMap { it.model().images })
    }

    /** 附件文件随最后一条引用它的消息一起删除。文件名为随机 id，按名称计数引用即可。 */
    private suspend fun deleteUnreferencedAttachments(candidates: List<com.henry.dalapp.agent.MessageAttachment>) {
        for (att in candidates) {
            val file = attachmentStore.resolveOwned(att.localPath) ?: continue
            if (convDao.countAttachmentReferences(file.name) == 0 && versions.countAttachmentReferences(file.name) == 0 &&
                local.countFileReferences(file.name) == 0 && handoffDao.countImageReferences(file.name) == 0) file.delete()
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

    // Admission and edits are serialized with backup restore. A lease spans preparation, approval
    // and execution, but no database or file lock is held while waiting for a person or network.
    // Each turn owns a connection. Turns on the same device serialize file transactions only,
    // and the configuration stays protected until the last connection closes.
    private class SshUsers(val files: Mutex = Mutex(), var count: Int = 0)
    private val sshInUse = java.util.concurrent.ConcurrentHashMap<String, SshUsers>()

    internal suspend fun hostProfiles() = db.withTransaction { getProviderProfiles() }
    internal fun hostUser() = assistants.observeHomeUser()

    internal suspend fun <T> useHostConnection(expected: SshEnvironmentConfig, block: suspend () -> T): T {
        writeMutex.withLock {
            check(sshDao.findById(expected.id)?.toDomain() == expected)
            sshInUse.compute(expected.id) { _, old -> (old ?: SshUsers()).also { it.count++ } }
        }
        return try { block() } finally { releaseAssistantSsh(expected.id) }
    }

    internal suspend fun reserveAssistantSsh(expected: SshEnvironmentConfig): Mutex? = writeMutex.withLock {
        if (!expected.assistantAllowed || sshDao.findById(expected.id)?.toDomain() != expected) return@withLock null
        checkNotNull(sshInUse.compute(expected.id) { _, old -> (old ?: SshUsers()).also { it.count++ } }).files
    }

    internal fun releaseAssistantSsh(id: String) {
        sshInUse.compute(id) { _, current ->
            val users = checkNotNull(current)
            users.count--
            users.takeIf { it.count > 0 }
        }
    }

    class SshEditConflict : IllegalStateException()

    suspend fun saveSshEnvironment(config: SshEnvironmentConfig, original: SshEnvironmentConfig?): Boolean = writeMutex.withLock {
        if (sshInUse.containsKey(config.id)) return@withLock false
        require(config.id.isNotBlank() && config.id != com.henry.dalapp.env.LOCAL_WORKSPACE_ID)
        // A draft opened before a restore, deletion or revocation cannot resurrect consent.
        if (sshDao.findById(config.id)?.toDomain() != original) throw SshEditConflict()
        sshDao.upsert(config.copy(updatedAt = System.currentTimeMillis()).toEntity())
        true
    }

    suspend fun deleteSshEnvironment(id: String): Boolean = writeMutex.withLock {
        if (sshInUse.containsKey(id)) return@withLock false
        sshDao.deleteById(id)
        preferences.update { if (it.activeEnvironmentId == id) it.copy(activeEnvironmentId = null) else it }
        true
    }

    // ---- Full-text message search & Verified Backup ----

    suspend fun searchMessages(query: String): List<MessageSearchHit> = findConversationMessages(db, query)

    val backupManager: DalappBackupManager by lazy { DalappBackupManager(this) }

    internal suspend fun snapshotForBackup(includeSecrets: Boolean): DalappBackupPayload = withContext(Dispatchers.IO) {
      writeMutex.withLock {
        openAssistantMemory()
        val assistantRows = assistants.all().associateBy { it.conversationId }
        val handoffs = handoffDao.all().groupBy({ it.ownerId }, { it.model().archived() })
        val running = local.unfinished().associateBy { it.owner }
        val convs = convDao.getAll().map { c ->
            val entries = versions.get(c.id)
            val archive = entries.historyByQuestion().toMutableMap()
            val candidate = entries.asDraft()
            if (candidate != null) {
                val journal = running[c.id]
                val recovered = journal?.replyId?.takeIf { journal.body.isNotBlank() }?.let {
                    AgentMessage(id = it, role = MessageRole.ASSISTANT, content = journal.body)
                }
                val attempted = candidate.messages + listOfNotNull(recovered)
                if (attempted.isNotEmpty()) {
                    val draftId = entries.first { it.state == ReplyVersionRow.DRAFT }.versionId
                    archive[candidate.questionId] = listOf(ReplyVersion(draftId, attempted, interrupted = true)) +
                        archive[candidate.questionId].orEmpty()
                }
            }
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
                replyVersions = archive,
                assistant = assistantRows[c.id]?.let { AssistantBackupProfile(it.identity, it.soul, handoffs[c.id].orEmpty()) },
            )
        }
        val attachments = LinkedHashMap<String, ByteArray>()
        for (conversation in convs) {
            val allMessages = conversation.messages.asSequence() +
                conversation.replyVersions.values.asSequence().flatten().flatMap { it.messages.asSequence() }
            val images = conversation.assistant?.delegations.orEmpty().asSequence().flatMap { it.images.asSequence() }
            for (att in allMessages.flatMap { it.attachments.asSequence() } + images) {
                val file = attachmentStore.resolveOwned(att.localPath) ?: continue
                attachments.getOrPut(file.name) { file.readBytes() }
            }
        }
        val memories = memoryRepo.snapshot()
        val privateMemories = assistantRows.keys.associateWith { memoryFor(it).snapshot() }
        val home = assistants.home()
        val settings = preferences.current().forBackup().let { if (home == null) it else it.withoutLegacyAssistant() }
        DalappBackupPayload(
            conversations = convs,
            presets = getProviderProfiles().flatMap { it.toPresets() },
            mcpServers = mcpDao.getAll().map { it.toDomain() },
            sshEnvironments = sshDao.getAll().map { it.toDomain() },
            memories = memories,
            skills = skillRepo.listSkills().associate { it.id to SkillMarkdownCodec.format(it) },
            attachments = attachments,
            settings = settings.copy(userProfile = home?.user ?: settings.userProfile),
            includeSecrets = includeSecrets,
            assistantMemories = privateMemories,
            assistantHome = home?.let { AssistantBackupHome(it.seededId) },
        )
      }
    }

    /**
     * 合并式恢复：同 id 覆盖，本机多出的数据保留。
     * 备份不含密钥时，仅为目的地址未变的条目保留本机凭据。
     *
     * 原子性：附件/记忆/技能文件先整体暂存再替换，随后写设置，最后在单个 Room 事务中写数据库。
     * 任一步失败时，已替换的文件与设置都回滚到恢复前；回滚本身失败抛 [RestoreIncompleteException]。
     */
    internal suspend fun restoreFromBackup(payload: DalappBackupPayload): Unit = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            check(payload.sshEnvironments.none { sshInUse.containsKey(it.id) }) { "有正在使用的 SSH 工作区，请先停止相关任务。" }
            DalappBackupCodec.validateAssistants(payload)
            openAssistantMemory()
            val home = assistants.home()
            // Old archives hold only the former singleton's data. Never infer its owner from a title.
            val legacyDefault = if (payload.legacyAssistantBackup && home != null) {
                home.seededId?.let { assistants.find(it) } ?: AssistantRow(
                    UUID.randomUUID().toString(), "", "", UUID.randomUUID().toString(),
                )
            } else null
            val workspaces = LinkedHashMap<String, MarkdownMemoryRepository>()
            for (item in payload.conversations) {
                check(!local.isRunning(item.id)) { "Conversation already running" }
                val current = getConversation(item.id)
                if (current != null && current.isAssistant != (item.assistant != null)) {
                    throw BackupFormatException("Assistant ownership conflicts with local conversation")
                }
                if (item.assistant != null) {
                    workspaces[item.id] = assistantMemory[item.id] ?: memoryRepo.forAssistant(UUID.randomUUID().toString())
                }
            }
            if (legacyDefault != null) {
                check(!local.isRunning(legacyDefault.conversationId)) { "Assistant already running" }
                workspaces[legacyDefault.conversationId] = assistantMemory[legacyDefault.conversationId]
                    ?: memoryRepo.forAssistant(legacyDefault.memoryKey)
            }
            withMemoryLocks((listOf(memoryRepo) + workspaces.values).iterator()) {
                withContext(NonCancellable) { restoreLocked(payload, workspaces, home, legacyDefault) }
            }
        }
    }

    private suspend fun withMemoryLocks(spaces: Iterator<MarkdownMemoryRepository>, action: suspend () -> Unit) {
        if (!spaces.hasNext()) action() else spaces.next().files.exclusive { withMemoryLocks(spaces, action) }
    }

    private suspend fun restoreLocked(payload: DalappBackupPayload,
                                      workspaces: Map<String, MarkdownMemoryRepository>,
                                      home: AssistantHomeRow?, legacyDefault: AssistantRow?) {
        val files = StagedFileWrites()
        for ((name, bytes) in payload.attachments) files.put(attachmentStore.fileFor(name), bytes)
        val hasAssistantHome = home != null || payload.assistantHome != null || workspaces.isNotEmpty()
        val memoryRows = stageMemory(files, memoryRepo, if (home != null && payload.legacyAssistantBackup) emptyMap() else payload.memories)
        val privateRows = workspaces.mapValues { (id, memory) ->
            stageMemory(files, memory, if (legacyDefault?.conversationId == id) payload.memories
                else payload.assistantMemories[id].orEmpty())
        }
        for ((id, raw) in payload.skills) {
            val (file, text) = skillRepo.prepareSave(SkillMarkdownCodec.parse(id, raw))
            files.put(file, text.toByteArray(Charsets.UTF_8))
        }

        val settingsBefore = preferences.current()
        val applied = files.apply()
        var settingsWritten = false
        try {
            preferences.update { current ->
                mergeRestoredSettings(current, payload).let { if (hasAssistantHome) it.withoutLegacyAssistant() else it }
            }
            settingsWritten = true
            db.withTransaction {
                restoreRows(payload, memoryRows, workspaces)
                for ((id, rows) in privateRows) {
                    memoryDao.applyDocumentChanges(rows.map { it.path }, rows, workspaces.getValue(id).scope)
                }
                if (legacyDefault != null) {
                    val old = payload.settings.residentProfile
                    val id = legacyDefault.conversationId
                    val conversation = convDao.findById(id) ?: ConversationEntity(id, legacyAssistantName(old.name))
                    convDao.upsert(conversation.copy(title = legacyAssistantName(old.name), presetId = payload.settings.defaultPresetId))
                    assistants.update(legacyDefault.copy(identity = old.identity, soul = old.soul))
                }
                if (hasAssistantHome) {
                    val seededId = if (home != null) legacyDefault?.conversationId ?: home.seededId
                        else payload.assistantHome?.legacyDefaultId?.takeIf { it in workspaces }
                    assistants.saveHome(AssistantHomeRow(user = payload.settings.userProfile, seededId = seededId))
                }
            }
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
        assistantMemory.putAll(workspaces)
        applied.finish()
    }

    internal fun mergeRestoredSettings(current: AppSettings, payload: DalappBackupPayload): AppSettings {
        val restored = payload.settings.copy(lastConversationId = current.lastConversationId)
        if (payload.includeSecrets) return restored
        return restored.copy(
            webSearch = restored.webSearch.preserveSecretsFrom(current.webSearch),
            imageGen = restored.imageGen.preserveSecretsFrom(current.imageGen),
        )
    }

    private suspend fun restoreRows(payload: DalappBackupPayload, memoryRows: List<MemoryDocEntity>,
                                    workspaces: Map<String, MarkdownMemoryRepository>) {
        val readingMarks = local.positions().associateBy { it.owner }
        for (item in payload.conversations) {
            // An imported transcript is not the locally owned task inbox, even if its id matches.
            taskDao.detachTaskConversation(item.id)
            taskDao.detachRunConversation(item.id)
            handoffDao.forget(item.id)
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
            item.assistant?.let {
                assistants.update(AssistantRow(item.id, it.identity, it.soul, workspaces.getValue(item.id).scope))
            }
            fun remap(att: MessageAttachment) = att.copy(localPath = attachmentStore.fileFor(java.io.File(att.localPath).name).path)
            for (handoff in item.assistant?.delegations.orEmpty()) {
                handoffDao.insert(handoff.archived().copy(images = handoff.images.map(::remap)).row())
            }
            fun remapAttachments(msg: AgentMessage) = msg.copy(
                attachments = msg.attachments.map(::remap),
                isStreaming = false,
            )
            val entities = item.messages.mapIndexed { idx, msg -> remapAttachments(msg).toEntity(item.id, idx) }
            convDao.replaceMessages(item.id, entities, item.updatedAt)
            val questionIds = item.messages.filter { it.role == MessageRole.USER }.mapTo(HashSet()) { it.id }
            for ((questionId, archived) in item.replyVersions) {
                check(questionId in questionIds)
                // Insert oldest first so the read order is preserved after a backup round trip.
                for (version in archived.asReversed()) {
                    val state = if (version.interrupted) ReplyVersionRow.INTERRUPTED else ReplyVersionRow.SUPERSEDED
                    versions.insert(ReplyVersionRow(version.id, questionId, state))
                    versions.insertMessages(version.messages.mapIndexed { index, message ->
                        remapAttachments(message).versionRow(version.id, index)
                    })
                }
            }
            val mark = readingMarks[item.id]
            if (mark != null) {
                val index = entities.indexOfFirst { it.id == mark.messageId }
                if (index < 0) {
                    local.clearPosition(item.id)
                } else {
                    val seenId = mark.seenId?.takeIf { id -> entities.any { it.id == id } }
                    local.save(mark.copy(itemIndex = index, seenId = seenId, seenLength = if (seenId == null) 0 else mark.seenLength))
                }
            }
            local.finish(item.id)
        }

        val groupedProfiles = groupPresetsIntoProfiles(payload.presets)
        for (profile in groupedProfiles) {
            val existingProfile = providerDao.findProfileById(profile.id)
            val resolvedKey = when {
                payload.includeSecrets -> profile.apiKey
                existingProfile?.provider == profile.provider.name && existingProfile.baseUrl == profile.baseUrl ->
                    SecretCipher.decrypt(existingProfile.apiKey)
                else -> ""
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
            val restored = if (payload.includeSecrets) mcp else {
                val keep = mcpDao.findById(mcp.id)?.toDomain()?.takeIf { it.url == mcp.url }
                mcp.copy(headers = keep?.headers.orEmpty())
            }
            mcpDao.upsert(restored.toEntity())
        }
        for (ssh in payload.sshEnvironments) {
            val restored = if (payload.includeSecrets) ssh else {
                val keep = sshDao.findById(ssh.id)?.toDomain()?.takeIf {
                    it.host == ssh.host && it.port == ssh.port && it.username == ssh.username && it.authType == ssh.authType
                }
                ssh.copy(password = keep?.password.orEmpty(), privateKeyPem = keep?.privateKeyPem.orEmpty(),
                    passphrase = keep?.passphrase.orEmpty())
            }
            sshDao.upsert(restored.copy(assistantHostKey = null).toEntity())
        }
        db.memoryDao().applyDocumentChanges(memoryRows.map { it.path }, memoryRows)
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
