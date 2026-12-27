package com.henry.dalapp.storage

import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MarkdownSkillRepository
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.RequestLogEntry
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.agent.SkillMarkdownCodec
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReplyContinuation
import com.henry.dalapp.agent.replyContinuation
import com.henry.dalapp.agent.containsArchivedWork
import com.henry.dalapp.agent.containsInterruptedAttempt
import com.henry.dalapp.agent.rewindMarker
import com.henry.dalapp.agent.ToolReceipts
import com.henry.dalapp.agent.TurnConclusion
import com.henry.dalapp.agent.delegationContinuationMessage
import com.henry.dalapp.agent.delegationResultId
import com.henry.dalapp.agent.delegationResultMessage
import com.henry.dalapp.agent.isDelegationEvent
import com.henry.dalapp.agent.releaseMedia
import com.henry.dalapp.agent.validExpression
import com.henry.dalapp.agent.withoutDelegationQuestion
import com.henry.dalapp.env.CommandSession
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.tasks.TaskCursor
import com.henry.dalapp.tasks.TaskOutputs
import com.henry.dalapp.tasks.canResumeTask
import com.henry.dalapp.tasks.RunStatus
import com.henry.dalapp.tasks.ScheduledTask
import com.henry.dalapp.tasks.TaskStore
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import java.util.UUID

