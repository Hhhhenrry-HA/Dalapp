package com.henry.dalapp.feature.chat

import com.henry.dalapp.host.ActiveToolCalls
import com.henry.dalapp.designsystem.R as DesignR
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.henry.dalapp.env.conversationTools
import com.henry.dalapp.env.AssistantEntry
import com.henry.dalapp.agent.TurnConclusion
import com.henry.dalapp.env.GroupFileSnapshot
import com.henry.dalapp.feature.chat.browser.BrowserHost
import com.henry.dalapp.feature.chat.browser.BrowserTools
import com.henry.dalapp.agent.GroupTurn
import com.henry.dalapp.storage.PendingGroupRun
import com.henry.dalapp.agent.GroupOutput
import com.henry.dalapp.agent.ContextBudget
import com.henry.dalapp.session.TaskAlerts
import com.henry.dalapp.tasks.ScheduledTask
import com.henry.dalapp.tasks.TaskController
import com.henry.dalapp.tasks.TaskKind
import com.henry.dalapp.tasks.TaskResult
import com.henry.dalapp.tasks.TaskRun
import com.henry.dalapp.tasks.RunStatus
import com.henry.dalapp.tasks.canResumeTask
import com.henry.dalapp.tasks.scheduleTools
import com.henry.dalapp.speech.SpeechEngine
import com.henry.dalapp.speech.SpeechStore
import com.henry.dalapp.storage.ReplyVersion
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AgentRunEvent
import com.henry.dalapp.agent.AgentRunner
import com.henry.dalapp.agent.TurnEffects
import com.henry.dalapp.agent.referenceImages
import com.henry.dalapp.agent.InterruptedReply
import com.henry.dalapp.agent.CompletionState
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.AssistantAvailability
import com.henry.dalapp.agent.AssistantConnection
import com.henry.dalapp.agent.AssistantWork
import com.henry.dalapp.agent.DelegationBlock
import com.henry.dalapp.agent.DelegationTarget
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.storage.PhoneQuestion
import com.henry.dalapp.storage.PhoneTurns
import kotlinx.coroutines.CompletableDeferred
import com.henry.dalapp.agent.ApprovalRequester
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.ContextCompactor
import com.henry.dalapp.agent.DalappPrompts
import com.henry.dalapp.agent.DeliverResponseConfig
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.DirectLlmClient
import com.henry.dalapp.agent.ToolReceipts
import com.henry.dalapp.agent.latestTaskPlan
import com.henry.dalapp.agent.ContextProjection
import com.henry.dalapp.agent.ConversationUsage
import com.henry.dalapp.agent.CompactionFailure
import com.henry.dalapp.agent.CompactionRun
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.mapLatest
import com.henry.dalapp.agent.ImageGenClient
import com.henry.dalapp.agent.chatMedia
import com.henry.dalapp.agent.enableExpression
import com.henry.dalapp.storage.readGroupGuestPortrait
import com.henry.dalapp.agent.canDraw
import com.henry.dalapp.agent.LlmChatRequest
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.SkillActivationProjector
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolRegistry
import com.henry.dalapp.agent.UpdateProfileTool
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.storage.Delegation
import com.henry.dalapp.storage.DelegationStatus
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import com.henry.dalapp.agent.WebToolsClient
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.assembleAssistantTools
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.session.resolvePreset
import com.henry.dalapp.session.AssistantWorkspaces
import com.henry.dalapp.session.ExecutionEnvironments
import com.henry.dalapp.session.GenerationState
import com.henry.dalapp.session.McpToolbox
import com.henry.dalapp.session.SettingsState
import com.henry.dalapp.session.SkillCatalog
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.compactionPolicy
import com.henry.dalapp.storage.summaryPreset
import com.henry.dalapp.storage.ManualCompaction
import com.henry.dalapp.tasks.forSchedule
import com.henry.dalapp.agent.ContinuationIdentity
import com.henry.dalapp.storage.ConversationSummary
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.MessageSearchHit
import com.henry.dalapp.storage.LocalDraft
import com.henry.dalapp.storage.turnAttachmentTool
import com.henry.dalapp.agent.ProviderRequestException
import com.henry.dalapp.agent.ReplyIssue
import com.henry.dalapp.agent.MODEL_RETRY_MAX_WAIT_MS
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.delay
import com.henry.dalapp.media.WorkspaceImageSnapshot
import com.henry.dalapp.media.AttachmentImporter
import com.henry.dalapp.media.GallerySaver
import com.henry.dalapp.media.SpeechOutput
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import com.henry.dalapp.session.GenerationHost
import com.henry.dalapp.session.GenerationPhase
import com.henry.dalapp.session.GenerationProgress
import com.henry.dalapp.session.GenerationStopped
import com.henry.dalapp.session.GenerationUnavailable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

data class MediaUiState(
    val draft: ChatDraft = ChatDraft(),
    val speakingMessageId: String? = null,
)

data class ChatRetry(val event: AgentRunEvent.ModelRetry, val retryAt: Long)

/** 聊天页的全部状态。 */
const val QUICK_REPLY_TEXT_LIMIT = 16_000

data class ChatUiState(
    val settings: AppSettings = AppSettings(),
    val currentConversation: ConversationSummary? = null,
    val messages: List<AgentMessage> = emptyList(),
    val streamingMessage: AgentMessage? = null,
    val retry: ChatRetry? = null,
    val runningTools: ActiveToolCalls? = null,
    val pendingApproval: PendingApproval? = null,
    val providerProfiles: List<ProviderProfile> = emptyList(),
    val activePreset: ModelPreset? = null,
    val activeReasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val activeApprovalMode: ApprovalMode = ApprovalMode.ASK,
    val contextUsage: ContextUsage = ContextUsage.Pending,
    val committedUsage: ConversationUsage = ConversationUsage(),
    val isGenerating: Boolean = false,
    val runId: String? = null,
    val activities: Map<String, AssistantActivity> = emptyMap(),
    val delegations: Map<String, Delegation> = emptyMap(),
    val saving: Boolean = false,
    val isCompacting: Boolean = false,
    val translatingMessageId: String? = null,
    val errorBanner: String? = null,
    val workspaceStatus: EnvironmentStatus? = null,
    val media: MediaUiState = MediaUiState(),
    val ready: Boolean = false,
    val versions: Map<String, List<ReplyVersion>> = emptyMap(),
    val taskPlan: TaskPlanUiState? = null,
)

