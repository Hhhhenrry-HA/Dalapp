package com.henry.dalapp.feature.chat
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AgentRunEvent
import com.henry.dalapp.agent.AgentRunner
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
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class PendingApproval(
    val call: ToolCall,
    val tool: ToolDefinition,
    val deferred: CompletableDeferred<Boolean>,
)

data class MediaUiState(
    val composerAttachments: List<MessageAttachment> = emptyList(),
    val isImportingAttachment: Boolean = false,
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
    val isCompacting: Boolean = false,
    val translatingMessageId: String? = null,
    val errorBanner: String? = null,
    val activeSkillIds: Set<String> = emptySet(),
    val workspaceStatus: EnvironmentStatus,
    val draftInsertion: String? = null,
    val media: MediaUiState = MediaUiState(),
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
    generation: GenerationState,
    settingsState: SettingsState,
) : ViewModel() {

    private val settings = settingsState.settings
    private val activeConvId = session.activeConversationId
    private val isGenerating = generation.isGenerating

    private val composerAttachments = MutableStateFlow<List<MessageAttachment>>(emptyList())
    private val importingAttachment = MutableStateFlow(false)
    private val streamingMessage = MutableStateFlow<AgentMessage?>(null)
    private val runningTool = MutableStateFlow<ToolCall?>(null)
    private val pendingApproval = MutableStateFlow<PendingApproval?>(null)
    private val isCompacting = MutableStateFlow(false)
    private val translatingId = MutableStateFlow<String?>(null)

    private var activeGenerationJob: Job? = null

    private val messagesFlow = activeConvId.flatMapLatest { id ->
        if (id == null) flowOf(emptyList()) else repo.observeMessages(id)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val mediaFlow = combine(
        composerAttachments,
        importingAttachment,
        speechOutput.speakingId,
        session.jumpToMessage,
    ) { atts, importing, speaking, jump ->
        MediaUiState(atts, importing, speaking, jump)
    }

    private val runtimeFlow = combine(
        streamingMessage,
        runningTool,
        pendingApproval,
        isGenerating,
        isCompacting,
    ) { stream, tool, approval, generating, compacting ->
        RuntimeSlice(stream, tool, approval, generating, compacting)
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
        DataSlice(s, sel, profiles, msgs, rt)
    }.combine(metaFlow) { data, meta ->
        val rt = data.runtime
        val displayMsgs = if (rt.streamingMessage != null) data.messages + rt.streamingMessage else data.messages
        ChatUiState(
            settings = data.settings,
            currentConversation = data.selection.currentConversation,
            messages = data.messages,
            streamingMessage = rt.streamingMessage,
            runningToolCall = rt.runningToolCall,
            pendingApproval = rt.pendingApproval,
            providerProfiles = data.profiles,
            activePreset = data.selection.activePreset,
            activeReasoningLevel = data.selection.reasoningLevel,
            activeApprovalMode = data.selection.approvalMode,
            estimatedContextTokens = HistoryProjector.estimateContextTokens(displayMsgs, DalappPrompts.BASE_SYSTEM_PROMPT),
            isGenerating = rt.isGenerating,
            isCompacting = rt.isCompacting,
            translatingMessageId = meta.translatingId,
            errorBanner = meta.errorBanner,
            activeSkillIds = SkillActivationProjector.activeSkillIds(data.messages),
            workspaceStatus = meta.workspaceStatus,
            draftInsertion = meta.draftInsertion,
            media = meta.media,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ChatUiState(workspaceStatus = workspace.status))

    // ---- 对话 ----

    fun selectConversation(id: String) {
        if (isGenerating.value) stopGeneration()
        activeConvId.value = id
        viewModelScope.launch {
            repo.preferences.update { it.copy(lastConversationId = id) }
        }
    }

    fun startNewConversation() {
        if (isGenerating.value) stopGeneration()
        activeConvId.value = null
        messages.error.value = null
    }

    fun deleteConversation(id: String) {
        viewModelScope.launch {
            if (activeConvId.value == id) {
                stopGeneration()
                activeConvId.value = null
            }
            repo.deleteConversation(id)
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

    fun setReasoningLevel(level: ReasoningLevel) {
        viewModelScope.launch {
            val convId = activeConvId.value
            if (convId != null) {
                repo.updateConversation(convId) { it.copy(reasoningLevel = level) }
            }
            val activePreset = uiState.value.activePreset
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

    fun toggleApprovalMode() {
        viewModelScope.launch {
            val next = if (uiState.value.activeApprovalMode == ApprovalMode.ASK) ApprovalMode.AUTO else ApprovalMode.ASK
            val convId = activeConvId.value
            if (convId != null) {
                repo.updateConversation(convId) { it.copy(approvalMode = next) }
            } else {
                val preset = uiState.value.activePreset
                val created = repo.createConversation(
                    title = "新对话",
                    presetId = preset?.id,
                    reasoningLevel = preset?.reasoningLevel ?: ReasoningLevel.AUTO,
                    approvalMode = next,
                    workspacePath = workspace.status.rootPath,
                )
                activeConvId.value = created.id
            }
            messages.toast("已切换为${next.labelZh}")
        }
    }

    fun resolveApproval(approved: Boolean) {
        val pending = pendingApproval.value ?: return
        pendingApproval.value = null
        pending.deferred.complete(approved)
    }

    fun clearError() {
        messages.error.value = null
    }

    fun showToast(message: String) = messages.toast(message)

    // ---- 发送与运行 ----

    fun sendMessage(rawText: String) {
        val text = rawText.trim()
        val attachments = composerAttachments.value
        if ((text.isEmpty() && attachments.isEmpty()) || isGenerating.value || importingAttachment.value) return
        val preset = uiState.value.activePreset
        if (preset == null || preset.model.isBlank()) {
            messages.error("请先添加一个模型预设再发送消息。")
            return
        }

        messages.error.value = null
        composerAttachments.value = emptyList()
        viewModelScope.launch {
            val titleSeed = text.ifEmpty { attachments.first().name }
            val conv = ensureConversationForSend(titleSeed, preset)
            // 先可靠落盘用户消息，落盘成功再启动模型请求
            val userMsg = AgentMessage(role = MessageRole.USER, content = text, attachments = attachments)
            repo.appendMessage(conv.id, userMsg)
            launchRun(conv.id, preset, uiState.value.activeReasoningLevel, uiState.value.activeApprovalMode)
        }
    }

    fun editAndResend(messageId: String, newText: String) {
        val cleaned = newText.trim()
        val convId = activeConvId.value ?: return
        val preset = uiState.value.activePreset ?: return
        if (cleaned.isEmpty() || isGenerating.value) return
        viewModelScope.launch {
            val current = repo.getMessages(convId)
            val idx = current.indexOfFirst { it.id == messageId }
            if (idx < 0) return@launch
            val truncated = current.subList(0, idx) + current[idx].copy(content = cleaned, translation = null)
            repo.replaceMessages(convId, truncated)
            launchRun(convId, preset, uiState.value.activeReasoningLevel, uiState.value.activeApprovalMode)
        }
    }

    fun regenerateFrom(messageId: String) {
        val convId = activeConvId.value ?: return
        val preset = uiState.value.activePreset ?: return
        if (isGenerating.value) return
        viewModelScope.launch {
            val current = repo.getMessages(convId)
            val idx = current.indexOfFirst { it.id == messageId }
            if (idx < 0) return@launch
            val cutIdx = if (current[idx].role == MessageRole.USER) idx + 1 else idx
            val truncated = current.subList(0, cutIdx)
            if (truncated.none { it.role == MessageRole.USER }) return@launch
            repo.replaceMessages(convId, truncated)
            launchRun(convId, preset, uiState.value.activeReasoningLevel, uiState.value.activeApprovalMode)
        }
    }

    fun deleteMessage(messageId: String) {
        val convId = activeConvId.value ?: return
        if (isGenerating.value) return
        viewModelScope.launch {
            val filtered = repo.getMessages(convId).filterNot { it.id == messageId }
            repo.replaceMessages(convId, filtered)
        }
    }

    fun stopGeneration() {
        pendingApproval.value?.deferred?.complete(false)
        pendingApproval.value = null
        activeGenerationJob?.cancel()
        activeGenerationJob = null
        val partial = streamingMessage.value
        val convId = activeConvId.value
        streamingMessage.value = null
        runningTool.value = null
        isGenerating.value = false
        if (partial != null && convId != null && (partial.content.isNotBlank() || partial.thoughts.isNotEmpty())) {
            viewModelScope.launch {
                repo.appendMessage(
                    convId,
                    partial.copy(isStreaming = false, toolCalls = emptyList()),
                )
            }
        }
    }

    private suspend fun ensureConversationForSend(firstText: String, preset: ModelPreset): ConversationSummary {
        val currentId = activeConvId.value
        if (currentId != null) {
            val existing = repo.getConversation(currentId)
            if (existing != null) {
                if (existing.title == "新对话" && repo.getMessages(existing.id).isEmpty()) {
                    return repo.updateConversation(existing.id) {
                        it.copy(title = firstText.take(24).replace('\n', ' '))
                    } ?: existing
                }
                return existing
            }
        }
        val title = firstText.take(24).replace('\n', ' ').ifBlank { "新对话" }
        val created = repo.createConversation(
            title = title,
            presetId = preset.id,
            reasoningLevel = uiState.value.activeReasoningLevel,
            approvalMode = uiState.value.activeApprovalMode,
            workspacePath = workspace.status.rootPath,
        )
        activeConvId.value = created.id
        return created
    }

    private fun launchRun(
        conversationId: String,
        preset: ModelPreset,
        reasoningLevel: ReasoningLevel,
        approvalMode: ApprovalMode,
    ) {
        activeGenerationJob?.cancel()
        isGenerating.value = true
        streamingMessage.value = null
        runningTool.value = null

        activeGenerationJob = viewModelScope.launch {
            try {
                val history = repo.getMessages(conversationId)
                val currentSettings = settings.value
                val memorySummary = repo.memoryRepo.buildPromptSummary()
                val skillCatalogPrompt = SkillActivationProjector.buildCatalogPrompt(skillCatalog.skills.value)
                val env = environments.resolveActive()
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
                        pendingApproval.value = PendingApproval(call, tool, deferred)
                        return try {
                            deferred.await()
                        } finally {
                            if (pendingApproval.value?.deferred === deferred) {
                                pendingApproval.value = null
                            }
                        }
                    }
                }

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
                        if (activeConvId.value == conversationId) {
                            streamingMessage.value = draft
                        }
                    },
                    onEvent = { event ->
                        when (event) {
                            is AgentRunEvent.AssistantCommitted -> {
                                streamingMessage.value = null
                                repo.appendMessage(conversationId, event.message)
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
            } catch (_: CancellationException) {
                // stopGeneration 负责收尾
            } catch (e: Throwable) {
                repo.appendMessage(
                    conversationId,
                    AgentMessage(
                        role = MessageRole.NOTICE,
                        content = e.message ?: "请求失败",
                        isError = true,
                    ),
                )
            } finally {
                streamingMessage.value = null
                runningTool.value = null
                pendingApproval.value = null
                isGenerating.value = false
            }
        }
    }

    // ---- 消息工具 ----

    fun translateMessage(message: AgentMessage) {
        val preset = uiState.value.activePreset ?: run {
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
                        conversationId = activeConvId.value,
                        reasoningLevel = ReasoningLevel.OFF,
                    ),
                )
                repo.recordRequestLog(result.requestLog)
                repo.updateMessageTranslation(message.id, result.text.trim())
            } catch (e: Throwable) {
                messages.error("翻译失败：${e.message ?: "未知错误"}")
            } finally {
                translatingId.value = null
            }
        }
    }

    fun compactCurrentConversation() {
        val convId = activeConvId.value ?: return
        val preset = uiState.value.activePreset ?: run {
            messages.error("请先配置模型预设")
            return
        }
        if (isGenerating.value || isCompacting.value) return
        val currentMessages = uiState.value.messages
        if (HistoryProjector.projectForModel(currentMessages).size < 2) {
            messages.toast("当前对话内容还很少，暂无需压缩")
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
        }
    }

    // ---- 附件、相册、朗读 ----

    fun addComposerAttachment(uri: Uri) {
        importingAttachment.value = true
        viewModelScope.launch {
            try {
                val att = attachmentImporter.import(uri)
                composerAttachments.value = composerAttachments.value + att
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.error("添加附件失败：${e.message ?: "未知错误"}")
            } finally {
                importingAttachment.value = false
            }
        }
    }

    fun removeComposerAttachment(id: String) {
        val target = composerAttachments.value.firstOrNull { it.id == id } ?: return
        composerAttachments.value = composerAttachments.value.filterNot { it.id == id }
        viewModelScope.launch { attachmentImporter.discard(target) }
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

    fun consumeDraftInsertion(): String? {
        val current = session.draftInsertion.value
        session.draftInsertion.value = null
        return current
    }

    override fun onCleared() {
        super.onCleared()
        speechOutput.stop()
    }

    private data class RuntimeSlice(
        val streamingMessage: AgentMessage?,
        val runningToolCall: ToolCall?,
        val pendingApproval: PendingApproval?,
        val isGenerating: Boolean,
        val isCompacting: Boolean,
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
        val draftInsertion: String?,
        val workspaceStatus: EnvironmentStatus,
        val media: MediaUiState,
    )
}