data class ConversationSummary(
    val id: String,
    val title: String,
    val presetId: String?,
    val reasoningLevel: ReasoningLevel,
    val approvalMode: ApprovalMode,
    val createdAt: Long,
    val updatedAt: Long,
    val isAssistant: Boolean,
    val hostSshId: String? = null,
    internal val journalHomeKey: String? = null,
    internal val hostModelGrant: com.henry.dalapp.host.HostModelGrant? = null,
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

private fun ConversationEntity.toSummary(isAssistant: Boolean): ConversationSummary = ConversationSummary(
    id = id,
    title = title,
    presetId = presetId,
    reasoningLevel = runCatching { ReasoningLevel.valueOf(reasoningLevel) }.getOrDefault(ReasoningLevel.AUTO),
    approvalMode = runCatching { ApprovalMode.valueOf(approvalMode) }.getOrDefault(ApprovalMode.ASK),
    journalHomeKey = journalHomeKey,
    createdAt = createdAt,
    updatedAt = updatedAt,
    isAssistant = isAssistant,
)

/**
 * 唯一会话与数据写入口：
 * 通过 writeMutex 串行化单会话消息追加/截断/删除，防止流式结束或并发切换时旧快照覆写新数据。
 */
class DalappRepository internal constructor(
    databases: LocalDatabases,
    private val memoryRepo: AssistantDirectories,
    skillsRoot: java.io.File,
    val preferences: AppPreferencesStore,
    val attachmentStore: AttachmentStore,
    taskOutputRoot: java.io.File = attachmentStore.root.resolveSibling("task-output"),
    // Called under the affected workspace locks before deleting or restoring those owners.
    private val revokeWorkspaceAccess: (Set<String>) -> Unit = {},
    private val onChatHistoryImported: suspend (Set<String>) -> Unit = {},
) {
    private val db = databases.main
    private val services = databases.services
    internal val skillRepo by lazy { MarkdownSkillRepository(skillsRoot) }
    private val skillDocuments by lazy { MutableStateFlow(skillRepo.listSkills()) }
    internal val committedSkills by lazy { skillDocuments.asStateFlow() }
    private val writeMutex = Mutex()

    /** Edits and backup restores publish the committed catalogue under the same write lock. */
    internal suspend fun <T> editSkills(block: MarkdownSkillRepository.() -> T): T = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val documents = skillDocuments
            skillRepo.block().also { documents.value = skillRepo.listSkills() }
        }
    }
    private val convDao = db.conversationDao()
    private val versions = db.replyVersionDao()
    private val local = db.localChatDao()
    private val attachmentCleanup = AttachmentCleanup(attachmentStore, db.attachmentCleanupDao())
    private val providerDao = services.providerProfileDao()
    private val logDao = db.requestLogDao()
    private val mcpDao = services.mcpServerDao()
    private val sshDao = services.sshEnvironmentDao()
    private val taskDao = db.taskDao()
    private val assistants = db.assistantDao()
    private val handoffDao = db.delegationDao()
    private val memoryDao = db.memoryDao()
    val sharedMemory: MarkdownMemoryRepository by lazy { memoryRepo.shared() }
    val sharedChanges: Flow<Map<String, String>> get() = sharedMemory.observeAll()
        .map { documents -> documents.associate { it.path to it.body } }.distinctUntilChanged()
    private val assistantMemory = java.util.concurrent.ConcurrentHashMap<String, MarkdownMemoryRepository>()
    private var assistantStorageOpened = false
    private val taskOutputs = TaskOutputs(taskOutputRoot)
    val taskStore: TaskStore = TaskStore(db, sshDao, writeMutex, taskOutputs, ::removeJournalsLocked)
    val delegations = DelegationStore(db, writeMutex)
    val groups = GroupStore(db, writeMutex, attachmentStore, attachmentCleanup)

    companion object {
        fun create(
            context: android.content.Context,
            assistantsRoot: java.io.File,
            skillsRoot: java.io.File,
            attachmentsRoot: java.io.File,
            revokeWorkspaceAccess: (Set<String>) -> Unit = {},
        ): DalappRepository {
            val databases = LocalDatabases.build(context)
            val memoryRepo = AssistantDirectories(assistantsRoot, databases.main.memoryDao())
            val prefs = AppPreferencesStore(context)
            return DalappRepository(databases, memoryRepo, skillsRoot, prefs, AttachmentStore(attachmentsRoot),
                context.noBackupFilesDir.resolve("task-output"), revokeWorkspaceAccess,
                onChatHistoryImported = { ChatPresentationStore.get(context).resetAfterRestore(it) })
        }
    }

    private var storageOpened = false
    private val resetFailure = MutableStateFlow<Throwable?>(null)
    val restoreResetFailure = resetFailure.asStateFlow()

    /** Imports and acknowledgements share writeMutex. Replaying an interrupted reset is idempotent. */
    private suspend fun drainChatResetsLocked() {
        try {
            val pending = local.pendingResets()
            if (pending.isNotEmpty()) {
                // A malformed owner cannot own a phone read cursor. Never reset self or a VPS from an archive.
                val keys = pending.filterTo(mutableSetOf()) { validPhoneAssistantId(it) || isPublicGroupJournal(it) }
                if (keys.isNotEmpty()) onChatHistoryImported(keys)
                local.acknowledgeResets()
            }
            resetFailure.value = null
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { resetFailure.value = e }
    }

    suspend fun retryRestoreReset() = writeMutex.withLock { drainChatResetsLocked() }

    /** Validate before eager flows, synchronization or workers can publish partial credentials. */
    suspend fun openStorage() = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            if (storageOpened) return@withLock
            // Resume private-history file cleanup before flows or workers can start using the store.
            attachmentCleanup.drain()
            attachmentCleanup.discardUnclaimedMedia()
            groups.discardInterruptedDownloadsLocked()
            attachmentStore.root.listFiles()?.filter { it.name.startsWith(GROUP_DRAFT_FILE_PREFIX) }?.forEach { candidate ->
                val file = try { attachmentStore.resolveOwned(candidate.path) }
                catch (_: java.io.IOException) { null }
                if (file != null && file.name == candidate.name) deleteUnreferencedAttachment(file)
            }
            // Opening the business DB finishes the one-off split before any service reads.
            val owners = assistants.all().mapTo(hashSetOf()) { it.conversationId }
            readProfiles(includeSecrets = true)
            services.withTransaction {
                for (profile in providerDao.getProfiles()) {
                    if (profile.baseUrl.hasPrivateUrlParts()) providerDao.upsertProfile(profile.copy(baseUrl = profile.baseUrl.storeEndpoint()))
                }
                for (server in mcpDao.getAll()) {
                    server.toDomain()
                    if (server.url.hasPrivateUrlParts()) mcpDao.upsert(server.copy(url = server.url.storeEndpoint()))
                }
            }
            val devices = sshDao.getAll()
            devices.forEach { it.toDomain() }
            val settings = preferences.settings.first()
            if (settings.assistantSidebarOrder == null) {
                val seed = legacySidebarSeed()
                preferences.updateAssistantSidebarOrder { it ?: seed }
            }
            // A fresh business DB must never grant access to an assistant later imported with an old ID.
            val revoked = devices.mapNotNull { row -> row.retainingGrants(owners::contains).takeIf { it != row } }
            if (revoked.isNotEmpty()) services.withTransaction { for (row in revoked) sshDao.upsert(row) }
            logDao.removeDiagnosticContent()
            drainChatResetsLocked()
            // Install bundled skills only after the persisted configuration has opened successfully.
            committedSkills
            storageOpened = true
        }
    }

    fun observeConversations(): Flow<List<ConversationSummary>> =
        assistants.observeConversations().map { list -> list.map { it.toSummary(isAssistant = true) } }

    internal suspend fun phoneResidents(): Map<String, String> = assistants.all().associate { it.conversationId to it.memoryKey }

    /** Canonical phone-owned private chats only; groups and VPS rosters have separate owners. */
    fun observeChatPreviews(): Flow<Map<String, com.henry.dalapp.agent.ChatPreview>> = db.localChatPreviews()

    private suspend fun legacySidebarSeed() = assistants.sidebarSeedRows()
        .sortedWith(compareByDescending<ConversationEntity> { it.pinned }.thenBy { it.title }.thenBy { it.id })
        .map { it.id }

    /** An unconfirmed/offline roster cannot remove a paired assistant's saved position. */
    suspend fun reconcileAssistantSidebar(
        hosted: List<com.henry.dalapp.host.HostedId>, preserveServers: Set<String> = emptySet(),
    ) = writeMutex.withLock {
        val localIds = assistants.all().map { it.conversationId }
        preferences.updateAssistantSidebarOrder { order ->
            val retained = order.orEmpty().filter { com.henry.dalapp.host.HostedId.parse(it)?.server in preserveServers }
            AssistantSidebarOrder.reconcile(order.orEmpty(), localIds + hosted.map { it.key } + retained)
        }
    }

    suspend fun moveAssistantInSidebar(id: String, upward: Boolean, visible: List<String>) = writeMutex.withLock {
        // Move against the just-mounted membership and the latest committed rank, not a stale rendered index.
        val locals = assistants.all().mapTo(hashSetOf()) { it.conversationId }
        val eligible = visible.filter { it in locals || com.henry.dalapp.host.HostedId.parse(it) != null }
        preferences.updateAssistantSidebarOrder { current ->
            val order = (current.orEmpty() + eligible).distinct()
            AssistantSidebarOrder.move(order, eligible.toSet(), id, upward)
        }
    }

    fun observeTaskJournal(id: String): Flow<ConversationSummary?> =
        assistants.observeJournal(id).map { it?.toSummary(isAssistant = false) }

    suspend fun ensureAssistant(): String = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            openAssistantMemory()
            assistants.all().firstOrNull()?.conversationId ?: createAssistantLocked(ResidentProfile())
        }
    }

    suspend fun createAssistant(name: String, identity: String = "", soul: String = ""): String = withContext(Dispatchers.IO) {
        val profile = ResidentProfile(validateAssistantName(name), identity, soul)
        writeMutex.withLock {
            openAssistantMemory()
            createAssistantLocked(profile)
        }
    }

    private suspend fun openAssistantMemory() {
        if (assistantStorageOpened) return
        val rows = assistants.all()
        memoryRepo.cleanUnusedRoots(rows.mapTo(HashSet()) { it.memoryKey })
        for (row in rows) assistantMemory[row.conversationId] = memoryRepo.forAssistant(row.memoryKey)
        sharedMemory
        assistantStorageOpened = true
    }

    private suspend fun createAssistantLocked(profile: ResidentProfile): String {
        val preset = preferences.settings.first().defaultPresetId?.takeIf { it.isNotBlank() }?.let { id ->
            providerDao.findModelById(id)?.takeIf { it.modelId.isNotBlank() }
        }
        val id = UUID.randomUUID().toString()
        val row = AssistantRow(id, profile.identity, profile.soul, UUID.randomUUID().toString())
        val home = memoryRepo.forAssistant(row.memoryKey)
        withContext(NonCancellable) {
            // Publish the files before Room can notify the new assistant's subscribers.
            assistantMemory[id] = home
            try {
                db.withTransaction {
                    if (assistants.home() == null) assistants.saveHome(AssistantHomeRow(user = ""))
                    convDao.upsert(ConversationEntity(id = id, title = profile.name, presetId = preset?.id,
                        reasoningLevel = preset?.reasoningLevel ?: ReasoningLevel.AUTO.name))
                    assistants.insert(row)
                }
            } catch (error: Throwable) {
                assistantMemory.remove(id)
                home.retire()
                throw error
            }
        }
        return id
    }

    suspend fun profileFor(owner: String): ResidentProfile =
        checkNotNull(assistants.profile(owner)) { "Assistant does not exist" }.profile()

    fun observeProfile(owner: String): Flow<ResidentProfile> = assistants.observeProfile(owner).map {
        checkNotNull(it) { "Assistant does not exist" }.profile()
    }

    fun observeMyProfile(): Flow<String> = assistants.observeHomeUser().map { it.orEmpty() }.distinctUntilChanged()

    /** Edits the phone's single profile without comparing or rewriting any assistant's persona. */
    suspend fun replaceMyProfile(expected: String, replacement: String): Boolean = writeMutex.withLock {
        require(replacement.length <= ResidentProfile.MAX_FIELD_LENGTH)
        val current = assistants.home()?.user.orEmpty()
        if (current != expected) return@withLock false
        if (current != replacement) assistants.saveHome(AssistantHomeRow(user = replacement))
        true
    }

    fun observePersona(owner: String): Flow<AssistantPersona> = assistants.observePersona(owner).map {
        checkNotNull(it) { "Assistant does not exist" }.persona()
    }.distinctUntilChanged()

    /** Manual assistant edits compare only assistant-owned fields, not the installation profile. */
    suspend fun replacePersona(
        owner: String,
        expected: AssistantPersona,
        replacement: AssistantPersona,
        portraits: Map<String, ByteArray> = emptyMap(),
    ): Boolean = writeMutex.withLock {
        db.withTransaction {
            val current = assistants.persona(owner)?.persona() ?: return@withTransaction false
            if (current != expected) return@withTransaction false
            val next = replacement.copy(expression = replacement.expression.copy(portraits = replacement.expression.portraits.toList()))
            val expressionJson = next.expression.storageJson()
            val refs = next.expression.portraits
            if (refs != current.expression.portraits || portraits.isNotEmpty()) {
                val retained = current.expression.portraits.toSet()
                require(refs.mapTo(HashSet()) { it.id }.containsAll(portraits.keys)) { "Unreferenced portrait" }
                val additions = refs.mapNotNull { ref ->
                    val input = portraits[ref.id]
                    if (input == null) {
                        require(ref in retained) { "Missing new portrait" }
                        checkedPortrait(owner, ref)
                        null
                    } else {
                        require(input.size <= PortraitRef.MAX_BYTES) { "Portrait is too large" }
                        val bytes = input.copyOf()
                        require(ref.matches(bytes)) { "Portrait does not match its reference" }
                        AssistantPortraitRow(owner, ref.id, bytes)
                    }
                }
                for (portrait in additions) assistants.savePortrait(portrait)
                if (refs.isEmpty()) assistants.removePortraits(owner)
                else assistants.removeOtherPortraits(owner, refs.map { it.id })
            }
            writePersonaLocked(owner, current, next, expressionJson)
            true
        }
    }

    /** Never read an orphaned blob or a reference that the owner no longer has saved. */
    suspend fun readPortrait(owner: String, ref: PortraitRef): ByteArray = db.withTransaction {
        val current = assistants.find(owner)?.expression()
        require(current != null && ref in current.portraits) { "Portrait is not saved for this assistant" }
        checkedPortrait(owner, ref)
    }

    private suspend fun checkedPortrait(owner: String, ref: PortraitRef): ByteArray {
        val bytes = checkNotNull(assistants.portrait(owner, ref.id)) { "Saved portrait is missing" }
        check(ref.matches(bytes)) { "Saved portrait does not match its reference" }
        return bytes
    }

    private suspend fun writePersonaLocked(
        owner: String, current: AssistantPersona, replacement: AssistantPersona, expressionJson: String?,
    ) {
        val nextName = validateAssistantName(replacement.name)
        if (nextName != current.name) {
            val conversation = checkNotNull(convDao.findById(owner))
            convDao.upsert(conversation.copy(title = nextName))
        }
        if (current.identity != replacement.identity || current.soul != replacement.soul ||
            current.expression != replacement.expression) {
            val row = checkNotNull(assistants.find(owner))
            assistants.update(row.copy(identity = replacement.identity, soul = replacement.soul, expressionJson = expressionJson))
        }
    }

    /** Assistant proposals may change text, but cannot change binding, portraits or permissions. */
    suspend fun replaceProfile(owner: String, expected: ResidentProfile, replacement: ResidentProfile): Boolean = writeMutex.withLock {
        db.withTransaction {
            val current = assistants.profile(owner) ?: return@withTransaction false
            val profile = current.profile()
            if (profile != expected) return@withTransaction false
            val proposed = replacement.expression
            val nextExpression = profile.expression.withDescription(proposed)
            if (nextExpression != proposed) return@withTransaction false
            writePersonaLocked(owner, current.persona(),
                AssistantPersona(replacement.name, replacement.identity, replacement.soul, nextExpression), nextExpression.storageJson())
            if (current.user != replacement.user) assistants.saveHome(checkNotNull(assistants.home()).copy(user = replacement.user))
            true
        }
    }

    fun workspaceFor(owner: String) = checkNotNull(assistantMemory[owner]?.workspace) {
        "Assistant workspace is unavailable"
    }

    /** A journal may outlive its owner. Never carry file access across deletion and re-import. */
    fun workspaceStatusFor(record: ConversationSummary?) = when {
        record == null -> null
        record.isAssistant -> assistantMemory[record.id]?.workspace?.status
        else -> assistantMemory.values.firstOrNull { it.scope == record.journalHomeKey }?.workspace?.status
    }

    fun memoryFor(owner: String): MarkdownMemoryRepository =
        checkNotNull(assistantMemory[owner]) { "Assistant workspace is unavailable" }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeMemories(owner: String): Flow<List<MemoryDocEntity>> =
        assistants.observeMemoryKey(owner).flatMapLatest { key ->
            if (key == null) flowOf(emptyList()) else memoryDao.observeAll(key)
        }

    private suspend fun stageMemory(files: StagedFileWrites, workspace: MarkdownMemoryRepository,
                                    documents: Map<String, String>): List<MemoryDocEntity> = documents.map { (path, body) ->
        val (file, row) = workspace.prepareRestore(path, body)
        files.put(file, body.encodeToByteArray())
        row
    }

    // Room runs queries off Main; decoding the full transcript is separate CPU work.
    private suspend fun decodeHistory(rows: List<MessageEntity>): List<AgentMessage> =
        withContext(Dispatchers.Default) { rows.map { it.toDomain() } }

    fun observeMessages(conversationId: String): Flow<List<AgentMessage>> =
        convDao.observeMessages(conversationId).map(::decodeHistory)

    fun observeReplyVersions(conversationId: String): Flow<Map<String, List<ReplyVersion>>> =
        versions.observe(conversationId, draft = false).map { rows -> withContext(Dispatchers.Default) { rows.historyByQuestion() } }

    fun observeRegenerationDraft(conversationId: String): Flow<RegenerationDraft?> =
        versions.observe(conversationId, draft = true).map { rows -> withContext(Dispatchers.Default) { rows.asDraft() } }

    // Wait for cross-store writes to finish before publishing a configuration to the UI or VPS.
    fun observeProviderProfiles(): Flow<List<ProviderProfile>> =
        providerDao.observeChanges().map { getProviderProfiles() }

    suspend fun getProviderProfiles(): List<ProviderProfile> = writeMutex.withLock { readProfiles(includeSecrets = true) }

    private suspend fun readProfiles(includeSecrets: Boolean): List<ProviderProfile> = services.withTransaction {
        val models = providerDao.getModels().groupBy { it.profileId }
        providerDao.getProfiles().map { row ->
            (if (includeSecrets) row else row.copy(apiKey = ""))
                .toDomain(models[row.id].orEmpty().map { it.toDomain() })
        }
    }

    fun observeRequestLogs(): Flow<List<RequestLogEntry>> =
        logDao.observeRecent().map { list -> list.map { it.toDomain() } }

    fun observeUsageOverview(): Flow<UsageOverview> =
        logDao.observeRecent().map { rows ->
            UsageOverview(
                totalRequests = rows.size,
                totalPromptTokens = rows.sumOf { it.promptTokens.toLong() },
                totalCompletionTokens = rows.sumOf { it.completionTokens.toLong() },
                totalCachedTokens = rows.sumOf { it.reportedCacheTokens()?.toLong() ?: 0L },
                totalReasoningTokens = rows.sumOf { it.reasoningTokens.toLong() },
            )
        }

    suspend fun getConversation(id: String): ConversationSummary? =
        assistants.conversation(id)?.let { it.conversation.toSummary(it.isAssistant) }

    internal suspend fun phoneReceipt(owner: String, id: String): String? =
        convDao.liveUserMessage(owner, id)?.takeIf { it.delegationSourceJson == null }?.content

    suspend fun getMessages(conversationId: String): List<AgentMessage> =
        decodeHistory(convDao.getMessages(conversationId))

    internal fun observeLocalInboxDrafts(): Flow<Map<String, InboxDraft>> = local.observeInboxDrafts().map { rows ->
        buildMap {
            for (row in rows) InboxDraft(row.body, row.hasAttachments).nonEmpty()?.let { put(row.owner, it) }
        }
    }

    suspend fun loadDrafts() = local.drafts().map { it.decode() }
    suspend fun loadReadingMarks() = local.positions()

    suspend fun saveReadingMark(mark: ReadingMark) = writeMutex.withLock {
        if (convDao.ownsMessage(mark.owner, mark.messageId) &&
            (mark.seenId == null || mark.seenId == mark.messageId || convDao.ownsMessage(mark.owner, mark.seenId))) {
            local.save(mark)
        }
    }

    suspend fun discardUnreferencedDraftFile(file: MessageAttachment): Unit = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            attachmentCleanup.enqueue(listOf(file.localPath))
            attachmentCleanup.drain()
        }
    }

    suspend fun receivedDraft(owner: String, token: String) = token in local.receipts(owner)

    suspend fun saveDraft(draft: LocalDraft, requestId: String? = null): Unit = writeMutex.withLock {
        val owner = draft.owner
        if (owner == null || assistants.find(owner) == null) {
            check(requestId == null)
            return@withLock
        }
        withContext(NonCancellable + Dispatchers.IO) {
            db.withTransaction {
                if (requestId != null) local.recordReceipt(owner, requestId)
                val old = local.draft(owner)?.decode()?.attachments.orEmpty()
                if (draft.text.isEmpty() && draft.attachments.isEmpty()) local.clearDraft(owner)
                else local.save(draft.row())
                attachmentCleanup.enqueue((old - draft.attachments.toSet()).map { it.localPath })
            }
            attachmentCleanup.drainAfterCommit()
        }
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

    suspend fun saveManualSummary(id: String, permit: ManualCompaction, summary: PendingSummary,
                                  group: com.henry.dalapp.agent.GroupTurn? = null) = writeMutex.withLock {
        require(group == null || group.input.memberId == id)
        val profiles = readProfiles(includeSecrets = true)
        val owner = getConversation(id)?.takeIf { it.isAssistant } ?: throw HistoryChanged()
        if (owner.presetId != null && owner.presetId != permit.main.id || owner.reasoningLevel != permit.main.reasoningLevel ||
            !permit.authorized(profiles)) throw HistoryChanged()
        db.withTransaction {
            if (group == null) appendSummary(id, summary) else groups.appendSummaryLocked(group, summary)
        }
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
                val candidate = versions.messages(draft.id).map { it.decode() }
                history.take(question + 1).map { it.id } +
                    candidate.drop(if (candidate.versionQuestion() == null) 0 else 1).map { it.id }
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

    /** Called only inside an idle main-chat write transaction. A result retains its time position. */
    private suspend fun appendDelegationResults(id: String) {
        val results = delegations.undeliveredResults(id)
        if (results.isEmpty()) return
        val position = convDao.maxPosition(id) + 1
        convDao.insertMessages(results.mapIndexed { offset, item ->
            delegationResultMessage(item.handoff()).toEntity(id, position + offset)
        })
        convDao.touchConversation(id, System.currentTimeMillis())
    }

    /** Deliver before estimating/compressing a new ordinary question. No model call is implied. */
    suspend fun deliverDelegationResults(id: String): Unit = writeMutex.withLock {
        db.withTransaction {
            check(assistants.find(id) != null && !local.isRunning(id) && versions.draft(id) == null)
            appendDelegationResults(id)
        }
    }

    /** Saving a question transfers its files from the editor to history in the same transaction. */
    suspend fun saveQuestion(
        conversationId: String,
        question: AgentMessage,
        presetId: String,
        checkpoint: PendingSummary? = null,
        fromComposer: Boolean = true,
    ): String = writeMutex.withLock {
        saveQuestionLocked(conversationId, question, presetId, checkpoint, fromComposer)
    }

    /** A grant checked before preparing a summary cannot admit a later replacement provider or a
     * different resident under the same id. Check at the original journal's write boundary. */
    internal suspend fun savePhoneQuestion(incoming: PhoneQuestion, resident: String, enriched: AgentMessage,
                                           tail: String?, checkpoint: PendingSummary?): Boolean = writeMutex.withLock {
        val id = incoming.owner.id
        val current = getConversation(id) ?: return@withLock false
        if (assistants.find(id)?.memoryKey != resident || convDao.historyTailId(id) != tail ||
            !incoming.current(current, preferences.settings.first(), readProfiles(includeSecrets = true))) return@withLock false
        saveQuestionLocked(id, enriched, incoming.preset.id, checkpoint, fromComposer = false)
        true
    }

    private suspend fun saveQuestionLocked(conversationId: String, question: AgentMessage, presetId: String,
                                           checkpoint: PendingSummary?, fromComposer: Boolean): String {
        require(question.role == MessageRole.USER && question.delegationSource == null)
        db.withTransaction {
            check(assistants.find(conversationId) != null) { "No such assistant" }
            check(!local.isRunning(conversationId) && versions.draft(conversationId) == null) { "Assistant already running" }
            bindAssistantPreset(conversationId, presetId)
            if (checkpoint != null) appendSummary(conversationId, checkpoint)
            appendDelegationResults(conversationId)
            convDao.appendToHistory(conversationId, question.toEntity(conversationId, 0))
            if (fromComposer) {
                val sentPaths = question.attachments.mapTo(hashSetOf()) { it.localPath }
                val dropped = local.draft(conversationId)?.decode()?.attachments.orEmpty()
                    .map { it.localPath }.filterNot(sentPaths::contains)
                attachmentCleanup.enqueue(dropped)
                local.clearDraft(conversationId)
            }
            local.start(InflightRow(conversationId))
        }
        if (fromComposer) withContext(NonCancellable + Dispatchers.IO) { attachmentCleanup.drainAfterCommit() }
        return conversationId
    }

    suspend fun receivedDelegations(owner: String): List<ConversationEntity> =
        assistants.find(owner)?.let { convDao.received(it.memoryKey) }.orEmpty()

    private fun journal(owner: String, question: AgentMessage): ConversationEntity {
        val source = requireNotNull(question.delegationSource)
        return ConversationEntity(id = "handoff:${source.delegationId}", journalHomeKey = owner,
            title = "${source.assistantName} · ${question.content.lineSequence().first()}", createdAt = question.createdAt)
    }

    /** Delegations and edited resubmissions leave the unsent composer draft and selection alone. */
    suspend fun appendAssistantQuestion(expected: ConversationSummary, question: AgentMessage, presetId: String): String = writeMutex.withLock {
        require(question.role == MessageRole.USER && expected.isAssistant)
        val id = expected.id
        db.withTransaction {
            question.delegationSource?.let { source ->
                val handoff = checkNotNull(handoffDao.find(source.assistantId, source.delegationId))
                check(handoff.targetId == id && handoff.status == DelegationStatus.RUNNING &&
                    source.device == com.henry.dalapp.agent.DelegationDevice.PHONE)
            }
            val current = getConversation(id)
            check(current != null && current.isAssistant &&
                current.createdAt == expected.createdAt && current.title == expected.title &&
                current.presetId == expected.presetId && current.reasoningLevel == expected.reasoningLevel &&
                current.approvalMode == expected.approvalMode) {
                "Assistant or configured execution settings changed"
            }
            check(!local.isRunning(id) && versions.draft(id) == null) { "Assistant already running" }
            bindAssistantPreset(id, presetId)
            val destination = if (question.delegationSource == null) {
                appendDelegationResults(id)
                id
            } else {
                val log = journal(checkNotNull(assistants.find(id)).memoryKey, question)
                check(convDao.findById(log.id) == null)
                convDao.upsert(log)
                log.id
            }
            convDao.appendToHistory(destination, question.toEntity(destination, 0))
            local.start(InflightRow(destination))
            destination
        }
    }

    /** Atomically publish waiting results and the separate continuation boundary. The marker is not replayable. */
    suspend fun startDelegationContinuation(
        expected: ConversationSummary, results: List<Delegation>, originalQuestionId: String,
    ): Boolean = writeMutex.withLock {
        val id = expected.id
        db.withTransaction {
            if (!expected.isAssistant || getConversation(id) != expected || local.isRunning(id) || versions.draft(id) != null) {
                return@withTransaction false
            }
            val question = convDao.liveUserMessage(id, originalQuestionId)?.toDomain()
                ?.takeIf { it.delegationSource == null } ?: return@withTransaction false
            val receipts = results.associateBy { it.receiptId }
            if (results.isEmpty() || receipts.size != results.size || results.any {
                    it.ownerId != id || it.status.active || !it.sameResult(handoffDao.find(id, it.id)?.model())
                }) return@withTransaction false
            val live = receipts.keys.chunked(256).flatMap { convDao.liveToolMessages(id, it) }
            if (live.size != receipts.size || live.any { message ->
                    val receipt = DelegationReceipt.fromCommitted(message.toDomain())
                    receipt?.resumeOnCompletion != true || !receipt.matches(receipts.getValue(message.id))
                }) return@withTransaction false
            appendDelegationResults(id)
            val marker = delegationContinuationMessage(results.map { it.id }, question)
            convDao.appendToHistory(id, marker.toEntity(id, 0))
            local.start(InflightRow(id))
            true
        }
    }

    /** Append only this occurrence's question; the result inbox is independent of the chat editor. */
    suspend fun startTaskQuestion(
        task: ScheduledTask,
        runId: String,
        question: AgentMessage,
        reasoning: ReasoningLevel,
    ): String = writeMutex.withLock {
        require(question.role == MessageRole.USER && question.delegationSource == null)
        db.withTransaction {
            val plan = checkNotNull(taskDao.getTask(task.id))
            val run = checkNotNull(taskDao.getRun(runId))
            check(plan.revision == task.revision && run.taskId == task.id &&
                run.status == RunStatus.RUNNING && run.conversationId == null) { "Task occurrence cannot start a result conversation" }
            val spec = plan.task().spec
            check(spec.usesModel && spec == task.spec)
            val owner = checkNotNull(spec.assistantId)
            val assistant = checkNotNull(assistants.find(owner))
            val id = plan.conversationId ?: UUID.randomUUID().toString()
            if (plan.conversationId == null) {
                val parent = ConversationEntity(
                    id = id, title = spec.title, presetId = spec.presetId, reasoningLevel = reasoning.name,
                    approvalMode = spec.approval.name, journalHomeKey = assistant.memoryKey,
                )
                convDao.startConversation(parent, listOf(question.toEntity(id, 0)))
                taskDao.linkTask(task.id, id)
            } else {
                check(convDao.findById(id)?.journalHomeKey == assistant.memoryKey && !local.isRunning(id))
                convDao.appendToHistory(id, question.toEntity(id, 0))
            }
            local.start(InflightRow(id))
            taskDao.linkRun(runId, id)
            id
        }
    }

    /** Park only between model requests. Stream potentially large outputs outside the database
     * transaction and the global write lock. RUNNING owns the file until this commit succeeds. */
    internal suspend fun parkTask(runId: String, expected: List<AgentMessage>, commands: CommandSession? = null) =
        taskOutputs.publish(runId, commands) { output ->
            writeMutex.withLock {
                db.withTransaction {
                    val run = checkNotNull(taskDao.getRun(runId))
                    val id = checkNotNull(run.conversationId)
                    check(run.status == RunStatus.RUNNING)
                    val turn = convDao.latestTurn(id).map { it.toDomain() }
                    // Model-only compaction records and loop hints are not part of the journal.
                    check(turn.map { it.id } == expected.filterNot { it.role == MessageRole.CHECKPOINT }.map { it.id })
                    val batch = turn.batchCursor()
                    check(batch != run.cursor?.let { TaskCursor.parse(it).batch } && local.finish(id) == 1)
                    taskDao.update(run.copy(status = RunStatus.CONTINUING, cursor = TaskCursor(batch, output).encode()))
                }
            }
        }

    internal suspend fun resumeTaskQuestion(runId: String, cursor: String, commands: CommandSession? = null): List<AgentMessage> {
        val checkpoint = TaskCursor.parse(cursor)
        val output = checkpoint.output
        if (output != null) {
            // The sole claimant owns a fresh command session; never restore into a later turn.
            val claimed = checkNotNull(taskDao.getRun(runId))
            check(claimed.status == RunStatus.RUNNING && claimed.cursor == cursor)
            taskOutputs.restore(runId, output, checkNotNull(commands))
        }
        return writeMutex.withLock {
            val turn = db.withTransaction {
                val run = checkNotNull(taskDao.getRun(runId))
                val id = checkNotNull(run.conversationId)
                check(run.status == RunStatus.RUNNING && run.cursor == cursor && !local.isRunning(id) && versions.draft(id) == null)
                val turn = convDao.latestTurn(id).map { it.toDomain() }
                check(turn.batchCursor() == checkpoint.batch)
                local.start(InflightRow(id))
                turn
            }
            if (output != null) taskOutputs.discard(runId)
            turn
        }
    }

    private fun List<AgentMessage>.batchCursor(): String {
        check(firstOrNull()?.role == MessageRole.USER && lastOrNull()?.role == MessageRole.TOOL)
        val receipts = ToolReceipts(this)
        for (row in drop(1)) when (row.role) {
            MessageRole.ASSISTANT -> {
                val batch = receipts[row.id]
                check(row.toolCalls.isNotEmpty() && row.toolCalls.size == batch.size &&
                    row.toolCalls.all { batch[it.id]?.toolName == it.name })
            }
            MessageRole.TOOL -> check(receipts.isAttached(row) && row.canResumeTask())
            else -> error("Not a completed tool batch")
        }
        return TaskCursor.batchId(joinToString("\u0000") { it.id })
    }

    /** The main question stays unchanged until a complete replacement can be committed. */
    suspend fun beginRegeneration(
        conversationId: String,
        questionId: String,
        expectedReplyTailId: String,
        editedText: String? = null,
    ): List<AgentMessage>? = writeMutex.withLock {
        db.withTransaction {
            if (!idleReplyOwner(conversationId)) return@withTransaction null
            val history = convDao.getMessages(conversationId).map { it.toDomain() }
            val index = history.latestReplaceableQuestionIndex() ?: return@withTransaction null
            val question = history[index]
            if (question.id != questionId || history.last().id != expectedReplyTailId) return@withTransaction null
            val text = editedText?.takeUnless { it == question.content }
            if (text != null && text.isBlank() && question.attachments.isEmpty()) return@withTransaction null
            val candidate = ReplyVersionRow(UUID.randomUUID().toString(), questionId, ReplyVersionRow.DRAFT, expectedReplyTailId)
            versions.insert(candidate)
            if (text != null) appendVersionMessage(candidate.id, questionSnapshot(text))
            val boundary = history.subList(index + 1, history.size).rewindMarker()
            if (boundary != null) appendVersionMessage(candidate.id, boundary)
            local.start(InflightRow(conversationId))
            history.take(index) + (if (text == null) question else question.copy(content = text, translation = null)) + listOfNotNull(boundary)
        }
    }

    /** Claim a failed model step without moving the work already committed in that branch. */
    suspend fun beginReplyContinuation(
        conversationId: String,
        questionId: String,
        expectedTail: String,
        versionId: String? = null,
        expectedVersionTail: String? = null,
    ): ReplyContinuation? = writeMutex.withLock {
        db.withTransaction {
            if (!idleReplyOwner(conversationId)) return@withTransaction null
            val history = convDao.getMessages(conversationId).map { it.toDomain() }
            val index = history.latestReplaceableQuestionIndex() ?: return@withTransaction null
            if (history[index].id != questionId || history.last().id != expectedTail) return@withTransaction null
            val latestAttempt = versions.newestArchive(questionId)?.takeIf {
                it.state == ReplyVersionRow.INTERRUPTED && it.baseTailId == expectedTail
            }
            val continuation = if (versionId == null) {
                if (expectedVersionTail != null || latestAttempt != null) return@withTransaction null
                val main = history.replyContinuation() ?: return@withTransaction null
                convDao.deleteMessages(conversationId, listOfNotNull(main.discardedDraft?.id, expectedTail))
                convDao.touchConversation(conversationId, System.currentTimeMillis())
                main
            } else {
                val candidate = latestAttempt?.takeIf { it.id == versionId } ?: return@withTransaction null
                val rows = versions.messages(candidate.id).map { it.decode() }
                val admission = history.regenerationContinuation(index, ReplyVersion(candidate.id, rows,
                    interrupted = true, baseTailId = candidate.baseTailId)) ?: return@withTransaction null
                if (admission.notice.id != expectedVersionTail) return@withTransaction null
                versions.deleteMessages(candidate.id, listOfNotNull(admission.continuation.discardedDraft?.id, admission.notice.id))
                versions.updateState(candidate.id, ReplyVersionRow.DRAFT)
                admission.continuation
            }
            // Starting a new model request does not checkpoint the discarded draft.
            local.start(InflightRow(conversationId))
            continuation
        }
    }

    private suspend fun idleReplyOwner(id: String): Boolean =
        assistants.find(id) != null && !local.isRunning(id) && versions.draft(id) == null

    suspend fun checkpointReply(id: String, reply: AgentMessage) = writeMutex.withLock {
        if (reply.expression == null) local.checkpoint(id, reply.id, reply.content)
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
                // A final row alone cannot settle an attempted replacement.
                appendVersionMessage(draft.id, reply)
                local.checkpoint(id, null, "")
            } else {
                convDao.appendToHistory(id, reply.toEntity(id, 0))
                if (reply.toolCalls.isEmpty()) local.finish(id) else local.checkpoint(id, null, "")
            }
        }
    }

    /** Promotion and archiving commit once, only after the runner has settled. */
    suspend fun completeRun(id: String) = writeMutex.withLock {
        val operation = currentCoroutineContext()
        db.withTransaction {
            versions.draft(id)?.let { promoteRegeneration(id, it) }
            local.finish(id)
            operation.ensureActive()
        }
    }

    private suspend fun appendVersionMessage(versionId: String, message: AgentMessage) {
        versions.insertMessages(listOf(message.versionRow(versionId, versions.maxPosition(versionId) + 1)))
    }

    /** Keep the prior answer in the main transcript until a complete replacement exists. */
    private suspend fun promoteRegeneration(conversationId: String, draft: ReplyVersionRow) {
        val candidate = versions.messages(draft.id).map { it.decode() }
        check(candidate.validVersionQuestion())
        val edit = candidate.versionQuestion()
        val updatedSuffix = if (edit == null) candidate else candidate.drop(1)
        TurnConclusion(updatedSuffix).requireReplacement()
        val history = convDao.getMessages(conversationId)
        val question = checkNotNull(history.lastOrNull { it.role == MessageRole.USER.name })
        check(question.id == draft.questionId)
        val oldSuffix = history.filter { it.position > question.position }.map { it.toDomain() }
        val changedText = edit?.content?.takeUnless { it == question.content }
        if (changedText != null) {
            // Versions without their own snapshot refer to the current question. Freeze that association before renaming it.
            for (id in versions.archivedIds(question.id)) {
                if (versions.firstMessage(id)?.decode()?.role != MessageRole.USER) {
                    versions.insertMessages(listOf(questionSnapshot(question.content).versionRow(id, -1)))
                }
            }
        }
        val hasOldAnswer = oldSuffix.containsArchivedWork()
        if (hasOldAnswer || changedText != null) {
            val superseded = ReplyVersionRow(UUID.randomUUID().toString(), question.id, ReplyVersionRow.SUPERSEDED)
            versions.insert(superseded)
            val archived = buildList {
                if (changedText != null) add(questionSnapshot(question.content))
                if (hasOldAnswer) addAll(oldSuffix)
            }
            versions.insertMessages(archived.mapIndexed { index, row -> row.versionRow(superseded.id, index) })
        }
        if (changedText != null) check(convDao.updateQuestionText(conversationId, question.id, changedText) == 1)
        convDao.deleteFromPosition(conversationId, question.position + 1)
        convDao.insertMessages(updatedSuffix.mapIndexed { index, message -> message.toEntity(conversationId, question.position + 1 + index) })
        convDao.touchConversation(conversationId, System.currentTimeMillis())
        versions.delete(draft.id)
        versions.retireAttempts(question.id)
    }

    private suspend fun interruptRegeneration(draft: ReplyVersionRow, partial: AgentMessage?, notice: AgentMessage?) {
        val saved = versions.messages(draft.id)
        if (partial != null && saved.none { it.id == partial.id }) appendVersionMessage(draft.id, partial)
        if (notice != null) appendVersionMessage(draft.id, notice)
        if (partial == null && notice == null && !saved.map { it.decode() }.containsInterruptedAttempt()) {
            versions.delete(draft.id)
        } else {
            versions.updateState(draft.id, ReplyVersionRow.INTERRUPTED)
        }
    }

    suspend fun finishRun(id: String, partial: AgentMessage? = null, notice: AgentMessage? = null) = writeMutex.withLock {
        db.withTransaction {
            if (local.finish(id) == 0) return@withTransaction false
            val retained = partial?.takeIf { it.isStreaming && it.expression == null &&
                (it.content.isNotBlank() || it.thoughts.isNotEmpty()) }
                ?.copy(isStreaming = false, toolCalls = emptyList())
            val draft = versions.draft(id)
            if (draft != null) {
                interruptRegeneration(draft, retained, notice)
            } else {
                if (retained != null) convDao.appendToHistory(id, retained.toEntity(id, 0))
                if (notice != null) convDao.appendToHistory(id, notice.toEntity(id, 0))
            }
            true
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
                val notice = AgentMessage(role = MessageRole.NOTICE, content = reason, isError = true,
                    requiresReview = assistants.find(id) != null)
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

    /** The caller owns the assistant operation. Recheck the exact friend and service under the same
     * write lock as provider edits, restore and local admissions, then change only this chat's binding. */
    suspend fun selectAssistantModel(expected: ConversationSummary, preset: ModelPreset): Boolean = writeMutex.withLock {
        if (!expected.isAssistant || preset.id.isBlank() || preset.model.isBlank()) return@withLock false
        val available = readProfiles(includeSecrets = true).flatMap { it.toPresets() }.singleOrNull { it.id == preset.id }
        if (available != preset) return@withLock false
        db.withTransaction {
            val row = assistants.conversation(expected.id)?.takeIf { it.isAssistant }?.conversation ?: return@withTransaction false
            if (row.toSummary(isAssistant = true) != expected || local.isRunning(expected.id)) return@withTransaction false
            convDao.upsert(row.copy(presetId = preset.id,
                reasoningLevel = if (row.presetId == preset.id) row.reasoningLevel else preset.reasoningLevel.name,
                updatedAt = maxOf(row.updatedAt + 1, System.currentTimeMillis())))
            true
        }
    }

    suspend fun updateConversation(
        id: String,
        transform: (ConversationSummary) -> ConversationSummary,
    ): ConversationSummary? = writeMutex.withLock {
        val existing = getConversation(id)?.takeIf { it.isAssistant } ?: return@withLock null
        val next = transform(existing)
        require(next.id == existing.id && next.isAssistant == existing.isAssistant)
        val title = validateAssistantName(next.title)
        if (local.isRunning(id)) {
            check(next.presetId == existing.presetId && next.approvalMode == existing.approvalMode &&
                next.reasoningLevel == existing.reasoningLevel) { "Assistant already running" }
        }
        val approvalChanged = next.approvalMode != existing.approvalMode
        db.withTransaction {
            if (approvalChanged) taskStore.pauseForApprovalChange(id, next.approvalMode)
            convDao.upsert(
                ConversationEntity(
                    id = next.id,
                    title = title,
                    presetId = next.presetId,
                    reasoningLevel = next.reasoningLevel.name,
                    approvalMode = next.approvalMode.name,
                    createdAt = existing.createdAt,
                    updatedAt = System.currentTimeMillis(),
                ),
            )
        }
        if (approvalChanged) taskStore.sweepOutputs()
        getConversation(id)
    }

    suspend fun deleteConversation(id: String) = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val assistant = checkNotNull(assistants.find(id)) { "Not a local assistant" }
            if (delegations.involves(id)) throw HandoffInProgress()
            check(!local.isRunning(id)) { "Assistant already running" }
            openAssistantMemory()
            val memory = memoryFor(id)
            memory.workspace.files.exclusive {
                memory.files.exclusive {
                    withContext(NonCancellable) {
                        revokeWorkspaceAccess(setOf(id))
                        memory.quarantine()
                        try { deleteConversationLocked(id, assistant) }
                        catch (error: Throwable) {
                            try { memory.undoQuarantine() }
                            catch (rollback: Exception) { throw RestoreIncompleteException(error).apply { addSuppressed(rollback) } }
                            throw error
                        }
                        assistantMemory.remove(id)
                        memory.retire()
                    }
                }
            }
            taskStore.sweepOutputs()
            attachmentCleanup.drainAfterCommit()
        }
    }

    suspend fun deleteTaskJournal(id: String) = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val cleanup = db.withTransaction { removeJournalsLocked(listOf(id)) }
            cleanup()
        }
    }

    /** Validate while the task links and the transaction still exist. Only delete files after commit. */
    private suspend fun removeJournalsLocked(ids: List<String>): suspend () -> Unit {
        for (id in ids.distinct()) {
            check(assistants.find(id) == null && taskDao.hasJournal(id)) { "Not a task journal" }
            check(!local.isRunning(id) && !taskDao.hasActiveJournal(id)) { "Task is still running" }
            deleteConversationLocked(id, null)
        }
        return { attachmentCleanup.drainAfterCommit() }
    }

    private suspend fun deleteConversationLocked(id: String, assistant: AssistantRow?) {
        suspend fun removeHistory() = db.withTransaction {
            val unsent = local.draft(id)?.decode()?.attachments.orEmpty()
            attachmentCleanup.enqueue(historyAttachmentPaths(id) + unsent.map { it.localPath })
            local.clearDraft(id)
            local.clearPosition(id)
            local.finish(id)
            if (assistant != null) {
                for (log in convDao.received(assistant.memoryKey)) {
                    check(!local.isRunning(log.id))
                    deleteConversationLocked(log.id, null)
                }
                taskStore.retireAssistant(id)
                memoryDao.deleteScope(assistant.memoryKey)
            }
            convDao.deleteById(id)
        }
        if (assistant == null) removeHistory()
        else services.withServiceChanges({ revokeAssistant(id) }, ::removeHistory)
    }

    suspend fun appendMessage(conversationId: String, message: AgentMessage, handoff: Delegation? = null,
                              reviewedMedia: Set<String> = emptySet()): Boolean = writeMutex.withLock {
        require(message.delegationSource == null)
        // Guard: if conversation was deleted while a run was finishing, do NOT resurrect or orphan-insert
        if (convDao.findById(conversationId) == null) return@withLock false
        db.withTransaction {
            val draft = versions.draft(conversationId)
            if (draft != null) {
                check(handoff == null)
                check(message.role == MessageRole.TOOL ||
                    (message.expression != null && message.validExpression() && message.attachments.isNotEmpty()))
                appendVersionMessage(draft.id, message)
            } else {
                convDao.appendToHistory(conversationId, message.toEntity(conversationId, 0))
            }
            if (reviewedMedia.isNotEmpty()) {
                if (draft == null) {
                    for (ids in reviewedMedia.chunked(500)) {
                        val rows = convDao.liveToolMessages(conversationId, ids)
                        check(rows.size == ids.size)
                        for (row in rows) {
                            val released = row.toDomain().releaseMedia(message)
                            convDao.upsertMessage(row.copy(attachmentsJson = AgentJson.encodeToString(released.attachments)))
                        }
                    }
                } else {
                    val rows = versions.messages(draft.id).filter { it.id in reviewedMedia }
                    check(rows.size == reviewedMedia.size)
                    for (row in rows) {
                        val released = row.decode().releaseMedia(message)
                        check(versions.updateReceipt(draft.id, row.id, AgentJson.encodeToString(released)) == 1)
                    }
                }
            }
            // The same draft ID may already have a streamed preamble. Never recover that text
            // over a paid result if the process dies between this transaction and finishRun.
            if (message.expression != null) local.checkpoint(conversationId, null, "")
            if (handoff != null) {
                val turn = convDao.latestTurn(conversationId).map { it.toDomain() }
                check(handoff.ownerId == conversationId && DelegationReceipt.paired(turn).any {
                    it.messageId == message.id && it.matches(handoff)
                })
                delegations.enqueue(handoff, message.id)
            }
            true
        }
    }

    class HandoffInProgress : IllegalStateException()
    class PrivateHistoryBusy : IllegalStateException()

    /** [expectedLastId] is the last committed row of the private transcript; null means it was empty. */
    suspend fun clearPrivateHistory(conversationId: String, expectedLastId: String?): Unit = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            db.withTransaction {
                if (assistants.find(conversationId) == null) throw HistoryChanged()
                if (local.isRunning(conversationId) || versions.draft(conversationId) != null) throw PrivateHistoryBusy()
                if (convDao.historyTailId(conversationId) != expectedLastId) throw HistoryChanged()
                if (delegations.involves(conversationId)) throw HandoffInProgress()

                attachmentCleanup.enqueue(historyAttachmentPaths(conversationId))
                handoffDao.forget(conversationId)
                convDao.clearMessages(conversationId) // Reply versions follow their question's foreign key.
                local.clearPosition(conversationId)
                if (expectedLastId != null) convDao.touchConversation(conversationId, System.currentTimeMillis())
            }
            withContext(NonCancellable) { attachmentCleanup.drainAfterCommit() }
        }
    }

    suspend fun deleteMessage(conversationId: String, messageId: String) = writeMutex.withLock {
        check(assistants.find(conversationId) != null && !local.isRunning(conversationId)) { "Not an idle assistant" }
        val history = convDao.getMessages(conversationId)
        val targetIndex = history.indexOfFirst { it.id == messageId }
        if (targetIndex < 0) return@withLock
        val target = history[targetIndex]
        val domainHistory = history.map { it.toDomain() }
        if (domainHistory[targetIndex].isDelegationEvent) return@withLock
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
        val resultIds = cards.map { delegationResultId(it.id) }
        db.withTransaction {
            if (target.role == MessageRole.USER.name) {
                for (row in domainHistory) {
                    val redacted = row.withoutDelegationQuestion(messageId) ?: continue
                    convDao.redactContinuation(conversationId, row.id, redacted)
                }
                // Deleting the only turn boundary must not attach this turn's resumable work to the previous question.
                domainHistory.asSequence().drop(targetIndex + 1)
                    .takeWhile { it.role != MessageRole.USER }
                    .filter { it.recovery != null }.map { it.id }.chunked(256)
                    .forEach { convDao.clearReplyRecovery(conversationId, it) }
            }
            val released = removed.flatMap { it.toDomain().attachments } + archived.flatMap { it.attachments } +
                cards.flatMap { it.model().images }
            attachmentCleanup.enqueue(released.map { it.localPath })
            for (card in cards) handoffDao.remove(conversationId, card.id)
            (removed.map { it.id } + resultIds).chunked(256).forEach { convDao.deleteMessages(conversationId, it) }
            convDao.touchConversation(conversationId, System.currentTimeMillis())
        }
        withContext(NonCancellable + Dispatchers.IO) { attachmentCleanup.drainAfterCommit() }
    }

    private suspend fun deleteUnreferencedAttachment(file: java.io.File) {
        if (!attachmentCleanup.referenced(file.name)) file.delete()
    }

    suspend fun updateMessageTranslation(messageId: String, translation: String?) = writeMutex.withLock {
        convDao.updateTranslation(messageId, translation)
    }

    suspend fun saveProviderProfile(profile: ProviderProfile) = writeMutex.withLock {
        val stamped = profile.copy(updatedAt = System.currentTimeMillis())
        val modelEntities = stamped.models.mapIndexed { idx, m -> m.toEntity(stamped.id, idx) }
        providerDao.saveProfileWithModels(stamped.toEntity(), modelEntities)
    }

    suspend fun deleteProviderProfile(id: String) = writeMutex.withLock {
        providerDao.deleteProfileById(id)
    }

    suspend fun deleteProviderModel(modelId: String) = writeMutex.withLock {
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
        mcpDao.observeChanges().map { writeMutex.withLock { mcpDao.getAll() }.map { it.toDomain() } }

    internal val mcpInstallations = taskOutputRoot.resolveSibling("mcp-ssh-installations")

    internal suspend fun mcpServer(id: String) = writeMutex.withLock { mcpDao.findById(id)?.toDomain() }

    suspend fun saveMcpServer(server: McpServerConfig): McpServerConfig = writeMutex.withLock {
        require(!server.enabled || com.henry.dalapp.agent.McpEndpoint.valid(server))
        val current = mcpDao.findById(server.id)?.toDomain()
        check(current == null || current.updatedAt == server.updatedAt)
        val saved = server.copy(updatedAt = maxOf(System.currentTimeMillis(), (current?.updatedAt ?: 0L) + 1))
        mcpDao.upsert(saved.toEntity())
        saved
    }

    suspend fun deleteMcpServer(id: String) = writeMutex.withLock {
        mcpDao.deleteById(id)
    }

    // ---- SSH Environments ----

    fun observeSshEnvironments(): Flow<List<SshEnvironmentConfig>> =
        sshDao.observeChanges().map { writeMutex.withLock { sshDao.getAll() }.map { it.toDomain() } }

    // Admission and edits are serialized with backup restore. A lease spans preparation, approval
    // and execution, but no database or file lock is held while waiting for a person or network.
    // Each turn owns a connection. Turns on the same device serialize file transactions only,
    // and the configuration stays protected until the last connection closes.
    private class SshUsers(val files: Mutex = Mutex(), var count: Int = 0)
    private val sshInUse = java.util.concurrent.ConcurrentHashMap<String, SshUsers>()

    suspend fun <T> useHostConnection(expected: SshEnvironmentConfig, block: suspend () -> T): T {
        writeMutex.withLock {
            check(sshDao.findById(expected.id)?.toDomain() == expected)
            sshInUse.compute(expected.id) { _, old -> (old ?: SshUsers()).also { it.count++ } }
        }
        return try { block() } finally { releaseAssistantSsh(expected.id) }
    }

    internal suspend fun reserveAssistantSsh(expected: SshEnvironmentConfig, assistantId: String): Mutex? = writeMutex.withLock {
        val current = sshDao.findById(expected.id)?.toDomain() ?: return@withLock null
        if (current != expected || !current.allowsAssistant(assistantId) || assistants.find(assistantId) == null) return@withLock null
        checkNotNull(sshInUse.compute(current.id) { _, old -> (old ?: SshUsers()).also { it.count++ } }).files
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
        val next = config.copy(assistantIds = config.assistantIds.toSet(), updatedAt = System.currentTimeMillis())
        require(next.assistantHostKey == null || next.hostVerified)
        require(next.assistantIds.isEmpty() || next.assistantAllowed)
        if (original?.hostVerified == true && original.host.trim().equals(next.host.trim(), true) && original.port == next.port) {
            if (original.assistantHostKey != next.assistantHostKey) throw com.henry.dalapp.env.SshHostChanged()
        }
        for (assistantId in next.assistantIds) require(assistants.find(assistantId) != null)
        sshDao.upsert(next.toEntity())
        true
    }

    suspend fun deleteSshEnvironment(id: String): Boolean = writeMutex.withLock {
        if (sshInUse.containsKey(id)) return@withLock false
        sshDao.deleteById(id)
        true
    }

    // ---- Full-text message search & Verified Backup ----

    suspend fun searchMessages(query: String, ownerId: String? = null): List<MessageSearchHit> = findConversationMessages(db, query, ownerId)

    val backupManager: DalappBackupManager by lazy { DalappBackupManager(this) }

    internal suspend fun snapshotForBackup(includeSecrets: Boolean): DalappBackupPayload = withContext(Dispatchers.IO) {
      writeMutex.withLock {
        openAssistantMemory()
        val assistantRows = assistants.all().associateBy { it.conversationId }
        val expressions = assistantRows.mapValues { (_, row) -> row.expression() }
        val assistantPortraits = expressions.mapValues { (owner, expression) ->
            expression.portraits.associate { ref -> ref.id to checkedPortrait(owner, ref) }
        }.filterValues { it.isNotEmpty() }
        val settings = preferences.current()
        val sidebarPositions = AssistantSidebarOrder.reconcile(settings.assistantSidebarOrder ?: legacySidebarSeed(),
            assistantRows.keys.toList()).withIndex().associate { it.value to it.index }
        val handoffs = handoffDao.all().groupBy({ it.ownerId }, { it.model().archived() })
        val running = local.unfinished().associateBy { it.owner }
        val convs = convDao.getAll().filter { it.id in assistantRows }.map { c ->
            val entries = versions.get(c.id)
            val archive = entries.historyByQuestion().toMutableMap()
            val candidate = entries.asDraft()
            if (candidate != null) {
                val journal = running[c.id]
                val recovered = journal?.replyId?.takeIf { journal.body.isNotBlank() }?.let {
                    AgentMessage(id = it, role = MessageRole.ASSISTANT, content = journal.body)
                }
                val attempted = candidate.messages + listOfNotNull(recovered)
                if (attempted.containsInterruptedAttempt()) {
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
                sidebarPosition = sidebarPositions.getValue(c.id),
                createdAt = c.createdAt,
                updatedAt = c.updatedAt,
                messages = convDao.getMessages(c.id).map { it.toDomain() },
                replyVersions = archive,
                received = receivedDelegations(c.id).map { log -> convDao.getMessages(log.id).map { it.toDomain() } },
                assistant = assistantRows.getValue(c.id).let {
                    AssistantBackupProfile(it.identity, it.soul, handoffs[c.id].orEmpty(),
                        AssistantBackupExpression(expressions.getValue(c.id)))
                },
            )
        }
        val attachments = LinkedHashMap<String, ByteArray>()
        val attachmentIds = HashMap<java.io.File, String>()
        fun portable(attachment: MessageAttachment): MessageAttachment {
            val file = attachmentStore.resolveOwned(attachment.localPath)
            val id = file?.let { attachmentIds.getOrPut(it) {
                val bytes = it.readBytes()
                val digest = DalappBackupCodec.sha256Hex(bytes)
                val prior = attachments.putIfAbsent(digest, bytes)
                check(prior == null || prior.contentEquals(bytes)) { "备份包含冲突的附件" }
                digest
            } }
            return attachment.copy(localPath = id.orEmpty())
        }
        val portableConversations = convs.map { it.mapBackupAttachments(::portable) }
        val portableGroups = groups.snapshotLocked().map { it.mapAttachments(::portable) }
        DalappBackupPayload(
            conversations = portableConversations,
            profiles = readProfiles(includeSecrets),
            mcpServers = mcpDao.getAll().map { (if (includeSecrets) it else it.copy(encryptedHeadersJson = "")).toDomain() },
            sshEnvironments = sshDao.getAll().map {
                val row = if (includeSecrets) it else it.copy(encryptedPassword = "", encryptedPrivateKeyPem = "", encryptedPassphrase = "")
                row.copy(assistantGrant = null).toDomain()
            },
            skills = skillRepo.listSkills().associate { it.id to SkillMarkdownCodec.format(it) },
            attachments = attachments,
            settings = settings.forBackup().let { if (includeSecrets) it else it.withoutSecrets() },
            includeSecrets = includeSecrets,
            assistantMemories = assistantRows.keys.associateWith { memoryFor(it).snapshot() }.filterValues { it.isNotEmpty() },
            assistantHome = AssistantBackupHome(assistants.home()?.user.orEmpty()),
            sharedMemories = sharedMemory.sharedSnapshot(),
            groups = portableGroups,
            assistantPortraits = assistantPortraits,
        )
      }
    }

    /** 同 ID 覆盖同一所有者的数据；文件/设置失败须回退，进程被终止时不保证跨存储原子性。 */
    internal suspend fun restoreFromBackup(payload: DalappBackupPayload, checkNewSkillId: (String) -> Unit = {}): Unit = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            if (payload.sshEnvironments.any { sshInUse.containsKey(it.id) }) {
                throw BackupRestoreBusyException("有正在使用的 SSH 设备，请先关闭相关连接或停止任务。")
            }
            DalappBackupCodec.validate(payload)
            // A backup can recreate a skill while the old server is offline. Check before
            // staging any changes, under the same lock as edits and new grant confirmations.
            for (id in payload.skills.keys) if (skillRepo.readSkill(id) == null) checkNewSkillId(id)
            groups.validateRestoreLocked(payload.groups)
            validateLocalBackupOwners(payload)
            validateBackupModelOwners(payload.profiles)
            openAssistantMemory()
            val workspaces = payload.conversations.associate { item ->
                item.id to (assistantMemory[item.id] ?: memoryRepo.forAssistant(UUID.randomUUID().toString()))
            }
            withContext(NonCancellable) {
                withMemoryLocks((workspaces.values + sharedMemory).iterator()) { restoreLocked(payload, workspaces) }
                drainChatResetsLocked()
            }
        }
    }

    private suspend fun validateLocalBackupOwners(payload: DalappBackupPayload) {
        val handoffs = handoffDao.all()
        val byId = handoffs.associateBy { it.id }
        val byReceipt = handoffs.associateBy { it.receiptId }
        for (item in payload.conversations) {
            val existing = convDao.findById(item.id)
            if (existing != null && (existing.journalHomeKey != null || assistants.find(item.id) == null)) {
                throw BackupFormatException("备份中的好友编号与本机任务日志冲突")
            }
            if (local.isRunning(item.id) || delegations.involves(item.id)) {
                throw BackupRestoreBusyException("请等待相关好友结束回复或委托后再恢复。")
            }
            // The message query binds the list twice; keep it below SQLite's smallest supported limit.
            for (history in item.received) {
                val log = journal("", history.first())
                val existingLog = convDao.findById(log.id)
                if (existingLog != null && (existingLog.journalHomeKey == null ||
                        existingLog.journalHomeKey != assistants.find(item.id)?.memoryKey || local.isRunning(log.id)) ||
                    history.map { it.id }.chunked(400).any { convDao.hasForeignMessageIds(log.id, it) }) {
                    throw BackupFormatException("备份中的好友通讯与本机记录冲突")
                }
            }
            for (ids in item.copy(received = emptyList()).backupMessages().map { it.id }.chunked(400)) {
                if (convDao.hasForeignMessageIds(item.id, ids)) {
                    throw BackupFormatException("备份中的消息属于本机其他好友或任务日志")
                }
            }
            for (ids in item.replyVersions.values.asSequence().flatten().map { it.id }.chunked(400)) {
                if (versions.hasForeignVersionIds(item.id, ids)) {
                    throw BackupFormatException("备份中的回复版本属于本机其他好友或任务日志")
                }
            }
            if (item.assistant.delegations.any { card ->
                    byId[card.id]?.ownerId?.let { it != item.id } == true ||
                        byReceipt[card.receiptId]?.ownerId?.let { it != item.id } == true
                }) {
                throw BackupFormatException("备份中的委托属于本机其他好友")
            }
        }
    }

    private suspend fun validateBackupModelOwners(profiles: List<ProviderProfile>) {
        if (profiles.isEmpty()) return
        val owners = providerDao.getModels().associate { it.id to it.profileId }
        if (profiles.any { profile -> profile.models.any { owners[it.id]?.let { owner -> owner != profile.id } == true } }) {
            throw BackupFormatException("备份中的模型编号已属于本机其他模型服务")
        }
    }

    private suspend fun withMemoryLocks(spaces: Iterator<MarkdownMemoryRepository>, action: suspend () -> Unit) {
        if (!spaces.hasNext()) return action()
        val space = spaces.next()
        space.workspace.files.exclusive {
            space.files.exclusive { withMemoryLocks(spaces, action) }
        }
    }

    private fun ConversationBackupItem.mapBackupAttachments(transform: (MessageAttachment) -> MessageAttachment): ConversationBackupItem {
        fun mapMessage(message: AgentMessage) = message.copy(attachments = message.attachments.map(transform), isStreaming = false)
        return copy(
            messages = messages.map(::mapMessage),
            received = received.map { it.map(::mapMessage) },
            replyVersions = replyVersions.mapValues { (_, versions) -> versions.map { it.copy(messages = it.messages.map(::mapMessage)) } },
            assistant = assistant.copy(delegations = assistant.delegations.map { card ->
                card.copy(images = card.images.map(transform).filter { it.localPath.isNotEmpty() })
            }),
        )
    }

    private suspend fun restoreLocked(payload: DalappBackupPayload, workspaces: Map<String, MarkdownMemoryRepository>) {
        val files = StagedFileWrites()
        val stagedAttachments = HashMap<java.io.File, ByteArray>()
        val attachmentPaths = payload.attachments.mapValues { (_, bytes) ->
            // Archive names are only references, never paths on this installation.
            val target = java.io.File(attachmentStore.root.canonicalFile, "restored-${DalappBackupCodec.sha256Hex(bytes)}")
            if (java.nio.file.Files.isSymbolicLink(target.toPath())) throw BackupFormatException("备份附件与本机文件冲突")
            if (target.exists()) {
                if (!target.isFile || target.length() != bytes.size.toLong() || !target.readBytes().contentEquals(bytes)) {
                    throw BackupFormatException("备份附件与本机文件冲突")
                }
            } else {
                val prior = stagedAttachments.putIfAbsent(target, bytes)
                if (prior == null) files.put(target, bytes)
                else if (!prior.contentEquals(bytes)) throw BackupFormatException("备份包含冲突的附件")
            }
            target.path
        }
        fun localAttachment(attachment: MessageAttachment): MessageAttachment = if (attachment.localPath.isEmpty()) attachment
            else attachment.copy(localPath = attachmentPaths.getValue(attachment.localPath))
        val restored = payload.copy(
            conversations = payload.conversations.map { it.mapBackupAttachments(::localAttachment) },
            groups = payload.groups.map { it.mapAttachments(::localAttachment) },
        )
        val sharedRows = stageMemory(files, sharedMemory, payload.sharedMemories)
        val privateRows = workspaces.mapValues { (id, memory) ->
            stageMemory(files, memory, payload.assistantMemories[id].orEmpty())
        }
        for ((id, raw) in payload.skills) {
            val (file, text) = skillRepo.prepareSave(SkillMarkdownCodec.parse(id, raw))
            files.put(file, text.toByteArray(Charsets.UTF_8))
        }

        val priorLocalOrder = if (restored.conversations.isNotEmpty()) legacySidebarSeed() else emptyList()
        // Keep the previous catalog visible through staging and rollback, even if this is its first reader.
        val documents = if (payload.skills.isEmpty()) null else skillDocuments
        revokeWorkspaceAccess(workspaces.keys)
        val applied = files.apply()
        var settingsBefore: AppSettings? = null
        var settingsAfter: AppSettings? = null
        var settingsWritten = false
        val newOwners = workspaces.keys.filterNot(assistantMemory::containsKey)
        try {
            val nextSkills = documents?.let { skillRepo.listSkills() }
            preferences.update { current ->
                check(!current.webSearchUnavailable && !current.imageGenUnavailable) { "无法读取本机服务设置" }
                settingsBefore = current
                mergeRestoredSettings(current, restored, priorLocalOrder).also { settingsAfter = it }
            }
            settingsWritten = true
            // A Room update can expose new assistants to readers before the transaction returns.
            assistantMemory.putAll(workspaces)
            services.withServiceChanges({ restore(restored) }) {
                db.withTransaction {
                    restoreRows(restored, workspaces)
                    attachmentCleanup.enqueue(groups.restoreLocked(restored.groups).map { it.localPath })
                    local.queueResets(restored.conversations.map { PendingChatReset(it.id) } +
                        restored.groups.map { PendingChatReset(com.henry.dalapp.agent.groupConversation(it.id)) })
                    for ((id, rows) in privateRows) {
                        memoryDao.applyDocumentChanges(rows.map { it.path }, rows, workspaces.getValue(id).scope)
                    }
                    memoryDao.applyDocumentChanges(sharedRows.map { it.path }, sharedRows, sharedMemory.scope)
                    assistants.saveHome(AssistantHomeRow(user = restored.assistantHome.user))
                }
            }
            if (documents != null && nextSkills != null) documents.value = nextSkills
        } catch (e: Throwable) {
            newOwners.forEach { assistantMemory.remove(it) }
            // The caller already runs this region in NonCancellable.
            val rollbackFailures = mutableListOf<Throwable>()
            if (settingsWritten) {
                try {
                    preferences.update { current ->
                        check(current == settingsAfter) { "Settings changed before rollback" }
                        checkNotNull(settingsBefore)
                    }
                } catch (failure: Throwable) {
                    rollbackFailures.add(failure)
                }
            }
            try { applied.rollback(e) } catch (failure: RestoreIncompleteException) {
                rollbackFailures.addAll(failure.suppressed)
            }
            if (rollbackFailures.isNotEmpty()) {
                throw RestoreIncompleteException(e).apply { rollbackFailures.forEach { addSuppressed(it) } }
            }
            throw e
        }
        applied.finish()
        attachmentCleanup.drainAfterCommit()
    }

    internal fun mergeRestoredSettings(current: AppSettings, payload: DalappBackupPayload,
        priorLocalOrder: List<String> = emptyList(),
    ): AppSettings {
        val imported = payload.conversations.sortedWith(compareBy<ConversationBackupItem> { it.sidebarPosition }
            .thenByDescending { it.pinned }.thenBy { it.title }.thenBy { it.id }).map { it.id }
        val order = current.assistantSidebarOrder
        val restoredOrder = if (imported.isEmpty()) order
            else AssistantSidebarOrder.restore((order.orEmpty() + priorLocalOrder).distinct(), imported)
        val restored = payload.settings.copy(lastConversationId = current.lastConversationId, assistantSidebarOrder = restoredOrder)
        if (payload.includeSecrets) return restored
        return restored.copy(
            webSearch = restored.webSearch.preserveSecretsFrom(current.webSearch),
            imageGen = restored.imageGen.preserveSecretsFrom(current.imageGen),
        )
    }

    // Read file references without replaying the old provider/tool payloads.
    private suspend fun historyAttachmentPaths(owner: String): List<String> = buildList {
        for (row in convDao.historyAttachmentLists(owner)) {
            addAll(AgentJson.decodeFromString<List<MessageAttachment>>(row).map { it.localPath })
        }
        for (version in versions.get(owner)) {
            val files = version.payload?.let { AgentJson.parseToJsonElement(it).jsonObject["attachments"] } ?: continue
            addAll(AgentJson.decodeFromJsonElement<List<MessageAttachment>>(files).map { it.localPath })
        }
        for (card in handoffDao.owned(owner)) {
            addAll(AgentJson.decodeFromString<List<MessageAttachment>>(card.imagesJson).map { it.localPath })
        }
    }

    private suspend fun restoreRows(payload: DalappBackupPayload, workspaces: Map<String, MarkdownMemoryRepository>) {
        val readingMarks = local.positions().associateBy { it.owner }
        for (item in payload.conversations) {
            attachmentCleanup.enqueue(historyAttachmentPaths(item.id))
            handoffDao.forget(item.id)
            convDao.upsert(
                ConversationEntity(
                    id = item.id,
                    title = item.title,
                    presetId = item.presetId,
                    reasoningLevel = item.reasoningLevel,
                    approvalMode = item.approvalMode,
                    createdAt = item.createdAt,
                    updatedAt = item.updatedAt,
                ),
            )
            val importedExpression = item.assistant.expression
            val existing = assistants.find(item.id)
            val expressionJson = when {
                importedExpression == null && existing != null -> existing.expressionJson
                else -> {
                    val restored = (importedExpression ?: AssistantBackupExpression()).restore()
                    val localExpression = existing?.expression()
                    (if (localExpression == null) restored else restored.copy(
                        images = localExpression.images, speech = localExpression.speech,
                    )).storageJson()
                }
            }
            assistants.update(AssistantRow(item.id, item.assistant.identity, item.assistant.soul,
                workspaces.getValue(item.id).scope, expressionJson))
            if (importedExpression != null) {
                assistants.removePortraits(item.id)
                for ((id, bytes) in payload.assistantPortraits[item.id].orEmpty()) {
                    assistants.savePortrait(AssistantPortraitRow(item.id, id, bytes))
                }
            }
            val home = workspaces.getValue(item.id).scope
            for (old in convDao.received(home)) {
                attachmentCleanup.enqueue(historyAttachmentPaths(old.id))
                convDao.deleteById(old.id)
            }
            for (history in item.received) {
                val log = journal(home, history.first())
                convDao.startConversation(log, history.mapIndexed { index, msg -> msg.toEntity(log.id, index) })
            }
            for (handoff in item.assistant.delegations) handoffDao.insert(handoff.archived().row())
            val entities = item.messages.mapIndexed { idx, msg -> msg.toEntity(item.id, idx) }
            convDao.replaceMessages(item.id, entities, item.updatedAt)
            for ((questionId, archived) in item.replyVersions) {
                // Insert oldest first so the read order is preserved after a backup round trip.
                for (version in archived.asReversed()) {
                    val state = if (version.interrupted) ReplyVersionRow.INTERRUPTED else ReplyVersionRow.SUPERSEDED
                    versions.insert(ReplyVersionRow(version.id, questionId, state))
                    versions.insertMessages(version.messages.mapIndexed { index, message ->
                        message.versionRow(version.id, index)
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