/** 进程内唯一的本机聊天状态；页面重建只重新订阅，不重发或恢复正在运行的请求。 */
@OptIn(ExperimentalCoroutinesApi::class)
@Inject
@SingleIn(AppScope::class)
class LocalChat(
    private val application: android.app.Application,
    val fleet: com.henry.dalapp.storage.HostFleet,
    private val repo: DalappRepository,
    private val llmClient: DirectLlmClient,
    private val runner: AgentRunner,
    private val compactor: ContextCompactor,
    private val webTools: WebToolsClient,
    private val imageGen: ImageGenClient,
    private val attachmentImporter: AttachmentImporter,
    speechOutput: SpeechOutput,
    private val speechStore: SpeechStore,
    speechEngine: SpeechEngine,
    private val alerts: TaskAlerts,
    private val tasks: TaskController,
    private val gallerySaver: GallerySaver,
    private val session: ChatSession,
    private val environments: ExecutionEnvironments,
    private val skillCatalog: SkillCatalog,
    private val mcp: McpToolbox,
    private val messages: UiMessages,
    private val generation: GenerationState,
    settingsState: SettingsState,
    appScope: CoroutineScope,
    private val host: GenerationHost,
) {
    private val scope = CoroutineScope(appScope.coroutineContext + Dispatchers.Main.immediate)

    internal val issueDismissals = ChatIssueDismissals()
    internal val systemDraftInbox = SystemDraftInbox()
    private val settings = settingsState.settings
    private val activeConvId = session.activeConversationId

    val readingPositions = ChatReadingPositions { mark ->
        scope.launch {
            try {
                repo.saveReadingMark(mark)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { messages.toast("阅读位置未保存，请检查可用空间") }
        }
    }
    val restored = MutableStateFlow<Boolean?>(false)
    private val editors = mutableMapOf<String?, ChatDraft>()
    private fun editor(id: String?) = editors.getOrPut(id) { ChatDraft(id, changed = ::persistDraft) }

    // A pending write keeps only the newest text for its owner. A send joins it before transferring files.
    private val pendingDrafts = mutableMapOf<String, LocalDraft>()
    private val writers = mutableMapOf<String, Job>()
    val systemDrafts = systemDraftInbox.state
    fun consumeSystemDraft(target: String, id: String) = systemDraftInbox.consume(target, id)
    fun discardPendingDrafts(owner: String) = systemDraftInbox.remove(owner)

    fun offerSystemDraft(draft: SystemDraft): Boolean {
        val destination = SystemDestination.of(draft.target)
        if (restored.value != true || draft.target.isBlank() || draft.action == "choose" ||
            !destination.supports(draft.action, draft.files.isNotEmpty())) return false
        when (destination) {
            SystemDestination.PHONE -> if (draft.target in deleting ||
                session.conversations.value.none { it.id == draft.target && it.isAssistant }) return false
            SystemDestination.GROUP -> if (groups.roster.value?.any {
                com.henry.dalapp.agent.groupConversation(it.id) == draft.target
            } != true) return false
            SystemDestination.HOST -> {
                val owner = HostedId.parse(draft.target) ?: return false
                val host = fleet.devices.value.values.singleOrNull { it.paired && it.serverId == owner.server } ?: return false
                if (host.assistants.none { it.id == owner.assistant }) return false
            }
        }
        return systemDraftInbox.offer(draft)
    }

    private fun persistDraft(snapshot: LocalDraft) {
        val owner = snapshot.owner ?: return
        pendingDrafts[owner] = snapshot
        if (writers[owner]?.isActive == true) return
        writers[owner] = scope.launch {
            while (true) {
                val next = pendingDrafts.remove(owner) ?: break
                try {
                    repo.saveDraft(next)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    editors[owner]?.error = "草稿未能保存在本机。请检查可用空间，离开前先复制文字。"
                }
            }
        }
    }

    fun restoreEditors() {
        if (restored.value != false) return
        restored.value = null
        scope.launch {
            try {
                session.restoreSelection()
                repo.delegations.recover()
                val drafts = repo.loadDrafts()
                readingPositions.restore(repo.loadReadingMarks())
                for (draft in drafts) editors[draft.owner] = ChatDraft(draft.owner, draft, ::persistDraft)
                repo.recoverInterruptedRuns(
                    "上次回复中断，未自动重发消息或批准操作。没有回执的操作可能已经执行，请先到对应设备核对结果。",
                )
                restored.value = true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { restored.value = false }
        }
    }
    private var deleting by mutableStateOf(emptySet<String>())
    val removals = ChatRemovalQueue()
    // Main-confined. Each operation is published before its first suspension and removed only
    // when cleanup finishes. Switching pages merely changes which stream we collect.
    private val runs = MutableStateFlow<Map<String, ChatRun>>(emptyMap())
    private val translatingId = MutableStateFlow<String?>(null)
    private fun busy(id: String) = id in deleting || id in runs.value || generation.isBusy(id)
    private fun replyingNotice(id: String) {
        val name = session.conversations.value.firstOrNull { it.id == id }?.title
        messages.toast(if (name.isNullOrBlank()) application.getString(DesignR.string.status_busy)
            else application.getString(DesignR.string.status_busy_named, name))
    }
    private fun cannotDelete(id: String) = busy(id) || runs.value.values.any { it.delegation?.ownerId == id }

    private fun register(run: ChatRun) {
        check(run.id !in runs.value)
        runs.value += run.id to run
    }

    private fun unregister(run: ChatRun) {
        if (runs.value[run.id] === run) runs.value -= run.id
        if (run.awaitHandoffs.isNotEmpty()) publishContinuations()
    }

    private val selectedRun = combine(activeConvId, runs) { id, active -> active[id] }.distinctUntilChanged()
    private val runtimeFlow = selectedRun.flatMapLatest { it?.display ?: flowOf(null) }
    private val activities = runs.flatMapLatest { active ->
        if (active.isEmpty()) flowOf(emptyMap<String, AssistantActivity>())
        else combine(active.values.map { it.activity }) { values ->
            buildMap {
                active.values.forEachIndexed { index, run ->
                    put(run.id, values[index])
                    put(run.assistantId, values[index])
                }
            }
        }
    }
    private val cards = activeConvId.flatMapLatest { owner ->
        if (owner == null) flowOf(null to emptyMap<String, Delegation>())
        else repo.delegations.observe(owner).map { owner to it }
    }

    init { restoreEditors() }

    val speech = ChatSpeech(speechStore, speechEngine, speechOutput, scope, messages, string = { application.getString(it) },
        rate = { settings.value.ttsSpeechRate },
        resolveAuthor = { owner ->
            val hosted = HostedId.parse(owner)
            if (hosted == null) repo.profileFor(owner).expression
            else hostedSpeechProfile(fleet.devices.value.values, hosted)
        },
        isCurrent = { editors[it.owner] === it && it.owner == activeConvId.value })
    val groups = GroupChat(scope, application.resources, repo, fleet, generation, host, messages, attachmentImporter, systemDraftInbox,
        ::runGroupMember, ::inspectGroupMember, onReplyCommitted = { groupId, event ->
            speech.autoRead(com.henry.dalapp.agent.groupConversation(groupId), event.writtenForSpeech())
        })

    private val versionFlow = activeConvId.flatMapLatest { id ->
        if (id == null) flowOf(null to emptyMap<String, List<ReplyVersion>>())
        else repo.observeReplyVersions(id).map { id to it }
    }
    private val messagesFlow = activeConvId.flatMapLatest { id ->
        if (id == null) flowOf(null to PrivateChatTranscript())
        else combine(repo.observeMessages(id).map { PrivateChatTranscript(it) }, repo.observeRegenerationDraft(id)) { history, pending ->
            id to history.showing(pending)
        }
    }.stateIn(scope, SharingStarted.Eagerly, null to PrivateChatTranscript())

    private val preludes = mutableMapOf<String, NextTurnPrelude>()
    private fun nextPrelude(id: String) = preludes.getOrPut(id) { NextTurnPrelude() }
    private val currentAssistant = session.selection.map { it.currentConversation?.takeIf { c -> c.isAssistant }?.id }
        .distinctUntilChanged()
    private val privateChanges = currentAssistant.flatMapLatest { id ->
        if (id == null) flowOf(Unit) else repo.observeProfile(id).flatMapLatest {
            repo.memoryFor(id).observeChanges().map { Unit }
        }
            .catch { if (it !is IllegalStateException || repo.getConversation(id)?.isAssistant == true) throw it else emit(Unit) }
    }
    private val promptChanges = combine(privateChanges, repo.sharedMemory.observeChanges(), speechStore.config,
        mcp.sshMcp.services) { _, _, _, _ -> Unit }
    private val contextDependencies = combine(
        skillCatalog.skills, mcp.discovered, mcp.servers, promptChanges, environments.sshEnvironments,
    ) { _, _, _, _, _ -> Unit }

    // Reprice only committed changes and the selected turn's boundaries, never streamed tokens.
    private val contextInputs = combine(messagesFlow, session.selection, settings, contextDependencies,
        selectedRun) { history, selection, settings, _, running ->
        val owner = selection.currentConversation?.takeIf { it.isAssistant && it.id == history.first }?.id
        val preview = owner?.takeUnless { it == running?.id }?.let(::nextPrelude)
        ContextInput(owner, history.second.visible, selection.activePreset?.copy(reasoningLevel = selection.reasoningLevel),
            settings, repo.workspaceStatusFor(selection.currentConversation), preview)
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private val contextWithUsage = contextInputs.filterNotNull().mapLatest { input ->
        val preset = input.preset ?: return@mapLatest ContextDisplay(input, null)
        val owner = input.owner ?: return@mapLatest ContextDisplay(input, null)
        val tail = input.nextTurn?.forRequest(input.settings.deliverResponse, preset).orEmpty()
        try {
            environments.forTurn(owner).use { env ->
                val request = requestFor(input.messages, preset, owner, env, input.settings)
                val projection = withContext(Dispatchers.Default) {
                    ContextProjection.project(if (tail.isEmpty()) request else request.copy(messages = request.messages + tail))
                }
                ContextDisplay(input, projection)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            messages.error("暂时无法计算上下文用量，请检查工作区与记忆文件。")
            ContextDisplay(input, null)
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private val metaFlow = combine(translatingId, messages.error, speech.speakingId, ::MetaSlice)

    val uiState: StateFlow<ChatUiState> = combine(
        settings,
        session.selection,
        session.providerProfiles,
        messagesFlow,
        runtimeFlow,
    ) { s, sel, profiles, msgs, rt ->
        if (sel.currentConversation?.id != msgs.first || activeConvId.value != msgs.first) null
        else DataSlice(s, sel, profiles, msgs.second, rt)
    }.filterNotNull().combine(restored.filter { it == true }) { data, _ -> data }
        .combine(metaFlow) { data, meta ->
        val id = data.selection.currentConversation?.id
        ChatUiState(
            ready = true,
            settings = data.settings,
            currentConversation = data.selection.currentConversation,
            messages = data.transcript.visible,
            committedUsage = data.transcript.usage,
            providerProfiles = data.profiles,
            activePreset = data.selection.activePreset,
            activeReasoningLevel = data.selection.reasoningLevel,
            activeApprovalMode = data.selection.approvalMode,
            translatingMessageId = meta.translatingId,
            errorBanner = meta.errorBanner,
            workspaceStatus = repo.workspaceStatusFor(data.selection.currentConversation),
            media = MediaUiState(editor(id), meta.speakingId),
        ).withRuntime(data.runtime)
    }.combine(combine(contextWithUsage, contextInputs, ::Pair)) { state, (reading, current) ->
        state.copy(contextUsage = reading?.forState(state, current) ?: ContextUsage.Pending)
    }.combine(versionFlow) { state, (owner, versions) ->
        if (owner == state.currentConversation?.id) state.copy(versions = versions) else state
    }.combine(activities) { state, active -> state.copy(activities = active) }
        .combine(cards) { state, (owner, entries) ->
        state.copy(delegations = if (owner == state.currentConversation?.id) entries else emptyMap())
    }.combine(fleet.devices) { state, devices ->
        val remote = state.delegations.values.mapNotNull { item ->
            if (!item.status.active) return@mapNotNull null
            val key = com.henry.dalapp.host.HostedId.parse(item.targetId) ?: return@mapNotNull null
            val device = devices.values.singleOrNull { it.serverId == key.server && it.online } ?: return@mapNotNull null
            val run = device.assistants.singleOrNull { it.id == key.assistant }?.active ?: return@mapNotNull null
            if (run.id != item.id || run.total <= 0 || run.done !in 0..run.total) return@mapNotNull null
            item.targetId to AssistantActivity(run.id, item.title,
                if (run.status == "APPROVAL") GenerationPhase.APPROVAL else GenerationPhase.GENERATING,
                conversationId = item.targetId, issuerId = item.ownerId,
                delegationProgress = DelegationProgress(item.id, run.done, run.total))
        }
        if (remote.isEmpty()) state else state.copy(activities = state.activities + remote)
    }.stateIn(scope, SharingStarted.Eagerly, ChatUiState())

    // ---- 对话 ----

    private fun ChatUiState.withRuntime(display: ChatRun.Display?): ChatUiState {
        val rt = display?.takeIf { it.run.id == currentConversation?.id } ?: return this
        val stream = rt.streamingMessage
        return copy(
            streamingMessage = stream,
            retry = rt.retry.takeIf { stream?.isStreaming == true },
            runningTools = rt.runningTools,
            pendingApproval = rt.pendingApproval,
            isGenerating = !rt.saving,
            runId = rt.run.runId,
            taskPlan = rt.plan.takeIf { rt.run.scheduled == null && rt.run.delegation == null },
            saving = rt.saving,
            isCompacting = rt.isCompacting,
        )
    }

    /** Task details observe the journal while the page is open, never the assistant selection or editor. */
    fun taskJournal(id: String): kotlinx.coroutines.flow.Flow<ChatUiState> {
        val runtime = runs.map { it[id] }.distinctUntilChanged().flatMapLatest { it?.display ?: flowOf(null) }
        val media = MediaUiState()
        return combine(repo.observeTaskJournal(id), repo.observeMessages(id), runtime, settings, speech.speakingId) {
                record, history, display, prefs, speaking ->
            ChatUiState(
                ready = true,
                settings = prefs,
                currentConversation = record,
                messages = history,
                workspaceStatus = repo.workspaceStatusFor(record),
                media = media.copy(speakingMessageId = speaking),
            ).withRuntime(display)
        }
    }

    enum class RecordOpen { OPENED, MISSING, SUPERSEDED }

    suspend fun openRecord(id: String, current: () -> Boolean, onChat: () -> Unit, onJournal: (String) -> Unit): RecordOpen {
        val ready = restored.filterNotNull().first()
        val record = if (ready && id !in deleting) repo.getConversation(id) else null
        // A superseded lookup is not a missing conversation. Check before mutating the active editor.
        if (!current()) return RecordOpen.SUPERSEDED
        if (record == null || id in deleting) return RecordOpen.MISSING
        if (record.isAssistant) {
            selectConversation(id)
            onChat()
        } else {
            speech.cancelInput()
            speech.stop()
            readingPositions.openLatest = id
            onJournal(id)
        }
        return RecordOpen.OPENED
    }

    fun isSelected(id: String): Boolean = activeConvId.value == id

    fun selectConversation(id: String) {
        readingPositions.openLatest = null
        switchTo(id)
    }
    suspend fun createAssistant(name: String): String {
        check(restored.value == true)
        val release = checkNotNull(generation.tryAcquireChatOperation("create:${java.util.UUID.randomUUID()}"))
        try {
            return repo.createAssistant(name)
        } finally { release() }
    }

    private fun switchTo(id: String) {
        if (activeConvId.value != id) {
            messages.error.value = null
            speech.cancelInput()
            speech.stop()
        }
        session.selectConversation(id)
        scope.launch {
            try {
                repo.preferences.update { it.copy(lastConversationId = id) }
            } catch (e: java.io.IOException) {
                messages.toast("未能保存这次切换，下次启动可能回到上一个对话")
            }
        }
    }

    suspend fun deleteTaskJournal(id: String) {
        repo.deleteTaskJournal(id)
        readingPositions.forget(id)
    }

    fun deleteConversation(id: String, onDeleted: () -> Unit) {
        if (cannotDelete(id)) {
            messages.toast("请等当前操作完成，或先回到对话停止回复")
            return
        }
        val draft = editors[id]
        val text = draft?.text
        val files = draft?.attachments
        val conversation = session.conversations.value.firstOrNull { it.id == id } ?: return
        removals.stage("即将删除「${conversation.title.take(16)}」") {
            val current = editors[id]
            if (current?.text.orEmpty() != text.orEmpty() || current?.attachments.orEmpty() != files.orEmpty() ||
                session.conversations.value.firstOrNull { it.id == id } != conversation ||
                cannotDelete(id) || (current?.imports ?: 0) > 0) {
                messages.toast("对话有新内容或操作，已保留")
            } else commitConversationRemoval(id, onDeleted)
        }
    }

    private fun commitConversationRemoval(id: String, onDeleted: () -> Unit) {
        if (cannotDelete(id)) return
        val release = generation.tryAcquireChatOperation(id) ?: return messages.toast("正在处理其他操作，已保留对话。")
        deleting += id
        scope.launch {
            try {
                repo.deleteConversation(id)
                discardPendingDrafts(id)
                onDeleted()
                com.henry.dalapp.feature.chat.browser.BrowserHost.forget(id)
                val fallback = repo.ensureAssistant()
                if (activeConvId.value == id) selectConversation(fallback)
                preludes.remove(id)
                readingPositions.forget(id)
                editors.remove(id)
                writers.remove(id)
                pendingDrafts.remove(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.toast("未能完成删除，请检查对话列表后重试。")
            } finally {
                deleting -= id
                release()
            }
        }
    }

    fun selectPresetForCurrent(expected: ConversationSummary, preset: ModelPreset) {
        if (!expected.isAssistant || currentState()?.currentConversation != expected) return
        val owner = expected.id
        if (busy(owner)) return replyingNotice(owner)
        scope.launch {
            try { session.selectPreset(preset, owner, expected) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { messages.error(application.getString(R.string.chat_model_selection_failed)) }
        }
    }

    private fun currentState(): ChatUiState? = uiState.value.takeIf { it.currentConversation?.id == activeConvId.value }

    fun setReasoningLevel(level: ReasoningLevel) {
        val state = currentState() ?: return
        val convId = state.currentConversation?.takeIf { it.isAssistant }?.id ?: return
        val release = generation.tryAcquireChatOperation(convId) ?: return replyingNotice(convId)
        scope.launch {
            try { repo.updateConversation(convId) { it.copy(reasoningLevel = level) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { messages.error("未能保存思考强度，请核对当前设置。") }
            finally { release() }
        }
    }

    fun setApprovalMode(next: ApprovalMode) {
        val state = currentState() ?: return
        val id = state.currentConversation?.takeIf { it.isAssistant }?.id ?: return
        if (state.activeApprovalMode == next) return
        val release = generation.tryAcquireChatOperation(id) ?: return replyingNotice(id)
        scope.launch {
            try {
                repo.updateConversation(id) { it.copy(approvalMode = next) } ?: return@launch
                messages.toast("已切换为${next.labelZh}")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { messages.error("未能更改审批设置。请先核对当前模式。") }
            finally { release() }
        }
    }

    fun resolveApproval(owner: String, request: PendingApproval, approved: Boolean, note: String = "") {
        runs.value[owner]?.resolveApproval(request, approved, note)
    }

    fun clearError() {
        messages.error.value = null
    }

    fun showToast(message: String) = messages.toast(message)

    // ---- 发送与运行 ----

    fun sendMessage(draft: ChatDraft) {
        val text = draft.text.trim()
        val attachments = draft.attachments
        if ((text.isEmpty() && attachments.isEmpty()) || draft.imports > 0 || editor(activeConvId.value) !== draft) return
        if (attachments.any { it.kind == AttachmentKind.IMAGE } && currentState()?.activePreset?.supportsVision == false) {
            draft.error = "当前模型不能查看图片，请更换模型或移除图片。"
            return
        }
        if (speech.busy) return
        sendQuestion(draft, AgentMessage(role = MessageRole.USER, content = text, attachments = attachments))
    }

    /** The same live admission check serves the notification affordance, panel and actual send. Main thread. */
    fun canQuickReply(target: String): Boolean {
        if (restored.value != true || target != activeConvId.value || speech.busy || busy(target)) return false
        val state = currentState() ?: return false
        val owner = state.currentConversation?.takeIf { it.isAssistant && it.id == target } ?: return false
        val draft = state.media.draft
        return draft.owner == target && !draft.saving && draft.imports == 0 &&
            !state.activePreset?.model.isNullOrBlank() && state.workspaceStatus != null &&
            state.workspaceStatus == repo.workspaceStatusFor(owner)
    }

    /** An explicit inline reply has no claim on the composer or its files. Main thread only. */
    suspend fun quickReply(target: String, text: String, questionId: String, stillAuthorized: () -> Boolean = { true }): Boolean {
        if (text.isBlank() || text.length > QUICK_REPLY_TEXT_LIMIT || !stillAuthorized() || !canQuickReply(target)) return false
        val draft = editor(target)
        val saved = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val job = sendQuestion(draft, AgentMessage(id = questionId, role = MessageRole.USER, content = text.trim()), saved,
            stillAuthorized = stillAuthorized) ?: return false
        job.invokeOnCompletion { saved.complete(false) }
        return saved.await()
    }

    val phoneTurns: PhoneTurns = LocalPhoneTurns(runs, ::phoneQuestion)
    init { fleet.connectOwnerChats(phoneTurns, generation) }

    /** Off-screen submission never changes the visible selection, sends editor attachments, or
     * clears a phone draft. Only the job owning the existing generation slot can acknowledge it. */
    private suspend fun phoneQuestion(incoming: PhoneQuestion): HostReply {
        val owner = incoming.owner.id
        if (restored.value != true || busy(owner)) return HostReply(false, "BUSY")
        val receipt = CompletableDeferred<HostReply>()
        val job = sendQuestion(ChatDraft(owner), incoming.message, phone = PhoneSubmission(incoming, receipt))
            ?: return HostReply(false, "BUSY")
        job.invokeOnCompletion { receipt.complete(HostReply(false, "NOT_SAVED")) }
        return receipt.await()
    }

    private class PhoneSubmission(val question: PhoneQuestion, val receipt: CompletableDeferred<HostReply>)

    private fun sendQuestion(draft: ChatDraft, question: AgentMessage,
                             quick: CompletableDeferred<Boolean>? = null,
                             stillAuthorized: () -> Boolean = { true }, phone: PhoneSubmission? = null): Job? {
        return submit(draft, question.content.ifBlank { question.attachments.first().name },
            sendingDraft = quick == null && phone == null, phone = phone) { state, preset, run, env, prelude ->
            val owner = checkNotNull(draft.owner)
            fun validateQuickAuthorization() {
                if (quick != null && (owner != activeConvId.value || !stillAuthorized())) throw SelectionChanged()
            }
            validateQuickAuthorization()
            repo.deliverDelegationResults(owner)
            val history = repo.getMessages(owner)
            val enriched = repo.conversationHistory(owner).privateQuestion(question, history)
            val request = requestFor(history, preset.copy(reasoningLevel = state.activeReasoningLevel), owner, env,
                state.settings)
            val marker = prepareCheckpoint(run, request, pending = enriched, pendingTail = prelude)
            currentCoroutineContext().ensureActive()
            validateBeforeSend(state, owner)
            validateQuickAuthorization()
            val checkpoint = marker?.let { DalappRepository.PendingSummary(it, history) }
            if (phone != null) {
                withContext(NonCancellable) {
                    val result = phone.question.commit(enriched, history.lastOrNull()?.id, checkpoint)
                    phone.receipt.complete(result)
                    if (!result.ok) throw SelectionChanged()
                    owner
                }
            } else if (quick == null) {
                withContext(NonCancellable) {
                    repo.saveQuestion(owner, enriched, preset.id, checkpoint).also { draft.saved() }
                }
            } else {
                // Once committed, report saved even if the original broadcast or panel went away.
                withContext(NonCancellable) {
                    repo.saveQuestion(owner, enriched, preset.id, checkpoint, fromComposer = false).also { quick.complete(true) }
                }
            }
        }
    }

    private data class RepeatRequest(
        val question: String, val tail: String, val editedText: String?, val resume: Boolean,
        val versionId: String?, val versionTail: String?, val accepted: () -> Unit,
    )

    private class SelectionChanged : Exception()
    private class StaleReply : Exception()

    private suspend fun validateBeforeSend(state: ChatUiState, owner: String) {
        // Leaving this page is not a cancellation. Compare the captured assistant, never
        // the newly selected assistant's model, profile or approval state.
        val latest = repo.getConversation(owner) ?: throw SelectionChanged()
        val before = state.currentConversation ?: throw SelectionChanged()
        if (!latest.isAssistant || latest.approvalMode != state.activeApprovalMode || latest.presetId != before.presetId ||
            latest.reasoningLevel != state.activeReasoningLevel || repo.preferences.settings.first().compactionPolicy != state.settings.compactionPolicy) throw SelectionChanged()
    }

    fun repeatReply(questionId: String, expectedTail: String, editedText: String?, resume: Boolean,
                    versionId: String?, versionTail: String?, accepted: () -> Unit) {
        val id = activeConvId.value ?: return
        val state = currentState() ?: return
        val question = state.messages.lastOrNull { it.role == MessageRole.USER }
            ?.takeIf { it.id == questionId && it.delegationSource == null } ?: return
        val edit = editedText?.trim()?.takeUnless { it == question.content }
        if (edit != null && (resume || edit.isEmpty() && question.attachments.isEmpty())) return
        if (question.attachments.any { it.kind == AttachmentKind.IMAGE } && state.activePreset?.supportsVision == false) {
            editor(id).error = "当前模型无法查看原图，请切换模型。"
            return
        }
        if ((versionId != null || versionTail != null) && (!resume || versionId == null || versionTail == null)) return
        val request = RepeatRequest(questionId, expectedTail, edit, resume, versionId, versionTail, accepted)
        submit(editor(id), edit ?: question.content, replacement = request) { frozen, _, _, _, _ ->
            validateBeforeSend(frozen, id)
            id
        }
    }

    private fun submit(
        draft: ChatDraft,
        topic: String,
        sendingDraft: Boolean = false,
        replacement: RepeatRequest? = null,
        phone: PhoneSubmission? = null,
        persist: suspend (ChatUiState, ModelPreset, CompactionRun, AssistantWorkspaces, List<AgentMessage>) -> String,
    ): Job? {
        val state = phone?.question?.let { incoming ->
            ChatUiState(settings = incoming.settings, currentConversation = incoming.owner,
                activePreset = incoming.preset, providerProfiles = incoming.profiles,
                activeReasoningLevel = incoming.owner.reasoningLevel, activeApprovalMode = incoming.owner.approvalMode,
                workspaceStatus = repo.workspaceStatusFor(incoming.owner))
        } ?: currentState() ?: return null
        val owner = state.currentConversation?.takeIf { it.isAssistant }?.id ?: return null
        if (owner != draft.owner || draft.saving || draft.imports != 0) return null
        if (busy(owner)) {
            replyingNotice(owner)
            return null
        }
        val preset = state.activePreset
        if (preset == null || preset.model.isBlank()) {
            messages.error(application.getString(R.string.chat_model_required))
            return null
        }

        // Freeze what the user saw before the foreground service, checkpoint or approval can suspend.
        if (state.workspaceStatus == null || state.workspaceStatus != repo.workspaceStatusFor(state.currentConversation)) {
            draft.error = "这位好友的工作区不可用，请重新打开聊天。"
            return null
        }
        val env = environments.forTurn(owner)
        val release = generation.tryAcquireChatOperation(owner) ?: run {
            env.close()
            draft.error = "另一项操作还在进行，请稍后再发送。"
            return null
        }
        if (sendingDraft) removals.commitAttachments(draft)
        if (replacement == null && phone == null) {
            readingPositions.openLatest = owner
        }
        // A regeneration is a candidate version, not a published new reply in the original chat.
        val turn = ChatRun(owner, topic, ordinary = replacement == null, origin = phone?.question?.origin)
        register(turn)
        draft.saving = true
        draft.error = null
        if (phone == null) messages.error.value = null
        return scope.launch {
            turn.job = currentCoroutineContext().job
            var enteredHost = false
            try {
                host.run(GenerationProgress(owner)) {
                    enteredHost = true
                    try {
                        writers[owner]?.join()
                        // A revocation may have finished writing before the projection reached Compose.
                        val mode = checkNotNull(repo.getConversation(owner)).approvalMode
                        if (mode != state.activeApprovalMode) {
                            draft.error = "审批设置已更改，请核对后再发送。"
                            return@run
                        }
                        if (phone != null) {
                            val access = phone.question.checkAccess()
                            if (!access.ok) { phone.receipt.complete(access); return@run }
                            if (repo.getConversation(owner) != phone.question.owner) throw SelectionChanged()
                        }
                        val run = compressionRun(state, preset, turn)
                        val delivery = state.settings.deliverResponse
                        val prelude = if (replacement?.resume == true) emptyList() else nextPrelude(owner).forRequest(delivery, preset)
                        val id = persist(state, preset, run, env, prelude)
                        check(id == owner)
                        turn.committed.value = true
                        val continuation = replacement?.takeIf { it.resume }?.let {
                            repo.beginReplyContinuation(id, it.question, it.tail, it.versionId, it.versionTail) ?: throw StaleReply()
                        }
                        val history = if (replacement?.versionId != null) checkNotNull(continuation).history
                        else replacement?.takeUnless { it.resume }?.let {
                            repo.beginRegeneration(id, it.question, it.tail, it.editedText) ?: throw StaleReply()
                        }
                        draft.saving = false
                        if (replacement != null) {
                            readingPositions.openLatest = owner
                            replacement.accepted()
                        }
                        if (prelude.isNotEmpty()) preludes.remove(id)
                        runAgent(turn, preset, state.activeReasoningLevel, mode, env, run, delivery, prelude, history, continuation)
                    } finally { withContext(NonCancellable + Dispatchers.IO) { env.close() } }
                }
            } catch (_: GenerationUnavailable) {
                draft.error = "无法启动后台任务，请回到应用后重试。草稿已保留。"
            } catch (_: DalappRepository.HistoryChanged) {
                draft.error = "压缩期间对话有变化，已保留草稿。请核对后重新发送。"
            } catch (e: CompactionFailure) {
                draft.error = "${e.reason}草稿已保留。"
            } catch (_: SelectionChanged) {
                draft.error = "压缩期间会话或设置有变化，请核对后重新发送。"
            } catch (_: StaleReply) {
                draft.error = "这条回复已经变更，请重新打开消息操作栏。"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                draft.error = "消息未保存，请检查存储空间后重试。"
            } finally {
                draft.saving = false
                try { if (!enteredHost) env.close() }
                finally { unregister(turn); release() }
            }
        }
    }

    fun clearPrivateHistory(owner: String, expectedLastId: String) {
        val state = currentState() ?: return
        if (state.currentConversation?.takeIf { it.isAssistant }?.id != owner) return
        if (cannotDelete(owner) || owner in continuationState.value) {
            return messages.toast("请先停止当前操作或等待委托结束，再清空聊天记录。")
        }
        val release = generation.tryAcquireChatOperation(owner)
            ?: return messages.toast("请先停止当前操作，再清空聊天记录。")
        scope.launch {
            try {
                repo.clearPrivateHistory(owner, expectedLastId)
                readingPositions.forget(owner)
                if (activeConvId.value == owner) {
                    clearError()
                    editors[owner]?.error = null
                    messages.toast("聊天记录已清空")
                }
            } catch (e: CancellationException) { throw e }
            catch (_: DalappRepository.HistoryChanged) { messages.toast("聊天记录已变化，请重新确认。") }
            catch (_: DalappRepository.PrivateHistoryBusy) { messages.toast("请先停止当前操作，再清空聊天记录。") }
            catch (_: DalappRepository.HandoffInProgress) { messages.toast("委托还在进行，请等待完成或先停止委托。") }
            catch (_: Exception) { messages.toast("未能确认清空结果，请重新打开聊天查看。") }
            finally { release() }
        }
    }

    fun deleteMessage(messageId: String) {
        val convId = currentState()?.currentConversation?.id ?: return
        if (busy(convId)) return
        removals.stage("即将删除这条消息") {
            if (busy(convId)) {
                messages.toast("对话正在处理请求，已保留消息")
            } else commitMessageRemoval(convId, messageId)
        }
    }

    private fun commitMessageRemoval(convId: String, messageId: String) {
        val release = generation.tryAcquireChatOperation(convId) ?: return messages.toast("已保留这条消息。")
        scope.launch {
            try {
                repo.deleteMessage(convId, messageId)
            } catch (_: DalappRepository.HandoffInProgress) {
                messages.toast("委托还在进行，请先等待完成或停止对方的工作。")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                editors[convId]?.error = "删除消息失败，请稍后重试。"
            } finally { release() }
        }
    }

    /** Stop only the operation shown when the user tapped, never a successor or a newly selected chat. */
    fun stopRun(runId: String): Boolean {
        val run = runs.value.values.firstOrNull { it.runId == runId } ?: return false
        if (run.scheduled != null) tasks.stop(runId) else run.job?.cancel(GenerationStopped()) ?: return false
        return true
    }

    /** The worker holds the same chat reservation as an interactive generation. */
    suspend fun executeScheduled(task: ScheduledTask, run: TaskRun, windowEnding: () -> Boolean, effects: TurnEffects): TaskResult {
        if (restored.filterNotNull().first() != true) return TaskResult.failure("未能恢复对话记录，请重新打开应用。")
        val spec = task.spec
        val assistantId = spec.assistantId
        val owner = assistantId?.let { repo.getConversation(it) }
        if (assistantId == null || owner?.isAssistant != true) {
            return TaskResult.failure("原好友已删除，请编辑任务并重新选择好友。")
        }
        if (spec.approval.forSchedule(owner.approvalMode) != spec.approval) {
            return TaskResult.failure("好友的审批设置已更改，请重新确认任务。")
        }
        val profiles = repo.getProviderProfiles()
        val preset = profiles.flatMap { it.toPresets() }.singleOrNull { it.id == spec.presetId && it.model.isNotBlank() }
            ?: return TaskResult.failure("原模型不可用，请编辑任务并选择模型。")
        if (spec.kind == TaskKind.CHECK && !preset.supportsTools) {
            return TaskResult.failure("主动检查需要能使用工具的模型，请编辑任务。")
        }
        val env = environments.forStoredTurn(assistantId, spec.workspaceId)
        try {
            if (!env.selectedStatus.ready) return TaskResult.failure("原工作区不可用，请核对设备和授权。")
            val currentSettings = repo.preferences.settings.first()
            currentCoroutineContext().ensureActive()
            val cursor = run.cursor
            val (id, taskTurn) = withContext(NonCancellable) {
                if (cursor == null) {
                    val turn = ScheduledTurn(task, run.id, preset, windowEnding = windowEnding)
                    repo.startTaskQuestion(task, run.id, turn.history.single(), preset.reasoningLevel) to turn
                } else {
                    val inbox = checkNotNull(run.conversationId)
                    val history = env.resumeTaskQuestion(run.id, cursor)
                    inbox to ScheduledTurn(task, run.id, preset, history, windowEnding)
                }
            }
            val turn = ChatRun(id, spec.title, scheduled = taskTurn, effects = effects)
            register(turn)
            try {
                val summaryPreset = currentSettings.summaryPreset(preset, profiles)
                val compression = compactor.newRun(currentSettings.autoCompactPercent, summaryPreset, repo::recordRequestLog) { }
                runAgent(turn, preset, preset.reasoningLevel, spec.approval, env, compression, currentSettings.deliverResponse,
                    emptyList())
                return checkNotNull(taskTurn.result)
            } finally {
                unregister(turn)
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { env.close() }
        }
    }

    private class Persona(val id: String, val profile: ResidentProfile, val memory: com.henry.dalapp.storage.MarkdownMemoryRepository)

    private suspend fun persona(owner: String) = Persona(owner, repo.profileFor(owner), repo.memoryFor(owner))

    private suspend fun promptFor(
        history: List<AgentMessage>, preset: ModelPreset, env: AssistantWorkspaces, currentSettings: AppSettings,
        persona: Persona, tools: List<ToolDefinition>, turn: ChatRun? = null, group: GroupTurn? = null,
    ): String {
        val base = DalappPrompts.buildSystemPrompt(
            profile = persona.profile,
            directory = persona.memory.directory(),
            sharedDirectory = repo.sharedMemory.directory(),
            workspaceSummary = env.tools.description,
            skillCatalog = if (preset.supportsTools) SkillActivationProjector.buildCatalogPrompt(skillCatalog.skills.value) else "",
            tools = tools, handoff = turn?.delegatedEntry?.drawing(preset, persona.profile, tools),
            isFirstRun = group == null && turn?.scheduled == null && turn?.delegation == null && history.size <= 1,
            supportsTools = preset.supportsTools,
            hasMemory = true,
        )
        val prompt = if (turn?.scheduled != null) base + turn.scheduled.context() else base
        return if (group == null && DeliverResponseProtocol.isActive(currentSettings.deliverResponse, preset)) {
            DeliverResponseProtocol.systemPrompt(prompt)
        } else prompt
    }

    private suspend fun toolsFor(
        preset: ModelPreset, env: AssistantWorkspaces, conversationImages: List<MessageAttachment>, currentSettings: AppSettings,
        persona: Persona, turn: ChatRun? = null,
        snapshots: WorkspaceImageSnapshot = WorkspaceImageSnapshot(repo.attachmentStore),
        approval: ApprovalMode = ApprovalMode.ASK,
        group: GroupTurn? = null,
        runId: String? = turn?.runId,
        currentAttachments: List<MessageAttachment> = emptyList(),
        regenerating: Boolean = false,
    ): ToolRegistry {
        val entry = when {
            group != null -> AssistantEntry.Group(group)
            turn?.delegatedEntry != null -> turn.delegatedEntry
            turn?.scheduled != null -> AssistantEntry.Scheduled
            turn?.continuation != null -> AssistantEntry.FollowUp
            regenerating -> AssistantEntry.Replacement
            else -> AssistantEntry.Private
        }
        val httpMcp = mcp.agentTools(preset, executing = runId != null)
        return assembleAssistantTools(
            entry = entry,
            taskReport = turn?.scheduled?.report,
            preset = preset,
            workspace = env.tools,
            memory = persona.memory.files,
            shared = repo.sharedMemory.files,
            images = snapshots,
            readSkill = skillCatalog.read,
            delivery = currentSettings.deliverResponse,
            assistantTools = { buildList {
                val owner = persona.id
                if (entry !is AssistantEntry.Delegated) add(PhoneJavaScriptTool(application, env.tools.phoneTransform()))
                addAll(entry.conversationTools(repo.conversationHistory(owner),
                    UpdateProfileTool(persona.profile) { before, next -> repo.replaceProfile(owner, before, next) },
                    fleet.skillSaveTool, { scheduleTools(tasks, preset, approval, env.tools::publicTarget, owner) },
                    ownerTools = { listOf(setupHostTool { name ->
                        val window = group?.input?.thread?.id?.let { com.henry.dalapp.agent.groupConversation(it) } ?: owner
                        !runId.isNullOrBlank() && fleet.foreground.value && (group != null || isSelected(owner)) &&
                            requestSetup(window, name)
                    }) },
                ) {
                    listOf(com.henry.dalapp.agent.cancelContinuationsTool { cancelDelegationContinuations(owner) }) +
                        delegationTools(owner, ::delegationTargets, { repo.delegations.find(owner, it) }) { item, target, instruction ->
                            acceptHandoff(checkNotNull(turn), item, target, instruction)
                        }
                })
            } },
            serviceTools = { buildList {
                val voiceConfig = speechStore.config.value.tts
                if (voiceConfig.canGenerateVoice) {
                    add(com.henry.dalapp.agent.SpeechTool(voiceConfig, { speechStore.config.value.tts }, snapshots::saveVoice))
                }
                addAll(webTools.createTools(currentSettings.webSearch, currentSearch = { repo.preferences.settings.first().webSearch }))
                if (entry.interactive && BrowserHost.supported()) {
                    addAll(BrowserTools(persona.id, runId.orEmpty(), snapshots, groupId = group?.input?.thread?.id).tools())
                }
                if (canDraw(currentSettings.imageGen)) {
                    add(
                        imageGen.withImageStorage(snapshots::saveGeneratedImage).createTool(
                            configProvider = { currentSettings.imageGen },
                            conversationImagesProvider = entry.imageReferences { conversationImages.toList() },
                        ),
                    )
                }
            } },
            mcp = {
                httpMcp + if (entry.interactive) mcp.sshMcp.toolsFor(persona.id) else emptyList()
            },
            groupFile = group?.let { GroupFileSnapshot(snapshots::saveDocument) },
            preview = SlideLayoutPreview(application.resources, snapshots),
            turnAttachmentTool = repo.attachmentStore.turnAttachmentTool(currentAttachments, group?.input, repo.groups),
        ).also { registry ->
            if (preset.supportsTools) {
                val image = currentSettings.imageGen
                val speech = speechStore.config.value.tts
                registry.enableExpression(persona.profile, chatMedia(image, speech,
                    imageGen.withImageStorage(snapshots::saveGeneratedImage), snapshots::saveVoice,
                    current = { usesImage, usesSpeech ->
                        val owner = repo.getConversation(persona.id)
                        owner?.isAssistant == true && (if (entry == AssistantEntry.Scheduled) approval.forSchedule(owner.approvalMode) == approval else owner.approvalMode == approval) &&
                            repo.profileFor(persona.id).expression == persona.profile.expression &&
                            (!usesImage || repo.preferences.settings.first().imageGen == image) &&
                            (!usesSpeech || speechStore.config.value.tts == speech)
                    },
                    portrait = { repo.readPortrait(persona.id, it) },
                    guest = { member ->
                        repo.readGroupGuestPortrait(fleet, checkNotNull(group).input.thread.id, persona.id, member)
                    },
                ), entry.interactive)
            }
        }
    }

    private fun AppSettings.groupCompaction(main: ModelPreset, profiles: List<ProviderProfile>): GroupCompaction? {
        val summary = summaryPreset(main, profiles) ?: return null
        val profile = profiles.singleOrNull { it.id == summary.providerProfileId } ?: return null
        return GroupCompaction(compactionPolicy, summary.id, summary.name, summary.providerName,
            localDigest = com.henry.dalapp.host.providerDigest(profile))
    }

    private suspend fun inspectGroupMember(group: GroupTurn, confirmed: GroupCompaction?): GroupMemberContext =
        withGroupInput(group, null, {}) { request, _, _, _, _, compression, policy, target ->
            val marker = if (confirmed != null) {
                // Preparing the workspace and tools may suspend after the original reading.
                val owner = repo.getConversation(group.input.memberId)?.takeIf { it.isAssistant }
                    ?: throw GroupIssue(application.getString(R.string.group_compact_changed))
                val profiles = repo.getProviderProfiles()
                val settings = repo.preferences.settings.first()
                val main = owner.resolvePreset(profiles.flatMap { it.toPresets() }, settings.defaultPresetId)
                    ?.copy(reasoningLevel = owner.reasoningLevel)
                if (confirmed != target || main != request.preset || settings.groupCompaction(request.preset, profiles) != confirmed)
                    throw GroupIssue(application.getString(R.string.group_compact_changed))
                if (!ContextBudget.canCompact(request.messages, request.preset)) throw GroupIssue("暂时没有可压缩的早期内容。")
                val permit = ManualCompaction(request.preset, checkNotNull(settings.summaryPreset(request.preset, profiles)),
                    settings.compactionPresetId == null)
                group.prepare(request, compression) { checkpoint ->
                    try {
                        repo.saveManualSummary(group.input.memberId, permit, DalappRepository.PendingSummary(checkpoint, request.messages), group)
                    } catch (_: DalappRepository.HistoryChanged) {
                        throw GroupIssue(application.getString(R.string.group_compact_changed))
                    }
                } ?: throw GroupIssue("已保留最近一轮，暂时没有更早的内容可压缩。")
            } else null
            val next = if (marker == null) request else request.copy(messages = request.messages + marker)
            com.henry.dalapp.host.groupContextSnapshot(next, policy, target != null, prelude = group.prelude(next.preset)).forMember(target)
        }

    private suspend fun <T> withGroupInput(
        group: GroupTurn, delivery: PendingGroupRun?, compacting: (Boolean) -> Unit,
        use: suspend (LlmChatRequest, ToolRegistry, ApprovalMode, WorkspaceImageSnapshot, MutableList<MessageAttachment>,
            CompactionRun, com.henry.dalapp.host.HostCompaction, GroupCompaction?) -> T,
    ): T {
        val input = group.input
        val owner = input.memberId
        val id = input.thread.id
        val target = checkNotNull(repo.getConversation(owner)?.takeIf { it.isAssistant && owner !in deleting })
        val current = repo.preferences.settings.first()
        val profiles = repo.getProviderProfiles()
        val preset = checkNotNull(target.resolvePreset(profiles.flatMap { it.toPresets() }, current.defaultPresetId))
            .copy(reasoningLevel = target.reasoningLevel)
        check(preset.model.isNotBlank())
        val work = repo.groups.work(id, owner)
        val history = if (delivery == null) group.history(work) else {
            val question = repo.conversationHistory(owner).groupQuestion(group, work)
            group.history(work).dropLast(1) + question
        }
        val env = environments.forStoredTurn(owner)
        val snapshots = WorkspaceImageSnapshot(repo.attachmentStore)
        try {
            val persona = persona(owner)
            val images = history.flatMapTo(mutableListOf()) { it.referenceImages(group = true) }
            val registry = toolsFor(preset, env, images, current, persona, snapshots = snapshots, approval = target.approvalMode,
                group = group, runId = delivery?.runId, currentAttachments = group.ownerAttachments)
            val prompt = group.prompt(promptFor(history, preset, env, current, persona, registry.definitions(), group = group), preset.supportsTools)
            val summary = current.summaryPreset(preset, profiles)
            val compression = compactor.newRun(current.autoCompactPercent, summary, repo::recordRequestLog, compacting)
            val policy = current.compactionPolicy
            val confirmation = if (delivery == null) current.groupCompaction(preset, profiles) else null
            currentCoroutineContext().ensureActive()
            val request = LlmChatRequest(preset, prompt, history, registry.definitions(), "group-work:$id:$owner")
            return use(request, registry, target.approvalMode, snapshots, images, compression, policy, confirmation)
        } finally {
            try {
                if (delivery != null) withContext(NonCancellable + Dispatchers.Main.immediate) { BrowserHost.finish(delivery.runId) }
            } finally {
                try { snapshots.discardPending() } finally { withContext(NonCancellable + Dispatchers.IO) { env.close() } }
            }
        }
    }

    private suspend fun runGroupMember(group: GroupTurn, delivery: PendingGroupRun, approvals: ApprovalRequester,
        onOversizedProgress: () -> Unit, compacting: (Boolean) -> Unit,
    ): GroupOutput {
        val input = group.input
        val operation = currentCoroutineContext().job
        val effects = TurnEffects()
        suspend fun save(message: AgentMessage, reviewedMedia: Set<String> = emptySet()): Unit = withContext(NonCancellable) {
            val progress = repo.groups.record(input.thread.id, input.memberId, input.thread.events.last().id, message, delivery,
                reviewedMedia, allowProgress = { operation.isActive && !effects.unconfirmed })
            if (progress != null && progress.text == null) onOversizedProgress()
        }
        return withGroupInput(group, delivery, compacting) { request, registry, mode, snapshots, images, compression, _, _ ->
            val prelude = group.prelude(request.preset)
            withContext(NonCancellable) { repo.groups.recordQuestion(group, request.messages.last(), prelude) }
            val produced = runner.run(request.preset, request.systemPrompt, request.messages + prelude, registry, mode, approvals,
                conversationId = request.conversationId, effects = effects,
                beforeRequest = { request -> group.prepare(request, compression) { save(it) } },
                onEvent = { event ->
                    when (event) {
                        is AgentRunEvent.AssistantCommitted -> {
                            save(event.message)
                            snapshots.receiptStored(event.message.attachments)
                        }
                        is AgentRunEvent.AssistantInterrupted -> {
                            save(event.message)
                            snapshots.receiptStored(event.message.attachments)
                        }
                        is AgentRunEvent.WorkFinished -> save(event.message)
                        is AgentRunEvent.ToolFinished -> {
                            save(event.message, event.reviewedMedia)
                            snapshots.receiptStored(event.message.attachments)
                            images.addAll(event.message.referenceImages(group = true))
                        }
                        is AgentRunEvent.RequestLogged -> repo.recordRequestLog(event.log)
                        else -> Unit
                    }
                })
            group.result(produced)
        }
    }

    private fun AssistantWorkspaces.contextRevisions() = authorizedServers.associate { it.id to it.updatedAt }

    private suspend fun requestFor(
        history: List<AgentMessage>, preset: ModelPreset, id: String, env: AssistantWorkspaces,
        currentSettings: AppSettings = settings.value,
    ): LlmChatRequest {
        val persona = persona(id)
        val tools = toolsFor(preset, env, emptyList(), currentSettings, persona).definitions()
        return LlmChatRequest(preset, promptFor(history, preset, env, currentSettings, persona, tools), history, tools, id,
            workspaceRevisions = env.contextRevisions())
    }

    private suspend fun compressionRun(state: ChatUiState, main: ModelPreset, turn: ChatRun): CompactionRun {
        val current = repo.preferences.settings.first()
        if (current.compactionPolicy != state.settings.compactionPolicy) throw SelectionChanged()
        val preset = main.copy(reasoningLevel = state.activeReasoningLevel)
        val profiles = repo.getProviderProfiles()
        val owner = repo.getConversation(turn.id) ?: throw SelectionChanged()
        val latest = owner.resolvePreset(profiles.flatMap { it.toPresets() }, current.defaultPresetId)
            ?.copy(reasoningLevel = owner.reasoningLevel)
        if (latest != preset || current.summaryPreset(preset, profiles) != current.summaryPreset(preset, state.providerProfiles))
            throw SelectionChanged()
        return compressionRun(turn, current, preset, profiles)
    }

    private fun compressionRun(turn: ChatRun, current: AppSettings, main: ModelPreset, profiles: List<ProviderProfile>): CompactionRun {
        val preset = current.summaryPreset(main, profiles)
        turn.summaryPreset = preset
        return compactor.newRun(current.autoCompactPercent, preset, repo::recordRequestLog) { active ->
            turn.compacting.value = active
            host.update(GenerationProgress(turn.id, when {
                active -> GenerationPhase.COMPACTING
                turn.preparing.value -> GenerationPhase.PREPARING
                else -> GenerationPhase.GENERATING
            }))
        }
    }

    internal suspend fun received(owner: String) = repo.receivedDelegations(owner).map { Communication(it.id, it.title) }

    internal suspend fun communication(owner: String, id: String): List<AgentMessage> {
        check(repo.receivedDelegations(owner).any { it.id == id })
        return repo.getMessages(id)
    }

    private var setupWindow: String? = null
    val setupRequest = MutableStateFlow<Pair<String, String>?>(null)

    @Synchronized fun bindSetupWindow(window: String?) {
        if (setupWindow != window) setupRequest.value = null
        setupWindow = window
    }

    @Synchronized private fun requestSetup(window: String, name: String) =
        setupWindow == window && setupRequest.compareAndSet(null, window to name)

    private suspend fun delegationTargets(id: String?): List<DelegationTarget<ConversationSummary>> {
        val hosted = id?.let { HostedId.parse(it) }
        val providers = repo.getProviderProfiles()
        val remote = if (id == null || hosted != null) fleet.delegationTargets(hosted, providers).map { candidate ->
            if (candidate.availability.canDelegate && generation.isBusy(candidate.id)) {
                candidate.copy(availability = candidate.availability.copy(reason = DelegationBlock.OPERATION_IN_PROGRESS))
            } else candidate
        } else emptyList()
        if (hosted != null) return remote
        val conversations = if (id == null) repo.observeConversations().first() else listOfNotNull(repo.getConversation(id))
        val presets = providers.flatMap { it.toPresets() }
        val defaultId = repo.preferences.settings.first().defaultPresetId
        val local = conversations.filter { it.isAssistant }.map { assistant ->
            val run = runs.value.values.firstOrNull { it.assistantId == assistant.id }
            val activity = when {
                run?.awaitingApproval == true -> AssistantWork.AWAITING_APPROVAL
                run != null -> AssistantWork.RUNNING
                else -> AssistantWork.IDLE
            }
            val availability = AssistantAvailability.observed(activity, AssistantConnection.LOCAL,
                assistant.resolvePreset(presets, defaultId)?.model?.isNotBlank() == true)
            val block = when {
                assistant.id in deleting -> DelegationBlock.ASSISTANT_DELETING
                run == null && generation.isBusy(assistant.id) -> DelegationBlock.OPERATION_IN_PROGRESS
                else -> availability.reason
            }
            DelegationTarget(assistant.id, assistant.title, assistant.approvalMode, assistant, availability.copy(reason = block))
        }
        return local + remote
    }

    private suspend fun acceptHandoff(parent: ChatRun, item: Delegation, target: ConversationSummary, task: String): Boolean {
        check(parent.id == item.ownerId && parent.handoff == null && target.id == item.targetId)
        if (busy(target.id)) return false
        val release = generation.tryAcquireChatOperation(target.id) ?: return false
        try {
            val hosted = HostedId.parse(target.id)
            if (hosted == null) {
                if (repo.getConversation(target.id) != target) return false
            } else if (!fleet.delegationGrantCurrent(target)) return false
            currentCoroutineContext().ensureActive()
            val unreserve = hosted?.let { fleet.reserveHandoff(item.id) }
            parent.handoff = PendingHandoff(item, target, task) { unreserve?.invoke(); release() }
            return true
        } finally { if (parent.handoff == null) release() }
    }

    /** Enter the already-attached foreground service immediately, in an independent application
     * job. Neither the page's lifetime nor the caller's next model request owns this turn. */
    private fun dispatch(handoff: PendingHandoff, fromName: String, receiptId: String) {
        val item = handoff.item.copy(receiptId = receiptId)
        val target = handoff.target
        if (com.henry.dalapp.host.HostedId.parse(target.id) != null) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try { fleet.dispatch(item, target, fromName, handoff.instruction) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { messages.toast("委托结果待核实，恢复连接后将查询原任务。") }
                finally { handoff.release() }
                try { fleet.refresh(checkNotNull(target.hostSshId)) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* Reconnect reconciles the original run ID, never re-sends the task. */ }
            }
            return
        }
        val turn = ChatRun(target.id, item.title, delegation = item, fromName = fromName)
        register(turn)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            turn.job = currentCoroutineContext().job
            try {
                host.run(GenerationProgress(turn.id)) {
                    check(repo.delegations.start(item.id))
                    val current = repo.preferences.settings.first()
                    val profiles = repo.getProviderProfiles()
                    val presets = profiles.flatMap { it.toPresets() }
                    val preset = target.resolvePreset(presets, current.defaultPresetId)
                    if (preset == null || preset.model.isBlank()) {
                        endHandoff(item, DelegationStatus.FAILED, "${item.targetName} 的模型不可用，请先选择模型。")
                        return@run
                    }
                    // Delegation conveys the instruction, never the issuer's directory or device grants.
                    val env = environments.forTurn(target.id)
                    try {
                        val compression = compressionRun(turn, current, preset.copy(reasoningLevel = target.reasoningLevel), profiles)
                        val delivery = current.deliverResponse
                        val prelude = NextTurnPrelude().forRequest(delivery, preset)
                        val question = AgentMessage(role = MessageRole.USER,
                            content = com.henry.dalapp.agent.delegationText(item.title, handoff.instruction),
                            delegationSource = item.phoneSource(fromName))
                        currentCoroutineContext().ensureActive()
                        val journal = withContext(NonCancellable) { repo.appendAssistantQuestion(target, question, preset.id) }
                        try {
                            runAgent(turn, preset, target.reasoningLevel, target.approvalMode, env, compression, delivery, prelude,
                                conversationId = journal)
                        } finally { withContext(NonCancellable) { repo.finishRun(journal) } }
                    } finally { withContext(NonCancellable + Dispatchers.IO) { env.close() } }
                }
            } catch (e: CancellationException) {
                if (e is GenerationStopped && !turn.effects.unconfirmed) endHandoff(item, DelegationStatus.STOPPED, "已停止，请核对已执行的操作。")
                else endHandoff(item, DelegationStatus.INTERRUPTED, "委托中断，请核对进度，操作不会自动重做。")
                throw e
            } catch (_: Exception) {
                endHandoff(item, DelegationStatus.FAILED, "委托未完成，请检查 ${item.targetName} 的通讯记录与设置。")
            } finally {
                unregister(turn)
                handoff.release()
            }
        }
    }

    private suspend fun endHandoff(item: Delegation, status: DelegationStatus, detail: String,
                                   images: List<MessageAttachment> = emptyList()) {
        withContext(NonCancellable) {
            try { repo.delegations.finish(item.id, status, detail, images) }
            catch (_: Exception) { messages.error("未能保存委托结果，请打开 ${item.targetName} 的通讯记录查看最新回复。") }
        }
    }

    private val waitingContinuations = mutableMapOf<String, MutableMap<String, Job>>()
    private val continuationState = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val pendingDelegationContinuations: StateFlow<Map<String, Set<String>>> = continuationState

    /** UI action: stop waiting, not the recipients' independent work or its result delivery. */
    fun cancelDelegationContinuations(assistantId: String): Boolean {
        val waiting = waitingContinuations.remove(assistantId)
        val issuing = runs.value[assistantId]?.awaitHandoffs?.takeIf { it.isNotEmpty() }
        issuing?.clear()
        publishContinuations()
        waiting?.values?.forEach { it.cancel() }
        return waiting != null || issuing != null
    }

    private fun publishContinuations() {
        val pending = waitingContinuations.mapValues { it.value.keys.toSet() }.toMutableMap()
        for ((owner, run) in runs.value) if (run.awaitHandoffs.isNotEmpty()) {
            pending[owner] = pending[owner].orEmpty() + run.runId
        }
        continuationState.value = pending
    }

    private fun removeContinuation(owner: String, runId: String) {
        val list = waitingContinuations[owner] ?: return
        if (list.remove(runId) == null) return
        if (list.isEmpty()) waitingContinuations.remove(owner)
        publishContinuations()
    }

    private fun delegationExecution(preset: ModelPreset, summary: ModelPreset?, reasoning: ReasoningLevel,
                                    approval: ApprovalMode, env: AssistantWorkspaces, settings: AppSettings, profile: ResidentProfile) =
        DelegationExecution(preset, summary, ContinuationIdentity.of(profile, preset.copy(reasoningLevel = reasoning), approval, summary),
            env.selectedStatus, env.authorizedServers,
            mcp.servers.value.filter { it.enabled }.sortedBy { it.id }, settings.webSearch, settings.imageGen,
            speechStore.config.value.tts.takeIf { it.canGenerateVoice })

    private fun queueDelegationContinuation(origin: ChatRun, question: AgentMessage?, execution: DelegationExecution) {
        // Called once when the originating run finishes. Nothing persisted here can replay a model call.
        val owner = origin.id
        val ids = origin.awaitHandoffs.toSet()
        origin.awaitHandoffs.clear()
        if (ids.isEmpty()) return
        val originalQuestionId = origin.continuation?.originalQuestionId ?: question?.id ?: return
        val pending = origin.continuation ?: DelegationContinuation(originalQuestionId, execution)
        val group = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // Local completion and phone→VPS reconciliation settle the same durable rows.
                val receipts = repo.delegations.observe(owner, ids).first { rows ->
                    ids.any { it !in rows } || settledDelegations(ids, rows) != null
                }
                val results = settledDelegations(ids, receipts) ?: return@launch
                val release = generation.acquireChatOperationWhenFree(owner)
                try {
                    val assistant = repo.getConversation(owner)?.takeIf { it.isAssistant } ?: return@launch
                    val turn = ChatRun(owner, "继续处理委托结果", continuation = pending)
                    register(turn)
                    turn.job = currentCoroutineContext().job
                    try {
                        host.run(GenerationProgress(owner)) {
                            val current = repo.preferences.settings.first()
                            val profiles = repo.getProviderProfiles()
                            val preset = assistant.resolvePreset(profiles.flatMap { it.toPresets() }, current.defaultPresetId)
                            if (preset == null || preset.model.isBlank()) {
                                messages.toast("委托结果已保留；请为发起委托的好友选择模型后手动继续。")
                                return@run
                            }
                            val env = environments.forStoredTurn(owner, null)
                            try {
                                val summary = current.summaryPreset(preset.copy(reasoningLevel = assistant.reasoningLevel), profiles)
                                val actual = delegationExecution(preset, summary, assistant.reasoningLevel, assistant.approvalMode, env, current, repo.profileFor(owner))
                                val storedMcp = repo.observeMcpServers().first().filter { it.enabled }.sortedBy { it.id }
                                if (actual != pending.execution || storedMcp != actual.mcp) {
                                    messages.toast("好友的模型、工作区或权限已更改；委托结果已保留，请手动继续。")
                                    return@run
                                }
                                val compression = compressionRun(turn, current, preset.copy(reasoningLevel = assistant.reasoningLevel), profiles)
                                currentCoroutineContext().ensureActive()
                                // After admission starts, this is an active run, no longer a waiting group.
                                removeContinuation(owner, origin.runId)
                                var admitted = false
                                try {
                                    withContext(NonCancellable) { admitted = repo.startDelegationContinuation(assistant, results, originalQuestionId) }
                                    currentCoroutineContext().ensureActive()
                                    if (!admitted) {
                                        messages.toast("原对话已变更；委托结果已保留，请打开对话继续。")
                                        return@run
                                    }
                                    runAgent(turn, preset, assistant.reasoningLevel, assistant.approvalMode, env, compression, current.deliverResponse, emptyList())
                                } finally {
                                    if (admitted) withContext(NonCancellable) { repo.finishRun(owner) }
                                }
                            } finally { withContext(NonCancellable + Dispatchers.IO) { env.close() } }
                        }
                    } finally { unregister(turn) }
                } finally { release() }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { messages.toast("未能继续处理委托，请在原对话查看结果。") }
            finally { removeContinuation(owner, origin.runId) }
        }
        waitingContinuations.getOrPut(owner) { mutableMapOf() }[origin.runId] = group
        publishContinuations()
        group.start()
    }

    private suspend fun prepareCheckpoint(
        run: CompactionRun,
        request: LlmChatRequest,
        pending: AgentMessage? = null,
        pendingTail: List<AgentMessage> = emptyList(),
    ): AgentMessage? {
        val marker = try {
            run.prepare(request, pending, false, pendingTail)
        } catch (failure: CompactionFailure) {
            val id = request.conversationId
            val failed = failure.marker
            if (id != null && failed != null && request.messages.isNotEmpty()) {
                repo.saveSummary(id, DalappRepository.PendingSummary(failed, request.messages))
            }
            throw failure
        }
        currentCoroutineContext().ensureActive()
        return marker
    }

    private suspend fun runAgent(
        turn: ChatRun,
        preset: ModelPreset,
        reasoningLevel: ReasoningLevel,
        approvalMode: ApprovalMode,
        env: AssistantWorkspaces,
        compression: CompactionRun,
        delivery: DeliverResponseConfig,
        prelude: List<AgentMessage>,
        regenerationHistory: List<AgentMessage>? = null,
        replyContinuation: com.henry.dalapp.agent.ReplyContinuation? = null,
        conversationId: String = turn.id,
    ) {
        val scheduled = turn.scheduled
        val privateReply = scheduled == null && turn.delegation == null && turn.continuation == null
        var enteredRunner = false

        val runId = turn.runId
        val plan = turn.plan
        val streamingMessage = turn.streaming
        replyContinuation?.history?.latestTaskPlan()?.let(plan::resume)
        val runningTools = turn.tools
        val retry = turn.retry
        turn.preparing.value = false
        if (scheduled == null) host.update(GenerationProgress(turn.id, GenerationPhase.GENERATING))
        kotlinx.coroutines.coroutineScope {
            try {
                val baseHistory = scheduled?.history ?: regenerationHistory ?: replyContinuation?.history ?: repo.getMessages(conversationId)
                val conversationImages = baseHistory.flatMapTo(mutableListOf()) { it.referenceImages(group = false) }
                val snapshots = WorkspaceImageSnapshot(repo.attachmentStore)
                // The prompt and guarded profile edits see the same settings throughout this run.
                val runSettings = repo.preferences.settings.first().copy(deliverResponse = delivery)
                val persona = persona(turn.assistantId)
                val execution = if (scheduled == null && turn.delegation == null) {
                    delegationExecution(preset, turn.summaryPreset, reasoningLevel, approvalMode, env, runSettings, persona.profile)
                } else null
                val requiredExecution = turn.continuation?.execution
                if (requiredExecution != null && requiredExecution != execution) {
                    messages.toast("好友的模型、工作区或权限已更改；委托结果已保留，请手动继续。")
                    return@coroutineScope
                }
                // A regenerated question may be followed by its restored prefix checkpoint, not a new question.
                val input = replyContinuation?.question ?: if (regenerationHistory != null) regenerationHistory.lastOrNull { it.role == MessageRole.USER }
                    else baseHistory.lastOrNull()
                val currentAttachments = input?.takeIf { it.role == MessageRole.USER }?.attachments.orEmpty()
                val toolRegistry = toolsFor(preset, env, conversationImages, runSettings, persona, turn, snapshots, approvalMode,
                    currentAttachments = currentAttachments, regenerating = regenerationHistory != null)
                val systemPrompt = promptFor(baseHistory, preset, env, runSettings, persona, toolRegistry.definitions(), turn)
                val history = if (prelude.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    val committed = prelude.map { it.copy(createdAt = now + it.createdAt) }
                    withContext(NonCancellable) { repo.appendPrelude(conversationId, committed) }
                    baseHistory + committed
                } else {
                    baseHistory
                }
                val approver = object : ApprovalRequester {
                    override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = ask(call, null).approved
                    override suspend fun requestPreparedApproval(call: ToolCall, tool: ToolDefinition, preview: JsonObject) =
                        ask(call, preview).approved
                    override suspend fun requestDecision(call: ToolCall, tool: ToolDefinition, preview: JsonObject?) =
                        ask(call, preview)

                    private suspend fun ask(call: ToolCall, preview: JsonObject?): com.henry.dalapp.agent.ApprovalDecision {
                        return try {
                            scheduled?.let { repo.taskStore.approval(it.runId, true) }
                            turn.delegation?.let { repo.delegations.approval(it.id, true) }
                            if (scheduled == null) host.update(GenerationProgress(turn.id, GenerationPhase.APPROVAL))
                            val decision = try {
                                turn.awaitApproval(call, preview, alerts)
                            } finally {
                                if (scheduled == null) host.update(GenerationProgress(turn.id, GenerationPhase.GENERATING))
                            }
                            scheduled?.let { repo.taskStore.approval(it.runId, false) }
                            turn.delegation?.let { repo.delegations.approval(it.id, false) }
                            decision
                        } catch (e: CancellationException) {
                            // The prepared operation never ran when the user stopped at the approval card.
                            runningTools.value = null
                            throw e
                        }
                    }
                }

                val checkpoints = launch {
                    var lastSave = 0L
                    var savedDraft: String? = null
                    streamingMessage.collectLatest { part ->
                        if (part == null || !part.isStreaming || part.expression != null) return@collectLatest
                        val withdrawn = part.content.isBlank()
                        if (withdrawn && savedDraft != part.id) return@collectLatest
                        if (!withdrawn) delay((lastSave + 350L - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                        try {
                            withContext(NonCancellable) {
                                repo.checkpointReply(conversationId, part)
                                savedDraft = part.id.takeUnless { withdrawn }
                                lastSave = android.os.SystemClock.elapsedRealtime()
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { editor(turn.id).error = "无法暂存回复，请检查可用空间。" }
                    }
                }
                try {
                    var activeBatchId: String? = null
                    enteredRunner = true
                    val produced = runner.run(
                        preset = preset,
                        systemPrompt = systemPrompt,
                        initialHistory = history,
                        toolRegistry = toolRegistry,
                        approvalMode = approvalMode,
                        approvalRequester = approver,
                        conversationId = conversationId,
                        reasoningLevel = reasoningLevel,
                        contextRevisions = if (scheduled == null && turn.delegation == null) env.contextRevisions() else null,
                        effects = turn.effects,
                        replyContinuation = replyContinuation,
                        // This is the occurrence-only journal from resumeTaskQuestion, never the result inbox.
                        resumedPlan = scheduled?.history?.latestTaskPlan(),
                        awaitingDelegations = { turn.awaitHandoffs.isNotEmpty() },
                        beforeRequest = { request ->
                            if (scheduled != null && scheduled.shouldYield(request.messages, toolRegistry.hasPendingWork)) {
                                if (request.messages.any { it.role == MessageRole.TOOL && !it.canResumeTask() }) {
                                    scheduled.complete(request.messages.drop(scheduled.history.size), "")
                                    repo.finishRun(conversationId, notice = AgentMessage(role = MessageRole.NOTICE,
                                        content = checkNotNull(scheduled.result).detail, isError = true))
                                } else {
                                    env.parkTask(runId, request.messages)
                                    scheduled.result = TaskResult(RunStatus.CONTINUING, "")
                                }
                                throw TaskWindowEnded()
                            }
                            // A scheduled request sees just its own turn. Its checkpoint offsets do not
                            // correspond to the inbox's full transcript and must stay in this runner.
                            if (scheduled == null) compression.prepareRequest(request) { checkpoint ->
                                repo.saveRunSummary(conversationId, DalappRepository.PendingSummary(checkpoint, request.messages))
                            } else compression.prepareRequest(request)
                        },
                        onStreamDraft = { draft ->
                            streamingMessage.value = draft
                        },
                        onEvent = { event ->
                            when (event) {
                                is AgentRunEvent.ModelRetry -> {
                                    retry.value = ChatRetry(event, android.os.SystemClock.elapsedRealtime() + event.waitMs)
                                }
                                is AgentRunEvent.AssistantInterrupted -> {
                                    check(repo.appendMessage(conversationId, event.message))
                                    snapshots.receiptStored(event.message.attachments)
                                    streamingMessage.value = null
                                }
                                is AgentRunEvent.AssistantCommitted -> {
                                    activeBatchId = event.message.id
                                    runningTools.value = null
                                    retry.value = null
                                    if (event.message.toolCalls.isEmpty() && !event.message.hasVisibleText() && event.message.attachments.isEmpty()) {
                                        throw InterruptedReply(CompletionState.INCOMPLETE)
                                    }
                                    // Keep the same keyed row visible until Room delivers the committed reply.
                                    withContext(NonCancellable) {
                                        repo.commitReply(conversationId, event.message)
                                        snapshots.receiptStored(event.message.attachments)
                                        streamingMessage.value = event.message
                                    }
                                    // The old answer remains visible until completeRun promotes this draft.
                                    if (regenerationHistory == null && uiState.value.currentConversation?.id == conversationId) {
                                        combine(activeConvId, uiState) { id, state ->
                                            id != conversationId || state.messages.any { it.id == event.message.id }
                                        }.first { it }
                                    }
                                    streamingMessage.value = null
                                }

                                is AgentRunEvent.ToolStarted -> {
                                    runningTools.value = ActiveToolCalls(checkNotNull(activeBatchId),
                                        runningTools.value?.callIds.orEmpty() + event.call.wireId())
                                }
                                is AgentRunEvent.ParallelCompleted -> {
                                    runningTools.value = runningTools.value?.without(event.call.wireId())
                                }
                                is AgentRunEvent.WorkFinished -> {
                                    check(repo.appendMessage(conversationId, event.message))
                                }
                                is AgentRunEvent.ToolFinished -> {
                                    event.message.toolCallId?.let { runningTools.value = runningTools.value?.without(it) }
                                    // Finish saving the receipt even if Android tears down the service. Never
                                    // start independent work on behalf of a caller cancelled during that write.
                                    val operation = currentCoroutineContext().job
                                    withContext(NonCancellable) {
                                        check(repo.appendMessage(conversationId, event.message, turn.handoff?.item, event.reviewedMedia))
                                        snapshots.receiptStored(event.message.attachments)
                                        turn.handoff?.let { handoff ->
                                            // The issuer may have changed its name since this turn's prompt was built.
                                            val fromName = checkNotNull(repo.getConversation(handoff.item.ownerId)).title
                                            operation.ensureActive()
                                            val receipt = com.henry.dalapp.storage.DelegationReceipt.fromCommitted(event.message)
                                            if (receipt?.resumeOnCompletion == true && receipt.matches(handoff.item)) {
                                                turn.awaitHandoffs += receipt.id
                                                publishContinuations()
                                            }
                                            dispatch(handoff, fromName, event.message.id)
                                            turn.handoff = null
                                        }
                                    }
                                    val acceptedPlan = plan.onToolFinished(event)
                                    if (acceptedPlan?.handedBack == true && turn.awaitHandoffs.isNotEmpty()) {
                                        turn.awaitHandoffs.clear()
                                        publishContinuations()
                                    }
                                    conversationImages.addAll(event.message.referenceImages(group = false))
                                }

                                is AgentRunEvent.RequestLogged -> {
                                    repo.recordRequestLog(event.log)
                                }
                            }
                        },
                    )
                    val result = TurnConclusion(produced)
                    val awaitingPeers = result.waitingForPeers
                    if (awaitingPeers && turn.awaitHandoffs.isEmpty()) throw com.henry.dalapp.agent.UnfinishedGoal()
                    if (!awaitingPeers && scheduled == null && turn.delegation == null && !result.hasReply) {
                        throw InterruptedReply(CompletionState.INCOMPLETE)
                    }
                    val spoken = result.last
                    currentCoroutineContext().ensureActive()
                    repo.completeRun(conversationId)
                    if (execution != null) {
                        queueDelegationContinuation(turn, baseHistory.lastOrNull { it.role == MessageRole.USER }, execution)
                    }
                    if (scheduled != null) {
                        scheduled.complete(produced, result.answer)
                    } else {
                        turn.delegation?.let { item ->
                            val failure = result.delegationFailure
                            if (failure != null) endHandoff(item, DelegationStatus.FAILED, failure)
                            else endHandoff(item, DelegationStatus.SUCCEEDED, result.answer, result.images)
                        }
                        if (turn.delegation == null && !awaitingPeers) {
                            // The completion card must use admission after the run/owner slots are released.
                            val publish = { alerts.localCompleted(conversationId, runId) }
                            turn.job?.invokeOnCompletion { scope.launch { publish() } } ?: publish()
                            if (activeConvId.value == conversationId && spoken != null) {
                                val legacyDelivery = DeliverResponseProtocol.deliveredBodyOrNull(spoken, result.receipts)
                                speech.autoRead(conversationId, spoken.writtenForSpeech(turn.assistantId, legacyDelivery))
                            }
                        }
                    }
                } finally {
                    checkpoints.cancel()
                    try {
                        withContext(NonCancellable + Dispatchers.Main.immediate) {
                            BrowserHost.finish(turn.runId)
                        }
                    } finally { snapshots.discardPending() }
                }
            } catch (_: TaskWindowEnded) {
                // The journal and the task outcome were resolved together at the request boundary.
                check(scheduled?.result != null)
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    try {
                        val uncertain = turn.effects.unconfirmed
                        val notice = when {
                            uncertain -> AgentMessage(role = MessageRole.NOTICE, isError = true, requiresReview = true,
                                content = com.henry.dalapp.agent.IncompleteToolWork(true).detail)
                            !privateReply -> AgentMessage(role = MessageRole.NOTICE, content = "回复已停止，已执行的操作不会撤销。")
                            else -> null
                        }
                        repo.finishRun(conversationId, streamingMessage.value, notice)
                    } catch (storageError: Exception) {
                        editor(turn.id).error = "已停止回复，部分回复未能保存。"
                    }
                }
                throw e
            } catch (e: Exception) {
                val unfinished = e as? com.henry.dalapp.agent.IncompleteToolWork
                if (unfinished != null || e is com.henry.dalapp.agent.UnfinishedGoal) streamingMessage.value = null
                val uncertain = turn.effects.unconfirmed || unfinished?.unconfirmed == true
                turn.delegation?.let {
                    if (uncertain) endHandoff(it, DelegationStatus.INTERRUPTED, "有操作未收到回执，请核对结果。")
                    else endHandoff(it, DelegationStatus.FAILED, "未能完成委托，请打开 ${it.targetName} 的通讯记录查看详情。")
                }
                try {
                    val marker = if (scheduled != null) null else (e as? CompactionFailure)?.marker
                    val reason = if (uncertain) com.henry.dalapp.agent.IncompleteToolWork(true).detail else replyFailure(e)
                    val recovery = if (privateReply && !uncertain) turn.effects.replyRecovery
                        ?: replyContinuation?.recovery?.takeUnless { enteredRunner } else null
                    repo.finishRun(conversationId, streamingMessage.value, marker?.takeUnless { uncertain || recovery != null } ?: AgentMessage(
                        role = MessageRole.NOTICE, content = reason, isError = true, recovery = recovery, requiresReview = uncertain,
                    ))
                    if (scheduled != null) scheduled.result = if (uncertain) TaskResult(RunStatus.INTERRUPTED, reason)
                        else TaskResult.failure(reason)
                    else if (turn.delegation == null) alerts.localFailed(conversationId, runId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (storageError: Exception) {
                    editor(turn.id).error = "未能保存回复，请检查存储空间。提问已保留。"
                }
            } finally {
                retry.value = null
                streamingMessage.value = null
                runningTools.value = null
                plan.finish()
                turn.handoff?.let { pending ->
                    try { endHandoff(pending.item, if (currentCoroutineContext().job.isActive) DelegationStatus.FAILED else DelegationStatus.STOPPED,
                        "交接中断，${pending.item.targetName} 未开始执行。") }
                    finally { pending.release(); turn.handoff = null }
                }
            }
        }
    }

    private fun replyFailure(error: Exception): String {
        val failure = error as? ProviderRequestException
        val code = failure?.failureStatus
        val issue = failure?.issue
        val waitMs = failure?.retryAfterMillis
        val detail = when {
            error is com.henry.dalapp.agent.ExpressionProblem -> error.detail
            error is com.henry.dalapp.agent.IncompleteToolWork -> error.detail
            error is com.henry.dalapp.agent.UnfinishedGoal -> error.detail
            error is CompactionFailure -> error.reason
            error is com.henry.dalapp.agent.ModelInputTooLarge -> error.message.orEmpty()
            error is DalappRepository.HistoryChanged -> "压缩期间对话有变化，已停止回复。请核对后重试。"
            error is InterruptedReply -> error.issue.label
            code == 401 || code == 403 -> "模型服务未授权访问，请检查密钥和模型权限（$code）。"
            failure?.retryable == true && waitMs != null && waitMs > MODEL_RETRY_MAX_WAIT_MS ->
                "模型服务要求等待 ${1 + (waitMs - 1) / 1000} 秒，请稍后重试。"
            code == 408 -> "模型请求超时，请稍后重试。"
            code == 429 -> "模型服务请求过多，请稍后再试或检查用量限制（429）。"
            code != null && code >= 500 -> "模型服务暂时不可用（$code），请稍后再试。"
            code != null && code >= 400 -> "模型服务返回错误（$code），请核对模型、服务地址或稍后再试。"
            issue == ReplyIssue.DISCONNECTED || issue == ReplyIssue.TIMEOUT || issue == ReplyIssue.CONNECTION ->
                "${issue.label}。请检查网络或稍后重试。"
            issue != null -> "${issue.label}。请查看「用量与请求日志」了解详情。"
            failure != null -> "模型请求失败，请检查模型设置或稍后重试。"
            error is java.net.SocketTimeoutException -> "${ReplyIssue.TIMEOUT.label}。请稍后重试。"
            error is java.net.UnknownHostException || error is java.net.ConnectException ->
                "${ReplyIssue.CONNECTION.label}，请检查网络和服务地址。"
            error is java.io.IOException -> "读写数据时发生异常（${error.javaClass.simpleName}）。请核对已执行的操作。"
            else -> "处理回复时发生异常（${error.javaClass.simpleName}）。请核对已执行的操作。"
        }
        return detail
    }

    // ---- 消息工具 ----

    fun translateMessage(message: AgentMessage) {
        val state = currentState() ?: return
        val owner = state.currentConversation?.id ?: return
        if (state.messages.none { it.id == message.id }) return
        val preset = state.activePreset ?: run {
            messages.error(application.getString(R.string.chat_model_required))
            return
        }
        val sourceText = DeliverResponseProtocol.readableText(message, ToolReceipts(state.messages))
        if (translatingId.value != null || sourceText.isBlank()) return
        translatingId.value = message.id
        scope.launch {
            try {
                val result = llmClient.streamChat(com.henry.dalapp.agent.messageTranslationRequest(sourceText, preset, owner))
                repo.recordRequestLog(result.requestLog)
                repo.updateMessageTranslation(message.id, result.text.trim())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                editors[owner]?.error = "翻译失败，请检查网络和模型设置后重试。"
            } finally {
                translatingId.value = null
            }
        }
    }

    fun setCompactPercent(percent: Int) {
        scope.launch {
            try { repo.preferences.update { it.copy(autoCompactPercent = ContextBudget.validThreshold(percent)) } }
            catch (e: java.io.IOException) { messages.toast(application.getString(R.string.context_auto_save_failed)) }
        }
    }

    fun setCompactionPreset(id: String?) {
        scope.launch {
            try { repo.preferences.update { it.copy(compactionPresetId = id) } }
            catch (e: java.io.IOException) { messages.toast(application.getString(R.string.context_model_save_failed)) }
        }
    }

    fun compactCurrentConversation(state: ChatUiState) {
        val convId = state.currentConversation?.id ?: return
        if (convId != activeConvId.value) return
        val preset = state.activePreset ?: return messages.error(application.getString(R.string.chat_model_required))
        if (state.currentConversation?.isAssistant != true || busy(convId)) return
        val release = generation.tryAcquireChatOperation(convId) ?: return messages.toast("另一项操作还在进行，请稍后再压缩。")
        val turn = ChatRun(convId, "对话压缩")
        register(turn)
        scope.launch {
            turn.job = currentCoroutineContext().job
            try {
                editor(convId).error = null
                host.run(GenerationProgress(convId, GenerationPhase.COMPACTING)) {
                    val history = repo.getMessages(convId)
                    val request = environments.forTurn(convId).use { env ->
                        requestFor(history, preset.copy(reasoningLevel = state.activeReasoningLevel), convId, env, state.settings)
                    }
                    validateBeforeSend(state, convId)
                    val compression = compressionRun(state, preset, turn)
                    val summaryModel = turn.summaryPreset ?: throw SelectionChanged()
                    val permit = ManualCompaction(request.preset, summaryModel, state.settings.compactionPresetId == null)
                    val marker = compression.prepare(request, manual = true)
                    currentCoroutineContext().ensureActive()
                    if (marker == null) {
                        messages.toast("已保留最近一轮，暂时没有更早的内容可压缩。")
                        return@run
                    }
                    repo.saveManualSummary(convId, permit, DalappRepository.PendingSummary(marker, history))
                    if (marker.compaction?.skipped == true) messages.toast("摘要没有缩短上下文，已保留原文。")
                    else messages.toast("压缩完成，已保留最近一轮。")
                }
            } catch (_: GenerationUnavailable) { editor(convId).error = "无法启动后台任务，请回到应用后重试。" }
            catch (e: CancellationException) { throw e }
            catch (e: CompactionFailure) { editor(convId).error = e.reason }
            catch (_: SelectionChanged) { editor(convId).error = "压缩期间会话或设置有变化，未应用摘要。" }
            catch (_: DalappRepository.HistoryChanged) { editor(convId).error = "对话内容或模型授权已变更，未应用摘要。" }
            catch (_: Exception) { editor(convId).error = "未能保存摘要，原对话已保留。" }
            finally { unregister(turn); release() }
        }
    }

    // ---- 附件、相册、朗读 ----

    fun finishVoice(target: ChatDraft, spoken: String) {
        if (editors[target.owner] === target && !target.saving && spoken.isNotBlank()) target.insert(spoken)
    }

    internal fun canImportInto(draft: ChatDraft): Boolean {
        val owner = draft.owner ?: return false
        return editors[owner] === draft && owner !in deleting && !draft.saving && draft.imports == 0
    }

    internal suspend fun importInto(draft: ChatDraft, item: SystemDraft): DraftImportResult {
        val owner = item.target
        if (editors[owner] !== draft || !systemDraftInbox.isHead(item) || item.action != "compose") {
            return DraftImportResult.Obsolete
        }
        if (!canImportInto(draft)) return DraftImportResult.Wait
        draft.imports++
        try {
            return item.importOnPhone(repo, attachmentImporter) { files ->
                if (!systemDraftInbox.isHead(item)) return@importOnPhone false
                removals.commitAttachments(draft)
                draft.saving = true
                try {
                    writers[owner]?.join()
                    if (editors[owner] !== draft || owner in deleting || !systemDraftInbox.isHead(item)) {
                        return@importOnPhone false
                    }
                    val next = draft.append(item, files)
                    repo.saveDraft(next, item.id)
                    draft.committed(next)
                    true
                } finally { draft.saving = false }
            }
        } finally { draft.imports-- }
    }

    fun removeComposerAttachment(draft: ChatDraft, id: String) {
        if (draft.saving) return
        val target = draft.attachments.firstOrNull { it.id == id } ?: return
        draft.remove(target, removals)
    }

    fun saveImageToGallery(attachment: MessageAttachment) {
        scope.launch {
            try {
                gallerySaver.save(attachment)
                messages.toast("已保存到相册")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                messages.toast("未能保存图片，请检查相册权限和存储空间。")
            }
        }
    }

    // ---- 搜索跳转、草稿插入 ----

    suspend fun searchMessages(query: String, ownerId: String?): List<MessageSearchHit> = repo.searchMessages(query, ownerId)

    private data class DataSlice(
        val settings: AppSettings,
        val selection: ChatSession.Selection,
        val profiles: List<ProviderProfile>,
        val transcript: PrivateChatTranscript,
        val runtime: ChatRun.Display?,
    )

    private data class MetaSlice(
        val translatingId: String?,
        val errorBanner: String?,
        val speakingId: String?,
    )
}
