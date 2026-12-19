package com.henry.dalapp.feature.chat
import android.net.Uri
import com.henry.dalapp.agent.ContextBudget
import com.henry.dalapp.agent.TaskPlanTool
import com.henry.dalapp.session.TaskAlerts
import com.henry.dalapp.tasks.ScheduledTask
import com.henry.dalapp.tasks.TaskController
import com.henry.dalapp.tasks.TaskKind
import com.henry.dalapp.tasks.TaskResult
import com.henry.dalapp.tasks.TaskRun
import com.henry.dalapp.tasks.RunStatus
import com.henry.dalapp.tasks.scheduleTools
import com.henry.dalapp.speech.SpeechEngine
import com.henry.dalapp.speech.SpeechStore
import com.henry.dalapp.storage.ReplyVersion
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AgentRunEvent
import com.henry.dalapp.agent.AgentRunner
import com.henry.dalapp.agent.InterruptedReply
import com.henry.dalapp.agent.CompletionState
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ApprovalRequester
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.ContextCompactor
import com.henry.dalapp.agent.DalappPrompts
import com.henry.dalapp.agent.DeliverResponseConfig
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.DirectLlmClient
import com.henry.dalapp.agent.ToolReceipts
import com.henry.dalapp.agent.createDeliverResponseTools
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.agent.CompactionFailure
import com.henry.dalapp.agent.CompactionRun
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.mapLatest
import com.henry.dalapp.agent.ImageGenClient
import com.henry.dalapp.agent.ImageGenProvider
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
import com.henry.dalapp.storage.residentProfile
import com.henry.dalapp.agent.WebToolsClient
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.session.AssistantWorkspaces
import com.henry.dalapp.session.ExecutionEnvironments
import com.henry.dalapp.session.GenerationState
import com.henry.dalapp.session.McpToolbox
import com.henry.dalapp.session.SettingsState
import com.henry.dalapp.session.SkillCatalog
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.ConversationSummary
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.MessageSearchHit
import com.henry.dalapp.storage.LocalDraft
import com.henry.dalapp.agent.ProviderRequestException
import com.henry.dalapp.agent.ReplyIssue
import com.henry.dalapp.agent.MODEL_RETRY_MAX_WAIT_MS
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.delay
import com.henry.dalapp.agent.canReadWorkspaceImages
import com.henry.dalapp.media.WorkspaceImageSnapshot
import com.henry.dalapp.media.AttachmentImporter
import com.henry.dalapp.media.GallerySaver
import com.henry.dalapp.media.SpeechOutput
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import com.henry.dalapp.session.GenerationHost
import com.henry.dalapp.session.GenerationPhase
import com.henry.dalapp.session.GenerationProgress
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

data class PendingApproval(
    val call: ToolCall,
    val deferred: CompletableDeferred<Boolean>,
    val preview: JsonObject? = null,
)

data class MediaUiState(
    val draft: ChatDraft = ChatDraft(),
    val speakingMessageId: String? = null,
    /** 全文搜索选中的消息，聊天页滚动到位后清除。 */
    val jumpToMessageId: String? = null,
)

data class ChatRetry(val event: AgentRunEvent.ModelRetry, val retryAt: Long)

