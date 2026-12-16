package com.henry.dalapp.feature.chat
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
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
import com.henry.dalapp.agent.DirectLlmClient
import com.henry.dalapp.agent.HistoryProjector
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
import com.henry.dalapp.agent.WebToolsClient
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.createShellAgentTool
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.session.ActiveEnvironment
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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.delay
import com.henry.dalapp.media.AttachmentImporter
import com.henry.dalapp.media.GallerySaver
import com.henry.dalapp.media.SpeechOutput
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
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

data class PendingApproval(
    val call: ToolCall,
    val workspaceName: String,
    val deferred: CompletableDeferred<Boolean>,
)

data class MediaUiState(
    val draft: ChatDraft = ChatDraft(),
    val speakingMessageId: String? = null,
    /** 全文搜索选中的消息，聊天页滚动到位后清除。 */
    val jumpToMessageId: String? = null,
)

/** 聊天页的全部状态。 */
data class ChatUiState(
    val settings: AppSettings = AppSettings(),
    val currentConversation: ConversationSummary? = null,
    val messages: List<AgentMessage> = emptyList(),
    val streamingMessage: AgentMessage? = null,
    val runningToolCall: ToolCall? = null,
    val pendingApproval: PendingApproval? = null,
    val providerProfiles: List<ProviderProfile> = emptyList(),
    val activePreset: ModelPreset? = null,
    val activeReasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val activeApprovalMode: ApprovalMode = ApprovalMode.ASK,
    val estimatedContextTokens: Int = 0,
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
)