/** 聊天页的全部状态。 */
data class ChatUiState(
    val settings: AppSettings = AppSettings(),
    val currentConversation: ConversationSummary? = null,
    val messages: List<AgentMessage> = emptyList(),
    val streamingMessage: AgentMessage? = null,
    val retry: ChatRetry? = null,
    val runningToolCall: ToolCall? = null,
    val pendingApproval: PendingApproval? = null,
    val providerProfiles: List<ProviderProfile> = emptyList(),
    val activePreset: ModelPreset? = null,
    val activeReasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val activeApprovalMode: ApprovalMode = ApprovalMode.ASK,
    val contextUsage: ContextUsage = ContextUsage.Pending,
    val isGenerating: Boolean = false,
    val busyElsewhere: String? = null,
    val interruptedElsewhere: String? = null,
    val waitingElsewhere: Boolean = false,
    val saving: Boolean = false,
    val isCompacting: Boolean = false,
    val translatingMessageId: String? = null,
    val errorBanner: String? = null,
    val activeSkillIds: Set<String> = emptySet(),
    val workspaceStatus: EnvironmentStatus,
    val draftInsertion: ChatSession.DraftInsertion? = null,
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
    private val repo: DalappRepository,
    private val llmClient: DirectLlmClient,
    private val runner: AgentRunner,
    private val compactor: ContextCompactor,
    private val webTools: WebToolsClient,
    private val imageGen: ImageGenClient,
    private val attachmentImporter: AttachmentImporter,
    speechOutput: SpeechOutput,
    speechStore: SpeechStore,
    speechEngine: SpeechEngine,
    private val alerts: TaskAlerts,
    private val tasks: TaskController,
    private val gallerySaver: GallerySaver,
    private val workspace: LocalDirectoryWorkspace,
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

    private val settings = settingsState.settings
    private val activeConvId = session.activeConversationId
    private val isGenerating = generation.isGenerating

    val readingPositions = ChatReadingPositions { mark ->
        scope.launch {
            try {
                repo.saveReadingMark(mark)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { messages.toast("阅读位置未保存，请检查可用空间") }
        }
    }
    val restored = MutableStateFlow<Boolean?>(null)
    private val interrupted = MutableStateFlow<String?>(null)
    private val editors = mutableMapOf<String?, ChatDraft>()
    private fun editor(id: String?) = editors.getOrPut(id) { ChatDraft(id, changed = ::persistDraft) }

    // A pending write keeps only the newest text for its owner. A send joins it before transferring files.
    private val pendingDrafts = mutableMapOf<String?, LocalDraft>()
    private val writers = mutableMapOf<String?, Job>()
    private fun persistDraft(snapshot: LocalDraft) {
        val owner = snapshot.owner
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
        restored.value = null
        scope.launch {
            try {
                val drafts = repo.loadDrafts()
                readingPositions.restore(repo.loadReadingMarks())
                for (draft in drafts) editors[draft.owner] = ChatDraft(draft.owner, draft, ::persistDraft)
                interrupted.value = repo.recoverInterruptedRuns(
                    "上次回复中断，未自动重发消息或批准操作。没有回执的操作可能已经执行，请先到对应设备核对结果。",
                ).firstOrNull()
                restored.value = true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { restored.value = false }
        }
    }
    private val deleting = mutableSetOf<String>()
    val removals = ChatRemovalQueue()
    private val runOwner = MutableStateFlow<String?>(null)
    private var scheduledTurn: ScheduledTurn? = null
    val taskChatOwner: StateFlow<String?> = runOwner.map { owner -> owner.takeIf { scheduledTurn == null } }
        .stateIn(scope, SharingStarted.Eagerly, null)
    fun stopTaskChat() {
        if (scheduledTurn == null && runOwner.value != null) activeGenerationJob?.cancel()
    }
    private val saving = MutableStateFlow(false)
    private val newApprovalMode = MutableStateFlow(ApprovalMode.ASK)
    private val streamingMessage = MutableStateFlow<AgentMessage?>(null)
    private val retry = MutableStateFlow<ChatRetry?>(null)
    private val runningTool = MutableStateFlow<ToolCall?>(null)
    private val pendingApproval = MutableStateFlow<PendingApproval?>(null)
    private val isCompacting = MutableStateFlow(false)
    private val translatingId = MutableStateFlow<String?>(null)

    private var activeGenerationJob: Job? = null
    private var pendingOperation: Job? = null
    private val compressionOwner = MutableStateFlow<String?>(null)

    init { restoreEditors() }

    val speech = ChatSpeech(speechStore, speechEngine, speechOutput, scope, messages,
        rate = { settings.value.ttsSpeechRate }, isCurrent = { editors[it.owner] === it && it.owner == activeConvId.value })
    private val currentPlan = MutableStateFlow<TaskPlanProjection?>(null)
    private val planFlow = currentPlan.flatMapLatest { it?.state ?: flowOf(null) }
    private val versionFlow = activeConvId.flatMapLatest { id ->
        if (id == null) flowOf(null to emptyMap<String, List<ReplyVersion>>())
        else repo.observeReplyVersions(id).map { id to it }
    }
    private val messagesFlow = activeConvId.flatMapLatest { id ->
        if (id == null) flowOf(null to emptyList<AgentMessage>())
        else combine(repo.observeMessages(id), repo.observeRegenerationDraft(id)) { history, pending ->
            val question = pending?.let { candidate -> history.indexOfLast { it.id == candidate.questionId } } ?: -1
            id to if (pending == null || question < 0) history else history.take(question + 1) + pending.messages
        }
    }.stateIn(scope, SharingStarted.Eagerly, null to emptyList<AgentMessage>())

    private val lastMainInput = MutableStateFlow<LastMainInput?>(null)
    private val nextPrelude = MutableStateFlow(NextTurnPrelude())

    // A non-default server can be added, renamed or revoked without changing the selected device.
    private val contextDependencies = combine(
        skillCatalog.skills, mcp.discovered, mcp.servers, repo.memoryRepo.observeChanges(), environments.sshEnvironments,
    ) { _, _, _, _, _ -> Unit }

    // Reprice committed changes without serializing the entire transcript on each streamed token.
    private val contextInputs = combine(messagesFlow, session.selection, settings, contextDependencies,
        combine(environments.activeStatus, runOwner, nextPrelude, ::Triple)) { history, selection, settings, _, (environment, running, next) ->
        val preview = next.takeUnless { running != null && running == history.first }
        ContextInput(history.first, history.second, selection.activePreset?.copy(reasoningLevel = selection.reasoningLevel),
            settings, environment, preview)
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private val contextCost = contextInputs.filterNotNull().mapLatest { input ->
        val preset = input.preset ?: return@mapLatest ContextReading(input)
        try {
            environments.forTurn(input.settings.activeEnvironmentId).use { env ->
                val delivery = input.settings.deliverResponse
                val request = requestFor(input.messages, preset, input.owner, env, input.settings)
                val estimate = withContext(Dispatchers.Default) {
                    request.estimateWithTail(input.nextTurn?.forRequest(delivery, preset).orEmpty())
                }
                ContextReading(input, estimate, request, env.sshConfig)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            messages.error("暂时无法计算上下文用量，请检查工作区与记忆文件。")
            ContextReading(input)
        }
    }

    private val contextWithUsage = combine(contextCost, lastMainInput, ::Pair).mapLatest { (reading, sample) ->
        val request = reading.request
        val actual = if (sample == null || request == null) null else withContext(Dispatchers.Default) {
            sample.tokensFor(request, reading.ssh)
        }
        ContextDisplay(reading.input, reading.estimate, sample, actual)
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private val mediaFlow = combine(speech.speakingId, session.jumpToMessage, newApprovalMode) { speaking, jump, mode ->
        Triple(speaking, jump, mode)
    }

    private val runtimeFlow = combine(
        combine(streamingMessage, retry, ::Pair),
        runningTool,
        pendingApproval,
        runOwner,
        combine(isCompacting, saving) { compacting, saving -> compacting to saving },
    ) { stream, tool, approval, owner, flags ->
        RuntimeSlice(stream.first, stream.second, tool, approval, owner, flags.first, flags.second)
    }

    private val metaFlow = combine(
        translatingId,
        messages.error,
        session.draftInsertion,
        environments.activeStatus,
        mediaFlow,
    ) { translating, error, draft, envStatus, media ->
        MetaSlice(translating, error, draft, envStatus, media)
    }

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
        .combine(combine(metaFlow, interrupted, ::Pair)) { data, (meta, recovered) ->
        val rt = data.runtime
        val id = data.selection.currentConversation?.id
        val runningHere = rt.owner != null && rt.owner == id
        val stream = rt.streamingMessage?.takeIf { draft -> runningHere && data.messages.none { it.id == draft.id } }
        val task = scheduledTurn?.takeIf { runningHere }
        ChatUiState(
            ready = true,
            settings = data.settings,
            currentConversation = data.selection.currentConversation,
            messages = data.messages,
            streamingMessage = stream,
            retry = rt.retry.takeIf { stream?.isStreaming == true },
            runningToolCall = rt.runningToolCall.takeIf { runningHere },
            pendingApproval = rt.pendingApproval.takeIf { runningHere },
            providerProfiles = data.profiles,
            activePreset = task?.preset ?: data.selection.activePreset,
            activeReasoningLevel = task?.preset?.reasoningLevel ?: data.selection.reasoningLevel,
            activeApprovalMode = task?.plan?.spec?.approval ?: if (id == null) meta.media.third else data.selection.approvalMode,
            isGenerating = runningHere,
            busyElsewhere = rt.owner.takeUnless { runningHere },
            interruptedElsewhere = recovered?.takeIf { it != id },
            waitingElsewhere = !runningHere && rt.pendingApproval != null,
            saving = rt.saving,
            isCompacting = rt.isCompacting && compressionOwner.value == id,
            translatingMessageId = meta.translatingId,
            errorBanner = meta.errorBanner,
            activeSkillIds = SkillActivationProjector.activeSkillIds(data.messages),
            workspaceStatus = task?.workspace ?: meta.workspaceStatus,
            draftInsertion = meta.draftInsertion?.takeIf { it.owner == id },
            media = MediaUiState(editor(id), meta.media.first, meta.media.second),
        )
    }.combine(combine(contextWithUsage, contextInputs, lastMainInput, ::Triple)) { state, (reading, current, measured) ->
        state.copy(contextUsage = reading?.forState(state, current, measured) ?: ContextUsage.Pending)
    }.combine(versionFlow) { state, (owner, versions) ->
        if (owner == state.currentConversation?.id) state.copy(versions = versions) else state
    }.combine(planFlow) { state, plan ->
        state.copy(taskPlan = plan?.takeIf { state.isGenerating && it.conversationId == state.currentConversation?.id })
    }.stateIn(scope, SharingStarted.Eagerly, ChatUiState(workspaceStatus = workspace.status))

    // ---- 对话 ----

    suspend fun openNotification(id: String): Boolean {
        if (repo.getConversation(id) == null) return false
        selectConversation(id)
        return true
    }

    fun selectConversation(id: String) {
        session.jumpToMessage.value = null
        readingPositions.openLatest = id
        switchTo(id)
    }
    fun startNewConversation() = switchTo(null)

    private fun switchTo(id: String?) {
        if (activeConvId.value != id) {
            messages.error.value = null
            session.jumpToMessage.value = null
            speech.cancelInput()
            speech.stop()
        }
        if (id == interrupted.value) interrupted.value = null
        session.selectConversation(id)
        scope.launch {
            try {
                repo.preferences.update { it.copy(lastConversationId = id) }
            } catch (e: java.io.IOException) {
                messages.toast("未能保存这次切换，下次启动可能回到上一个对话")
            }
        }
    }

    fun deleteConversation(id: String) {
        if (id == runOwner.value || saving.value || isCompacting.value) {
            messages.toast("请等当前操作完成，或先回到对话停止生成")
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
                id == runOwner.value || saving.value || isCompacting.value || (current?.imports ?: 0) > 0) {
                messages.toast("对话有新内容或操作，已保留")
            } else commitConversationRemoval(id)
        }
    }

    private fun commitConversationRemoval(id: String) {
        if (!deleting.add(id)) return
        scope.launch {
            try {
                repo.deleteConversation(id)
                if (activeConvId.value == id) startNewConversation()
                readingPositions.forget(id)
                editors.remove(id)
                writers.remove(id)
                pendingDrafts.remove(id)
                if (interrupted.value == id) interrupted.value = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.error("未能完成删除，请检查对话列表后重试。")
            } finally {
                deleting.remove(id)
            }
        }
    }

    fun togglePinConversation(id: String) {
        scope.launch {
            repo.updateConversation(id) { it.copy(pinned = !it.pinned) }
        }
    }

    fun renameConversation(id: String, newTitle: String) {
        val cleaned = newTitle.trim()
        if (cleaned.isEmpty()) return
        scope.launch {
            repo.updateConversation(id) { it.copy(title = cleaned) }
        }
    }

    fun selectPresetForCurrent(preset: ModelPreset) {
        scope.launch { session.selectPreset(preset) }
    }

    private fun currentState(): ChatUiState? = uiState.value.takeIf { it.currentConversation?.id == activeConvId.value }

    fun setReasoningLevel(level: ReasoningLevel) {
        val state = currentState() ?: return
        val convId = state.currentConversation?.id
        scope.launch {
            if (convId != null) {
                repo.updateConversation(convId) { it.copy(reasoningLevel = level) }
            }
            val activePreset = state.activePreset
            if (activePreset != null) {
                val owner = session.providerProfiles.value.firstOrNull { p -> p.models.any { it.id == activePreset.id } }
                if (owner != null) {
                    val updatedModels = owner.models.map { m ->
                        if (m.id == activePreset.id) m.copy(reasoningLevel = level) else m
                    }
                    repo.saveProviderProfile(owner.copy(models = updatedModels))
                }
            }
        }
    }

    private var changingApproval = false

    fun toggleApprovalMode() {
        if (saving.value || changingApproval) return
        if (isGenerating.value && runOwner.value == activeConvId.value) {
            messages.toast("请先停止当前任务或等待它结束，再更改审批模式。")
            return
        }
        val state = currentState() ?: return
        val id = state.currentConversation?.id
        val next = if (state.activeApprovalMode == ApprovalMode.ASK) ApprovalMode.AUTO else ApprovalMode.ASK
        changingApproval = true
        scope.launch {
            try {
                if (id == null) newApprovalMode.value = next
                else repo.updateConversation(id) { it.copy(approvalMode = next) } ?: return@launch
                messages.toast("已切换为${next.labelZh}")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { messages.error("未能更改审批设置。请先核对当前模式。") }
            finally { changingApproval = false }
        }
    }

    fun resolveApproval(request: PendingApproval, approved: Boolean) {
        if (runOwner.value != activeConvId.value || pendingApproval.value !== request) return
        val pending = pendingApproval.value ?: return
        pendingApproval.value = null
        pending.deferred.complete(approved)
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
        submit(draft, sendingDraft = true) { state, preset, run, env, prelude ->
            val seed = text.ifEmpty { attachments.first().name }
            val question = AgentMessage(role = MessageRole.USER, content = text, attachments = attachments)
            val history = draft.owner?.let { repo.getMessages(it) }.orEmpty()
            val request = requestFor(history, preset.copy(reasoningLevel = state.activeReasoningLevel), draft.owner, env,
                state.settings)
            val marker = prepareCheckpoint(run, request, pending = question, pendingTail = prelude)
            currentCoroutineContext().ensureActive()
            draft.owner?.let { validateBeforeSend(state, it) }
            val checkpoint = marker?.let { DalappRepository.PendingSummary(it, history) }
            val id = repo.saveQuestion(
                draft.owner, question,
                seed.take(24).replace('\n', ' '), preset.id, state.activeReasoningLevel,
                state.activeApprovalMode, state.workspaceStatus.rootPath, checkpoint = checkpoint,
            )
            draft.saved()
            if (draft.owner == null) newApprovalMode.value = ApprovalMode.ASK
            id
        }
    }

    fun branchFrom(questionId: String, newText: String?) {
        val id = activeConvId.value ?: return
        if (newText != null && newText.isBlank()) return
        submit(editor(id)) { state, _, _, _, _ ->
            val title = state.currentConversation?.title.orEmpty().removePrefix("分支 · ")
            repo.branchConversation(id, questionId, newText?.trim(), "分支 · $title")
        }
    }

    private class SelectionChanged : Exception()
    private class StaleReply : Exception()

    private suspend fun validateBeforeSend(state: ChatUiState, owner: String) {
        if (activeConvId.value != owner || repo.getConversation(owner)?.approvalMode != state.activeApprovalMode ||
            currentState()?.activePreset != state.activePreset ||
            currentState()?.activeReasoningLevel != state.activeReasoningLevel ||
            settings.value.compactionPresetId != state.settings.compactionPresetId) throw SelectionChanged()
    }

    fun regenerateHere(questionId: String, expectedTail: String) {
        val id = activeConvId.value ?: return
        val state = currentState() ?: return
        val question = state.messages.firstOrNull { it.id == questionId } ?: return
        if (question.attachments.any { it.kind == AttachmentKind.IMAGE } && state.activePreset?.supportsVision == false) {
            editor(id).error = "当前模型不能查看原问题中的图片，请切换模型后重答。"
            return
        }
        submit(editor(id), replacement = questionId to expectedTail) { _, _, _, _, _ -> id }
    }

    private fun submit(
        draft: ChatDraft,
        sendingDraft: Boolean = false,
        replacement: Pair<String, String>? = null,
        persist: suspend (ChatUiState, ModelPreset, CompactionRun, AssistantWorkspaces, List<AgentMessage>) -> String,
    ) {
        if (saving.value || isGenerating.value || isCompacting.value || pendingOperation != null) return
        val state = currentState() ?: return
        if (state.currentConversation?.id != draft.owner || draft.owner in deleting) return
        val preset = state.activePreset
        if (preset == null || preset.model.isBlank()) {
            messages.error("请先选择可用的模型，再发送消息。")
            return
        }
        if (changingApproval) {
            draft.error = "正在保存审批设置，请稍后发送。"
            return
        }
        // Freeze what the user saw before the foreground service, checkpoint or approval can suspend.
        val defaultId = state.settings.activeEnvironmentId
        val env = environments.forTurn(defaultId)
        val expected = state.workspaceStatus
        if (settings.value.activeEnvironmentId != defaultId || expected != env.selectedStatus) {
            draft.error = "工作区已切换，请确认默认工作区后再发送。"
            return
        }
        val release = generation.tryAcquireChatOperation() ?: run {
            draft.error = "另一项操作还在进行，请稍后再发送。"
            return
        }
        if (sendingDraft) removals.commitAttachments(draft)
        saving.value = true
        draft.saving = true
        draft.error = null
        messages.error.value = null
        val submission = scope.launch {
            try {
                host.run(GenerationProgress(draft.owner)) {
                    writers[draft.owner]?.join()
                    // A revocation may have finished writing before the projection reached Compose.
                    val mode = if (draft.owner == null) newApprovalMode.value
                        else checkNotNull(repo.getConversation(draft.owner)).approvalMode
                    if (mode != state.activeApprovalMode) {
                        draft.error = "审批设置已更改，请核对后再发送。"
                        return@run
                    }
                    val run = compressionRun(state, preset)
                    val delivery = state.settings.deliverResponse
                    val prelude = nextPrelude.value.forRequest(delivery, preset)
                    val id = persist(state, preset, run, env, prelude)
                    if (activeConvId.value == draft.owner && id != draft.owner) switchTo(id)
                    val history = replacement?.let { (question, tail) ->
                        repo.beginRegeneration(id, question, tail) ?: throw StaleReply()
                    }
                    draft.saving = false
                    saving.value = false
                    if (prelude.isNotEmpty()) nextPrelude.value = NextTurnPrelude()
                    runAgent(id, preset, state.activeReasoningLevel, mode, env, run, delivery, prelude, history)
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
                draft.error = "这条回复已经变更，请重新选择要重答的问题。"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                draft.error = "消息未保存，请检查存储空间后重试。"
            } finally {
                draft.saving = false
                saving.value = false
                withContext(NonCancellable + Dispatchers.IO) { env.close() }
            }
        }
        pendingOperation = submission
        submission.invokeOnCompletion {
            if (pendingOperation === submission) pendingOperation = null
            release()
        }
    }

    fun deleteMessage(messageId: String) {
        val convId = currentState()?.currentConversation?.id ?: return
        if (runOwner.value == convId || saving.value || isCompacting.value) return
        removals.stage("即将删除这条消息") {
            if (runOwner.value == convId || saving.value || isCompacting.value) {
                messages.toast("对话正在处理请求，已保留消息")
            } else commitMessageRemoval(convId, messageId)
        }
    }

    private fun commitMessageRemoval(convId: String, messageId: String) {
        scope.launch {
            try {
                repo.deleteMessage(convId, messageId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                editors[convId]?.error = "删除消息失败，请稍后重试。"
            }
        }
    }

    fun stopGeneration() {
        if (runOwner.value != null && runOwner.value == activeConvId.value) {
            val schedule = scheduledTurn
            if (schedule == null) activeGenerationJob?.cancel() else tasks.stop(schedule.runId)
        } else if (isCompacting.value && compressionOwner.value == activeConvId.value) pendingOperation?.cancel()
    }

    /** The worker holds the same chat reservation as an interactive generation. */
    suspend fun executeScheduled(task: ScheduledTask, run: TaskRun, windowEnding: () -> Boolean): TaskResult {
        if (restored.filterNotNull().first() != true) return TaskResult.failure("未能恢复对话记录，请重新打开应用。")
        val spec = task.spec
        val presets = repo.getProviderProfiles().flatMap { it.toPresets() }
        val preset = presets.firstOrNull { it.id == spec.presetId && it.model.isNotBlank() }
            ?: return TaskResult.failure("原模型不可用，请编辑任务并选择模型。")
        if (spec.kind == TaskKind.CHECK && !preset.supportsTools) {
            return TaskResult.failure("主动检查需要能使用工具的模型，请编辑任务。")
        }
        val env = environments.forScheduledTurn(spec.workspaceId)
        try {
            if (!env.selectedStatus.ready) return TaskResult.failure("原工作区不可用，请核对设备和授权。")
            val currentSettings = repo.preferences.settings.first()
            currentCoroutineContext().ensureActive()
            val cursor = run.cursor
            val (id, taskTurn) = withContext(NonCancellable) {
                if (cursor == null) {
                    val turn = ScheduledTurn(task, run.id, preset, env.selectedStatus, windowEnding = windowEnding)
                    repo.startTaskQuestion(task, run.id, turn.history.single(), preset.reasoningLevel, env.selectedStatus.rootPath) to turn
                } else {
                    val inbox = checkNotNull(run.conversationId)
                    val history = repo.resumeTaskQuestion(run.id, cursor)
                    inbox to ScheduledTurn(task, run.id, preset, env.selectedStatus, history, windowEnding)
                }
            }
            scheduledTurn = taskTurn
            try {
                val compactionId = currentSettings.compactionPresetId
                val summaryPreset = if (compactionId == null) preset else presets.firstOrNull { it.id == compactionId }
                val compression = compactor.newRun(currentSettings.autoCompactPercent, summaryPreset, repo::recordRequestLog) { }
                runAgent(id, preset, preset.reasoningLevel, spec.approval, env, compression, currentSettings.deliverResponse,
                    emptyList(), scheduled = taskTurn)
                return checkNotNull(taskTurn.result)
            } finally {
                scheduledTurn = null
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { env.close() }
        }
    }

    private suspend fun promptFor(
        history: List<AgentMessage>, preset: ModelPreset, env: AssistantWorkspaces, currentSettings: AppSettings,
        scheduled: Boolean = false,
    ): String {
        val skillCatalogPrompt = SkillActivationProjector.buildCatalogPrompt(skillCatalog.skills.value)
        val isFirstRun = !scheduled && session.conversations.value.size <= 1 && history.size <= 1
        return DalappPrompts.buildSystemPrompt(
            profile = currentSettings.residentProfile,
            directory = repo.memoryRepo.directory(),
            workspaceSummary = env.tools.description,
            skillCatalog = skillCatalogPrompt,
            isFirstRun = isFirstRun,
            deliverResponseActive = DeliverResponseProtocol.isActive(currentSettings.deliverResponse, preset),
            supportsTools = preset.supportsTools,
        )
    }

    private fun toolsFor(
        preset: ModelPreset, env: AssistantWorkspaces, conversationImages: List<MessageAttachment>, currentSettings: AppSettings,
        snapshots: WorkspaceImageSnapshot = WorkspaceImageSnapshot(repo.attachmentStore),
        approval: ApprovalMode = ApprovalMode.ASK,
    ): ToolRegistry {
        val delivery = currentSettings.deliverResponse
        val capabilityTools = buildList {
            if (preset.supportsTools) {
                addAll(scheduleTools(tasks, preset, approval, env.tools::publicTarget))
                add(UpdateProfileTool(currentSettings.residentProfile, repo.preferences::replaceResidentProfile))
            }
            if (DeliverResponseProtocol.isActive(delivery, preset)) {
                addAll(createDeliverResponseTools(delivery))
            }
            addAll(webTools.createTools { settings.value.webSearch })
            if (currentSettings.imageGen.provider != ImageGenProvider.NONE) {
                add(
                    imageGen.createTool(
                        configProvider = { settings.value.imageGen },
                        conversationImagesProvider = { conversationImages.toList() },
                    ),
                )
            }
        }
        return ToolRegistry(
            env.tools.createTools(
                memory = repo.memoryRepo.files,
                images = if (preset.canReadWorkspaceImages) snapshots else null,
            ) + skillCatalog.tools +
                capabilityTools +
                mcp.agentTools() + TaskPlanTool,
        )
    }

    private suspend fun requestFor(
        history: List<AgentMessage>, preset: ModelPreset, id: String?, env: AssistantWorkspaces,
        currentSettings: AppSettings = settings.value,
    ) = LlmChatRequest(preset, promptFor(history, preset, env, currentSettings), history,
        toolsFor(preset, env, emptyList(), currentSettings).definitions(), id)

    private fun compressionRun(state: ChatUiState, main: ModelPreset): CompactionRun {
        val selected = state.settings.compactionPresetId
        val preset = if (selected == null) main.copy(reasoningLevel = state.activeReasoningLevel)
            else state.providerProfiles.firstNotNullOfOrNull { profile ->
                profile.models.firstOrNull { it.id == selected }?.let(profile::toPreset)
            }
        return compactor.newRun(state.settings.autoCompactPercent, preset, repo::recordRequestLog) { active ->
            if (active) lastMainInput.value = null
            compressionOwner.value = if (active) runOwner.value ?: state.currentConversation?.id else null
            isCompacting.value = active
            host.update(GenerationProgress(runOwner.value ?: state.currentConversation?.id,
                if (active) GenerationPhase.COMPACTING else if (runOwner.value != null) GenerationPhase.GENERATING else GenerationPhase.PREPARING))
        }
    }

    private suspend fun prepareCheckpoint(
        run: CompactionRun,
        request: LlmChatRequest,
        pending: AgentMessage? = null,
        manual: Boolean = false,
        pendingTail: List<AgentMessage> = emptyList(),
    ): AgentMessage? {
        val id = request.conversationId
        val running = pending == null && !manual
        suspend fun save(marker: AgentMessage) {
            if (id == null || request.messages.isEmpty()) return
            val record = DalappRepository.PendingSummary(marker, request.messages)
            if (running) repo.saveRunSummary(id, record) else repo.saveSummary(id, record)
        }
        val marker = try {
            run.prepare(request, pending, manual, pendingTail)
        } catch (failure: CompactionFailure) {
            // A live failure is written by the run's terminal handler, once, alongside its journal update.
            if (!running) failure.marker?.let { save(it) }
            throw failure
        }
        currentCoroutineContext().ensureActive()
        if (running && marker != null) save(marker)
        return marker
    }

    private suspend fun runAgent(
        conversationId: String,
        preset: ModelPreset,
        reasoningLevel: ReasoningLevel,
        approvalMode: ApprovalMode,
        env: AssistantWorkspaces,
        compression: CompactionRun,
        delivery: DeliverResponseConfig,
        prelude: List<AgentMessage>,
        regenerationHistory: List<AgentMessage>? = null,
        scheduled: ScheduledTurn? = null,
    ) {
        val runId = scheduled?.runId ?: java.util.UUID.randomUUID().toString()
        val plan = TaskPlanProjection(conversationId)
        currentPlan.value = plan
        runOwner.value = conversationId
        lastMainInput.value = null
        isGenerating.value = true
        streamingMessage.value = null
        runningTool.value = null

        activeGenerationJob = currentCoroutineContext().job
        host.update(GenerationProgress(conversationId, GenerationPhase.GENERATING))
        kotlinx.coroutines.coroutineScope {
            try {
                val baseHistory = scheduled?.history ?: regenerationHistory ?: repo.getMessages(conversationId)
                val conversationImages = baseHistory
                    .flatMap { it.attachments }
                    .filter { it.kind == AttachmentKind.IMAGE }
                    .toMutableList()
                val snapshots = WorkspaceImageSnapshot(repo.attachmentStore)
                // The prompt and guarded profile edits see the same settings throughout this run.
                val runSettings = repo.preferences.settings.first().copy(deliverResponse = delivery)
                val toolRegistry = toolsFor(preset, env, conversationImages, runSettings, snapshots, approvalMode)
                scheduled?.report?.let(toolRegistry::register)
                val systemPrompt = promptFor(baseHistory, preset, env, runSettings, scheduled != null) + scheduled?.context().orEmpty()
                val history = if (prelude.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    val committed = prelude.map { it.copy(createdAt = now + it.createdAt) }
                    withContext(NonCancellable) { repo.appendPrelude(conversationId, committed) }
                    baseHistory + committed
                } else {
                    baseHistory
                }
                val approver = object : ApprovalRequester {
                    override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = ask(call, null)
                    override suspend fun requestPreparedApproval(call: ToolCall, tool: ToolDefinition, preview: JsonObject) =
                        ask(call, preview)

                    private suspend fun ask(call: ToolCall, preview: JsonObject?): Boolean {
                        val deferred = CompletableDeferred<Boolean>()
                        pendingApproval.value = PendingApproval(call, deferred, preview)
                        val requestId = "$runId:${java.util.UUID.randomUUID()}"
                        return try {
                            scheduled?.let { repo.taskStore.approval(it.runId, true) }
                            host.update(GenerationProgress(conversationId, GenerationPhase.APPROVAL))
                            alerts.localApprovalRequested(conversationId, requestId)
                            deferred.await().also { scheduled?.let { repo.taskStore.approval(it.runId, false) } }
                        } catch (e: CancellationException) {
                            // The prepared operation never ran when the user stopped at the approval card.
                            runningTool.value = null
                            throw e
                        } finally {
                            host.update(GenerationProgress(conversationId, GenerationPhase.GENERATING))
                            alerts.localApprovalResolved(conversationId, requestId)
                            if (pendingApproval.value?.deferred === deferred) {
                                pendingApproval.value = null
                            }
                        }
                    }
                }

                val checkpoints = launch {
                    var lastSave = 0L
                    streamingMessage.collectLatest { part ->
                        if (part == null || !part.isStreaming || part.content.isBlank()) return@collectLatest
                        delay((lastSave + 350L - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                        try {
                            withContext(NonCancellable) { repo.checkpointReply(conversationId, part) }
                            lastSave = android.os.SystemClock.elapsedRealtime()
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { editor(conversationId).error = "无法暂存回复，请检查可用空间。" }
                    }
                }
                try {
                    var lastMainRequest: LlmChatRequest? = null
                    val produced = runner.run(
                        preset = preset,
                        systemPrompt = systemPrompt,
                        initialHistory = history,
                        toolRegistry = toolRegistry,
                        approvalMode = approvalMode,
                        approvalRequester = approver,
                        conversationId = conversationId,
                        reasoningLevel = reasoningLevel,
                        beforeRequest = { request ->
                            if (scheduled != null && scheduled.shouldYield(request.messages)) {
                                if (request.messages.any { it.toolStatus == com.henry.dalapp.agent.ToolOutcomeStatus.UNCONFIRMED }) {
                                    scheduled.complete(request.messages, "")
                                    repo.finishRun(conversationId, notice = AgentMessage(role = MessageRole.NOTICE,
                                        content = checkNotNull(scheduled.result).detail, isError = true))
                                } else {
                                    repo.parkTask(runId, request.messages)
                                    scheduled.result = TaskResult(RunStatus.CONTINUING, "")
                                }
                                throw TaskWindowEnded()
                            }
                            // A scheduled request sees just its own turn. Its checkpoint offsets do not
                            // correspond to the inbox's full transcript and must stay in this runner.
                            val marker = if (scheduled == null) prepareCheckpoint(compression, request)
                                else compression.prepare(request)
                            // Mirror AgentRunner's applied checkpoint, not a reconstructed UI request.
                            lastMainRequest = if (marker == null) request else request.copy(messages = request.messages + marker)
                            marker
                        },
                        onStreamDraft = { draft ->
                            streamingMessage.value = draft
                        },
                        onEvent = { event ->
                            when (event) {
                                is AgentRunEvent.ModelRetry -> {
                                    // Recovery may add transient messages below the beforeRequest hook.
                                    lastMainRequest = null
                                    retry.value = ChatRetry(event, android.os.SystemClock.elapsedRealtime() + event.waitMs)
                                }
                                is AgentRunEvent.AssistantCommitted -> {
                                    retry.value = null
                                    if (event.message.toolCalls.isEmpty() && !event.message.hasVisibleText() && event.message.attachments.isEmpty()) {
                                        throw InterruptedReply(CompletionState.INCOMPLETE)
                                    }
                                    // Keep the same keyed row visible until Room delivers the committed reply.
                                    withContext(NonCancellable) {
                                        repo.commitReply(conversationId, event.message)
                                        streamingMessage.value = event.message
                                    }
                                    if (uiState.value.currentConversation?.id == conversationId &&
                                        (regenerationHistory == null || event.message.toolCalls.isEmpty())) {
                                        combine(activeConvId, uiState) { id, state ->
                                            id != conversationId || state.messages.any { it.id == event.message.id }
                                        }.first { it }
                                    }
                                    streamingMessage.value = null
                                }

                                is AgentRunEvent.ToolStarted -> {
                                    runningTool.value = event.call
                                }

                                is AgentRunEvent.ToolFinished -> {
                                    runningTool.value = null
                                    withContext(NonCancellable) {
                                        if (repo.appendMessage(conversationId, event.message)) {
                                            snapshots.receiptStored(event.message.attachments)
                                        }
                                    }
                                    plan.onToolFinished(event)
                                    conversationImages.addAll(event.message.attachments.filter { it.kind == AttachmentKind.IMAGE })
                                }

                                is AgentRunEvent.RequestLogged -> {
                                    repo.recordRequestLog(event.log)
                                }
                            }
                        },
                    )
                    val producedReceipts = ToolReceipts(produced)
                    val spoken = produced.lastOrNull { it.role == MessageRole.ASSISTANT }
                    val measured = if (scheduled != null) null else withContext(Dispatchers.Default) {
                        LastMainInput.completed(lastMainRequest, produced, env.sshConfig)
                    }
                    repo.completeRun(conversationId)
                    if (scheduled != null) {
                        scheduled.complete(produced, spoken?.let { DeliverResponseProtocol.readableText(it, producedReceipts) }.orEmpty())
                    } else {
                        lastMainInput.value = measured
                        alerts.localCompleted(conversationId, runId)
                        if (activeConvId.value == conversationId && spoken != null) {
                            speech.autoRead(conversationId, spoken, DeliverResponseProtocol.readableText(spoken, producedReceipts))
                        }
                    }
                } finally {
                    checkpoints.cancel()
                    snapshots.discardPending()
                }
            } catch (_: TaskWindowEnded) {
                // The journal and the task outcome were resolved together at the request boundary.
                check(scheduled?.result != null)
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    try {
                        repo.finishRun(conversationId, streamingMessage.value,
                            AgentMessage(role = MessageRole.NOTICE, content = if (runningTool.value != null && pendingApproval.value == null)
                                "回复已停止。没有回执的操作可能已经执行，请到对应设备核对后再试。"
                            else "回复已停止，已执行的操作不会撤销。"))
                        if (regenerationHistory != null) messages.toast("已停止重答，保留了原回答。")
                    } catch (storageError: Exception) {
                        editor(conversationId).error = "已停止生成，部分回复未能保存。"
                    }
                }
                throw e
            } catch (e: Exception) {
                try {
                    val marker = if (scheduled != null) null else (e as? CompactionFailure)?.marker
                    val reason = replyFailure(e)
                    repo.finishRun(conversationId, streamingMessage.value, marker ?: AgentMessage(
                        role = MessageRole.NOTICE, content = reason, isError = true,
                    ))
                    if (scheduled == null) alerts.localFailed(conversationId, runId)
                    else scheduled.result = TaskResult.failure(reason)
                    if (regenerationHistory != null) editor(conversationId).error = "重答未完成，原回答已保留。${replyFailure(e)}"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (storageError: Exception) {
                    editor(conversationId).error = "未能保存回复，请检查存储空间。提问已保留。"
                }
            } finally {
                retry.value = null
                streamingMessage.value = null
                runningTool.value = null
                pendingApproval.value = null
                runOwner.value = null
                plan.finish()
                currentPlan.value = null
                isGenerating.value = false
                activeGenerationJob = null
            }
        }
    }

    private fun replyFailure(error: Exception): String {
        val failure = error as? ProviderRequestException
        val code = failure?.failureStatus
        val waitMs = failure?.retryAfterMillis
        val detail = when {
            error is CompactionFailure -> error.reason
            error is com.henry.dalapp.agent.ModelInputTooLarge -> error.message.orEmpty()
            error is DalappRepository.HistoryChanged -> "压缩期间对话有变化，已停止生成。请核对后重试。"
            error is InterruptedReply -> "${error.issue.label}。请从当前进度继续。"
            code == 401 || code == 403 -> "模型服务未授权访问，请检查密钥和模型权限（$code）。"
            failure?.retryable == true && waitMs != null && waitMs > MODEL_RETRY_MAX_WAIT_MS ->
                "模型服务要求等待 ${1 + (waitMs - 1) / 1000} 秒，请稍后重试。"
            code == 408 -> "模型请求超时，请稍后重试。"
            code == 429 -> "模型服务请求过多，请稍后再试或检查用量限制（429）。"
            code != null && code >= 500 -> "模型服务暂时不可用（$code），请稍后再试。"
            code != null && code >= 400 -> "模型服务返回错误（$code），请核对模型、服务地址或稍后再试。"
            failure?.issue == ReplyIssue.UNCONFIRMED -> "${ReplyIssue.UNCONFIRMED.label}。未自动重发，请先核对进度。"
            failure?.issue != null -> "${failure.issue?.label}。请查看「用量与请求日志」了解详情。"
            error is java.net.SocketTimeoutException -> "${ReplyIssue.TIMEOUT.label}。请稍后继续。"
            failure?.retryable == true || error is java.net.UnknownHostException || error is java.net.ConnectException ->
                "无法连接模型服务，请检查网络和服务地址。"
            error is java.io.IOException -> "读写数据时发生异常（${error.javaClass.simpleName}）。请核对已执行的操作。"
            else -> "处理回复时发生异常（${error.javaClass.simpleName}）。请核对已执行的操作。"
        }
        val count = retry.value?.event?.attempt ?: return detail
        return "回复中断，已自动重试 $count 次\n$detail"
    }

    // ---- 消息工具 ----

    fun translateMessage(message: AgentMessage) {
        val state = currentState() ?: return
        val owner = state.currentConversation?.id ?: return
        if (state.messages.none { it.id == message.id }) return
        val preset = state.activePreset ?: run {
            messages.error("请先在「设置 → 模型服务」中添加模型。")
            return
        }
        val sourceText = DeliverResponseProtocol.readableText(message, ToolReceipts(state.messages))
        if (translatingId.value != null || sourceText.isBlank()) return
        translatingId.value = message.id
        scope.launch {
            try {
                val targetLang = if (sourceText.any { it in '\u4E00'..'\u9FFF' }) "自然流畅的英文" else "自然流畅的简体中文"
                val result = llmClient.streamChat(
                    LlmChatRequest(
                        preset = preset,
                        systemPrompt = "你是一个精准翻译助手，只输出翻译后的正文，不要附加解释。",
                        messages = listOf(
                            AgentMessage(
                                role = MessageRole.USER,
                                content = "请将下面内容翻译成${targetLang}：\n\n${sourceText}",
                            ),
                        ),
                        conversationId = owner,
                        reasoningLevel = ReasoningLevel.OFF,
                    ),
                )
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
            catch (e: java.io.IOException) { messages.error("未能保存自动压缩设置。") }
        }
    }

    fun setCompactionPreset(id: String?) {
        scope.launch {
            try { repo.preferences.update { it.copy(compactionPresetId = id) } }
            catch (e: java.io.IOException) { messages.error("未能保存压缩模型设置。") }
        }
    }

    fun compactCurrentConversation() {
        val state = currentState() ?: return
        val convId = state.currentConversation?.id ?: return
        val preset = state.activePreset ?: return messages.error("请先在「设置 → 模型服务」中添加模型。")
        if (isGenerating.value || isCompacting.value || saving.value || pendingOperation != null) return
        val release = generation.tryAcquireChatOperation() ?: return messages.toast("另一项操作还在进行，请稍后再压缩。")
        saving.value = true
        val operation = scope.launch {
            try {
                editor(convId).error = null
                host.run(GenerationProgress(convId, GenerationPhase.COMPACTING)) {
                    val history = repo.getMessages(convId)
                    val request = environments.forTurn(state.settings.activeEnvironmentId).use { env ->
                        requestFor(history, preset.copy(reasoningLevel = state.activeReasoningLevel), convId, env, state.settings)
                    }
                    val marker = prepareCheckpoint(compressionRun(state, preset), request, manual = true)
                    if (marker == null) {
                        messages.toast("已保留最近一轮，暂时没有更早的内容可压缩。")
                        return@run
                    }
                    validateBeforeSend(state, convId)
                    repo.saveSummary(convId, DalappRepository.PendingSummary(marker, history))
                    if (marker.compaction?.skipped == true) messages.toast("摘要没有缩短上下文，已保留原文。")
                    else messages.toast("压缩完成，已保留最近一轮。")
                }
            } catch (_: GenerationUnavailable) { editor(convId).error = "无法启动后台任务，请回到应用后重试。" }
            catch (e: CancellationException) { throw e }
            catch (e: CompactionFailure) { editor(convId).error = e.reason }
            catch (_: SelectionChanged) { editor(convId).error = "压缩期间会话或设置有变化，未应用摘要。" }
            catch (_: DalappRepository.HistoryChanged) { editor(convId).error = "对话内容已变更，未应用摘要。" }
            catch (_: Exception) { editor(convId).error = "未能保存摘要，原对话已保留。" }
            finally { saving.value = false }
        }
        pendingOperation = operation
        operation.invokeOnCompletion {
            if (pendingOperation === operation) pendingOperation = null
            release()
        }
    }

    // ---- 附件、相册、朗读 ----

    private var pickingFor: ChatDraft? = null
    fun beginPicking(draft: ChatDraft) { pickingFor = draft }

    fun finishVoice(spoken: String?) {
        val target = pickingFor ?: return
        pickingFor = null
        if (editors[target.owner] === target && !spoken.isNullOrBlank()) target.insert(spoken)
    }

    fun finishPicking(uris: List<Uri>) {
        val target = pickingFor ?: return
        pickingFor = null
        if (editors[target.owner] === target) addComposerAttachments(target, uris)
    }

    private fun addComposerAttachments(draft: ChatDraft, uris: List<Uri>) {
        if (draft.saving || uris.isEmpty()) return
        draft.imports++
        scope.launch {
            try {
                for (uri in uris) {
                    try {
                        val att = attachmentImporter.import(uri)
                        if (editors[draft.owner] === draft) draft.add(att)
                        else attachmentImporter.discard(att)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        draft.error = "有附件未能添加，请检查选中的文件后再发送。"
                    }
                }
            } finally {
                draft.imports--
            }
        }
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
            } catch (e: Exception) {
                messages.error("保存到相册失败：${e.message ?: "未知错误"}")
            }
        }
    }

    fun toggleSpeak(message: AgentMessage) {
        val state = currentState()
        val text = if (state != null) {
            DeliverResponseProtocol.readableText(message, ToolReceipts(state.messages))
        } else {
            message.content
        }
        speech.toggle(message, text)
    }

    // ---- 搜索跳转、草稿插入 ----

    suspend fun searchMessages(query: String): List<MessageSearchHit> = repo.searchMessages(query)

    fun openSearchHit(hit: MessageSearchHit) {
        readingPositions.openLatest = null
        switchTo(hit.conversationId)
        session.jumpToMessage.value = hit.messageId
    }

    fun consumeJumpTarget() {
        session.jumpToMessage.value = null
    }

    fun consumeDraftInsertion(target: ChatDraft) {
        val current = session.draftInsertion.value ?: return
        if (current.owner != target.owner || editors[current.owner] !== target || target.saving) return
        if (session.draftInsertion.compareAndSet(current, null)) target.insert(current.text)
    }

    private class ContextReading(
        val input: ContextInput,
        val estimate: Int? = null,
        val request: LlmChatRequest? = null,
        val ssh: SshEnvironmentConfig? = null,
    )

    private data class RuntimeSlice(
        val streamingMessage: AgentMessage?,
        val retry: ChatRetry?,
        val runningToolCall: ToolCall?,
        val pendingApproval: PendingApproval?,
        val owner: String?,
        val isCompacting: Boolean,
        val saving: Boolean,
    )

    private data class DataSlice(
        val settings: AppSettings,
        val selection: ChatSession.Selection,
        val profiles: List<ProviderProfile>,
        val messages: List<AgentMessage>,
        val runtime: RuntimeSlice,
    )

    private data class MetaSlice(
        val translatingId: String?,
        val errorBanner: String?,
        val draftInsertion: ChatSession.DraftInsertion?,
        val workspaceStatus: EnvironmentStatus,
        val media: Triple<String?, String?, ApprovalMode>,
    )
}