/** 聊天：发送、Agent 运行、审批、消息操作、附件、朗读、翻译、压缩、对话切换。 */
@OptIn(ExperimentalCoroutinesApi::class)
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class ChatViewModel(
    private val repo: DalappRepository,
    private val llmClient: DirectLlmClient,
    private val runner: AgentRunner,
    private val compactor: ContextCompactor,
    private val webTools: WebToolsClient,
    private val imageGen: ImageGenClient,
    private val attachmentImporter: AttachmentImporter,
    private val speechOutput: SpeechOutput,
    private val gallerySaver: GallerySaver,
    private val workspace: LocalDirectoryWorkspace,
    private val session: ChatSession,
    private val environments: ExecutionEnvironments,
    private val skillCatalog: SkillCatalog,
    private val mcp: McpToolbox,
    private val messages: UiMessages,
    private val generation: GenerationState,
    settingsState: SettingsState,
) : ViewModel() {

    private val settings = settingsState.settings
    private val activeConvId = session.activeConversationId
    private val isGenerating = generation.isGenerating

    val readingPositions = ChatReadingPositions { mark ->
        viewModelScope.launch {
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
        writers[owner] = viewModelScope.launch {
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
        viewModelScope.launch {
            try {
                val drafts = repo.loadDrafts()
                readingPositions.restore(repo.loadReadingMarks())
                for (draft in drafts) editors[draft.owner] = ChatDraft(draft.owner, draft, ::persistDraft)
                interrupted.value = repo.recoverInterruptedRuns("上次回复中断，无法确认服务端结果。请先核对已执行的操作，应用没有自动重发或批准请求。").firstOrNull()
                restored.value = true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { restored.value = false }
        }
    }
    private val deleting = mutableSetOf<String>()
    val removals = ChatRemovalQueue()
    private val runOwner = MutableStateFlow<String?>(null)
    private val saving = MutableStateFlow(false)
    private val newApprovalMode = MutableStateFlow(ApprovalMode.ASK)
    private val streamingMessage = MutableStateFlow<AgentMessage?>(null)
    private val runningTool = MutableStateFlow<ToolCall?>(null)
    private val pendingApproval = MutableStateFlow<PendingApproval?>(null)
    private val isCompacting = MutableStateFlow(false)
    private val translatingId = MutableStateFlow<String?>(null)

    private var activeGenerationJob: Job? = null

    init { restoreEditors() }

    private val messagesFlow = activeConvId.flatMapLatest { id ->
        if (id == null) flowOf(null to emptyList<AgentMessage>()) else repo.observeMessages(id).map { id to it }
    }

    private val mediaFlow = combine(speechOutput.speakingId, session.jumpToMessage, newApprovalMode) { speaking, jump, mode ->
        Triple(speaking, jump, mode)
    }

    private val runtimeFlow = combine(
        streamingMessage,
        runningTool,
        pendingApproval,
        runOwner,
        combine(isCompacting, saving) { compacting, saving -> compacting to saving },
    ) { stream, tool, approval, owner, flags ->
        RuntimeSlice(stream, tool, approval, owner, flags.first, flags.second)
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
        val displayMsgs = if (stream == null) data.messages else data.messages + stream
        ChatUiState(
            ready = true,
            settings = data.settings,
            currentConversation = data.selection.currentConversation,
            messages = data.messages,
            streamingMessage = stream,
            runningToolCall = rt.runningToolCall.takeIf { runningHere },
            pendingApproval = rt.pendingApproval.takeIf { runningHere },
            providerProfiles = data.profiles,
            activePreset = data.selection.activePreset,
            activeReasoningLevel = data.selection.reasoningLevel,
            activeApprovalMode = if (id == null) meta.media.third else data.selection.approvalMode,
            estimatedContextTokens = HistoryProjector.estimateContextTokens(displayMsgs, DalappPrompts.BASE_SYSTEM_PROMPT),
            isGenerating = runningHere,
            busyElsewhere = rt.owner.takeUnless { runningHere },
            interruptedElsewhere = recovered?.takeIf { it != id },
            waitingElsewhere = !runningHere && rt.pendingApproval != null,
            saving = rt.saving,
            isCompacting = rt.isCompacting,
            translatingMessageId = meta.translatingId,
            errorBanner = meta.errorBanner,
            activeSkillIds = SkillActivationProjector.activeSkillIds(data.messages),
            workspaceStatus = meta.workspaceStatus,
            draftInsertion = meta.draftInsertion?.takeIf { it.owner == id },
            media = MediaUiState(editor(id), meta.media.first, meta.media.second),
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ChatUiState(workspaceStatus = workspace.status))

    // ---- 对话 ----

    fun selectConversation(id: String) = switchTo(id)
    fun startNewConversation() = switchTo(null)

    private fun switchTo(id: String?) {
        if (activeConvId.value != id) {
            messages.error.value = null
            session.jumpToMessage.value = null
            speechOutput.stop()
        }
        if (id == interrupted.value) interrupted.value = null
        session.selectConversation(id)
        viewModelScope.launch {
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
        viewModelScope.launch {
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
        viewModelScope.launch {
            repo.updateConversation(id) { it.copy(pinned = !it.pinned) }
        }
    }

    fun renameConversation(id: String, newTitle: String) {
        val cleaned = newTitle.trim()
        if (cleaned.isEmpty()) return
        viewModelScope.launch {
            repo.updateConversation(id) { it.copy(title = cleaned) }
        }
    }

    fun selectPresetForCurrent(preset: ModelPreset) {
        viewModelScope.launch { session.selectPreset(preset) }
    }

    private fun currentState(): ChatUiState? = uiState.value.takeIf { it.currentConversation?.id == activeConvId.value }

    fun setReasoningLevel(level: ReasoningLevel) {
        val state = currentState() ?: return
        val convId = state.currentConversation?.id
        viewModelScope.launch {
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
        val state = currentState() ?: return
        val id = state.currentConversation?.id
        val next = if (state.activeApprovalMode == ApprovalMode.ASK) ApprovalMode.AUTO else ApprovalMode.ASK
        changingApproval = true
        viewModelScope.launch {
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
        submit(draft, sendingDraft = true) { state, preset ->
            val seed = text.ifEmpty { attachments.first().name }
            val id = repo.saveQuestion(
                draft.owner, AgentMessage(role = MessageRole.USER, content = text, attachments = attachments),
                seed.take(24).replace('\n', ' '), preset.id, state.activeReasoningLevel,
                state.activeApprovalMode, state.workspaceStatus.rootPath,
            )
            draft.saved()
            if (draft.owner == null) newApprovalMode.value = ApprovalMode.ASK
            id
        }
    }

    fun branchFrom(questionId: String, newText: String?) {
        val id = activeConvId.value ?: return
        if (newText != null && newText.isBlank()) return
        submit(editor(id)) { state, _ ->
            val title = state.currentConversation?.title.orEmpty().removePrefix("分支 · ")
            repo.branchConversation(id, questionId, newText?.trim(), "分支 · $title")
        }
    }

    private fun submit(draft: ChatDraft, sendingDraft: Boolean = false, persist: suspend (ChatUiState, ModelPreset) -> String) {
        if (saving.value || isGenerating.value || isCompacting.value) return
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
        val release = generation.tryAcquireChatOperation() ?: run {
            draft.error = "正在恢复备份，请完成后再发送。"
            return
        }
        if (sendingDraft) removals.commitAttachments(draft)
        saving.value = true
        draft.saving = true
        draft.error = null
        messages.error.value = null
        val submission = viewModelScope.launch {
            try {
                writers[draft.owner]?.join()
                val env = environments.resolveActive()
                if (env.workspace.status.id != state.workspaceStatus.id) {
                    draft.error = "工作区已切换，请确认当前工作区后再发送。"
                    return@launch
                }
                // A revocation may have finished writing before the projection reached Compose.
                val mode = if (draft.owner == null) newApprovalMode.value
                    else checkNotNull(repo.getConversation(draft.owner)).approvalMode
                if (mode != state.activeApprovalMode) {
                    draft.error = "审批设置已更改，请核对后再发送。"
                    return@launch
                }
                val id = persist(state, preset)
                if (activeConvId.value == draft.owner && id != draft.owner) switchTo(id)
                launchRun(id, preset, state.activeReasoningLevel, mode, env)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                draft.error = "消息未保存，请检查存储空间后重试。"
            } finally {
                draft.saving = false
                saving.value = false
            }
        }
        submission.invokeOnCompletion {
            val running = activeGenerationJob
            if (running == null) release() else running.invokeOnCompletion { release() }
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
        viewModelScope.launch {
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
        if (runOwner.value != null && runOwner.value == activeConvId.value) activeGenerationJob?.cancel()
    }

    private fun launchRun(
        conversationId: String,
        preset: ModelPreset,
        reasoningLevel: ReasoningLevel,
        approvalMode: ApprovalMode,
        env: ActiveEnvironment,
    ) {
        runOwner.value = conversationId
        isGenerating.value = true
        streamingMessage.value = null
        runningTool.value = null

        activeGenerationJob = viewModelScope.launch {
            try {
                val history = repo.getMessages(conversationId)
                val currentSettings = settings.value
                val memorySummary = repo.memoryRepo.buildPromptSummary()
                val skillCatalogPrompt = SkillActivationProjector.buildCatalogPrompt(skillCatalog.skills.value)
                val isFirstRun = session.conversations.value.size <= 1 && history.size <= 1
                val systemPrompt = DalappPrompts.buildSystemPrompt(
                    personaPrompt = currentSettings.personaPrompt,
                    memoryContext = memorySummary,
                    workspaceSummary = env.description,
                    skillCatalog = skillCatalogPrompt,
                    isFirstRun = isFirstRun,
                )

                val conversationImages = history
                    .flatMap { it.attachments }
                    .filter { it.kind == AttachmentKind.IMAGE }
                    .toMutableList()
                val capabilityTools = buildList {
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
                val toolRegistry = ToolRegistry(
                    env.workspace.createTools() +
                        listOf(createShellAgentTool(env.shell), repo.skillRepo.createReadSkillTool()) +
                        repo.memoryRepo.createTools() +
                        capabilityTools +
                        mcp.agentTools(),
                )
                val approver = object : ApprovalRequester {
                    override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean {
                        val deferred = CompletableDeferred<Boolean>()
                        pendingApproval.value = PendingApproval(call, env.workspace.status.name, deferred)
                        return try {
                            deferred.await()
                        } finally {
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
                    runner.run(
                    preset = preset,
                    systemPrompt = systemPrompt,
                    initialHistory = history,
                    toolRegistry = toolRegistry,
                    approvalMode = approvalMode,
                    approvalRequester = approver,
                    conversationId = conversationId,
                    reasoningLevel = reasoningLevel,
                    onStreamDraft = { draft ->
                        streamingMessage.value = draft
                    },
                    onEvent = { event ->
                        when (event) {
                            is AgentRunEvent.AssistantCommitted -> {
                                // Keep the same keyed row visible until Room delivers the committed reply.
                                withContext(NonCancellable) {
                                    repo.commitReply(conversationId, event.message)
                                    streamingMessage.value = event.message
                                }
                                if (uiState.value.currentConversation?.id == conversationId) {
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
                                repo.appendMessage(conversationId, event.message)
                                conversationImages.addAll(event.message.attachments.filter { it.kind == AttachmentKind.IMAGE })
                            }

                            is AgentRunEvent.RequestLogged -> {
                                repo.recordRequestLog(event.log)
                            }
                        }
                    },
                    )
                    repo.finishRun(conversationId)
                } finally {
                    checkpoints.cancel()
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    try {
                        repo.finishRun(conversationId, streamingMessage.value,
                            AgentMessage(role = MessageRole.NOTICE, content = "回复已停止，已执行的操作不会撤销。"))
                    } catch (storageError: Exception) {
                        editor(conversationId).error = "已停止生成，部分回复未能保存。"
                    }
                }
                throw e
            } catch (e: Exception) {
                try {
                    repo.finishRun(conversationId, streamingMessage.value, AgentMessage(
                        role = MessageRole.NOTICE, content = replyFailure(e), isError = true,
                    ))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (storageError: Exception) {
                    editor(conversationId).error = "未能保存回复，请检查存储空间。提问已保留。"
                }
            } finally {
                streamingMessage.value = null
                runningTool.value = null
                pendingApproval.value = null
                runOwner.value = null
                isGenerating.value = false
            }
        }
    }

    private fun replyFailure(error: Exception): String {
        val code = (error as? ProviderRequestException)?.requestLog?.statusCode
        return when {
            error is InterruptedReply && error.state == CompletionState.TRUNCATED ->
                "回复达到长度上限，已保留收到的部分。你可以请模型从这里继续。"
            code == 401 || code == 403 -> "模型服务未授权访问，请检查密钥和模型权限（$code）。"
            code == 429 -> "模型服务请求过多，请稍后再试或检查用量限制（429）。"
            code != null && code >= 400 -> "模型服务返回错误（$code），请核对模型、服务地址或稍后再试。"
            error is java.net.UnknownHostException || error is java.net.ConnectException ->
                "无法连接模型服务，请检查网络和服务地址。"
            else -> "无法确认服务端是否已完成请求。请先核对回复和已执行的操作，应用没有自动重发。"
        }
    }

    // ---- 消息工具 ----

    fun translateMessage(message: AgentMessage) {
        val state = currentState() ?: return
        val owner = state.currentConversation?.id ?: return
        if (state.messages.none { it.id == message.id }) return
        val preset = state.activePreset ?: run {
            messages.error("请先配置模型预设")
            return
        }
        if (translatingId.value != null || message.content.isBlank()) return
        translatingId.value = message.id
        viewModelScope.launch {
            try {
                val targetLang = if (message.content.any { it in '\u4E00'..'\u9FFF' }) "自然流畅的英文" else "自然流畅的简体中文"
                val result = llmClient.streamChat(
                    LlmChatRequest(
                        preset = preset,
                        systemPrompt = "你是一个精准翻译助手，只输出翻译后的正文，不要附加解释。",
                        messages = listOf(
                            AgentMessage(
                                role = MessageRole.USER,
                                content = "请将下面内容翻译成${targetLang}：\n\n${message.content}",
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

    fun compactCurrentConversation() {
        val state = currentState() ?: return
        val convId = state.currentConversation?.id ?: return
        val preset = state.activePreset ?: run {
            messages.error("请先配置模型预设")
            return
        }
        if (isGenerating.value || isCompacting.value || saving.value) return
        val currentMessages = state.messages
        if (HistoryProjector.projectForModel(currentMessages).size < 2) {
            messages.toast("当前对话内容还很少，暂无需压缩")
            return
        }
        val release = generation.tryAcquireChatOperation() ?: run {
            messages.toast("正在恢复备份，请完成后再压缩。")
            return
        }
        isCompacting.value = true
        viewModelScope.launch {
            try {
                val result = compactor.summarize(preset, currentMessages, convId)
                repo.recordRequestLog(result.requestLog)
                val summary = result.text.trim()
                if (summary.isNotEmpty()) {
                    repo.appendMessage(
                        convId,
                        AgentMessage(
                            role = MessageRole.CHECKPOINT,
                            content = summary,
                            modelName = preset.model,
                            usage = result.usage,
                        ),
                    )
                    messages.toast("已创建上下文压缩检查点")
                }
            } catch (e: Throwable) {
                messages.error("上下文压缩失败：${e.message ?: "未知错误"}")
            } finally {
                isCompacting.value = false
            }
        }.invokeOnCompletion { release() }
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
        viewModelScope.launch {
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
        viewModelScope.launch {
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
        if (speechOutput.speakingId.value == message.id) {
            speechOutput.stop()
            return
        }
        if (!speechOutput.speak(message.id, message.content, settings.value.ttsSpeechRate)) {
            messages.error("系统没有可用的语音朗读引擎，请在系统设置中安装或启用文字转语音。")
        }
    }

    // ---- 搜索跳转、草稿插入 ----

    suspend fun searchMessages(query: String): List<MessageSearchHit> = repo.searchMessages(query)

    fun openSearchHit(hit: MessageSearchHit) {
        selectConversation(hit.conversationId)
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

    override fun onCleared() {
        super.onCleared()
        speechOutput.stop()
    }

    private data class RuntimeSlice(
        val streamingMessage: AgentMessage?,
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
