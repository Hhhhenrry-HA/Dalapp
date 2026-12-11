package com.henry.dalapp.ui

import androidx.lifecycle.ViewModel
import android.content.ContentResolver
import android.net.Uri
import com.henry.dalapp.agent.ImageGenClient
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.WebToolsClient
import com.henry.dalapp.storage.MessageSearchHit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.DalappApplication
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AgentRunEvent
import com.henry.dalapp.agent.AgentRunner
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ApprovalRequester
import com.henry.dalapp.agent.ContextCompactor
import com.henry.dalapp.agent.DalappPrompts
import com.henry.dalapp.agent.DirectLlmClient
import com.henry.dalapp.agent.HistoryProjector
import com.henry.dalapp.agent.LlmChatRequest
import com.henry.dalapp.agent.McpHttpClient
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.McpToolDescriptor
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.RequestLogEntry
import com.henry.dalapp.agent.SkillActivationProjector
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolRegistry
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.InteractiveTerminalSession
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.LocalShellPort
import com.henry.dalapp.env.ShellExecutionPort
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.env.SshRemoteWorkspace
import com.henry.dalapp.env.WorkspacePort
import com.henry.dalapp.env.createShellAgentTool
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.ConversationSummary
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.MemoryDocEntity
import com.henry.dalapp.storage.RestoreIncompleteException
import com.henry.dalapp.storage.UsageOverview
import com.henry.dalapp.update.UpdateChecker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class DalappDestination {
    CHAT,
    PRESETS,
    MEMORY_PERSONA,
    SKILLS,
    MCP,
    WORKSPACE,
    ENVIRONMENTS,
    TERMINAL,
    DIAGNOSTICS,
    SETTINGS,
    SEARCH,
    CAPABILITIES,
    BACKUP,
}

data class PendingApproval(
    val call: ToolCall,
    val tool: ToolDefinition,
    val deferred: CompletableDeferred<Boolean>,
)

data class TerminalUiState(
    val sessionLabel: String = "",
    val outputText: String = "",
    val isConnected: Boolean = false,
    val isConnecting: Boolean = false,
)

data class ChatUiState(
    val destination: DalappDestination = DalappDestination.CHAT,
    val settings: AppSettings = AppSettings(),
    val conversations: List<ConversationSummary> = emptyList(),
    val currentConversation: ConversationSummary? = null,
    val messages: List<AgentMessage> = emptyList(),
    val streamingMessage: AgentMessage? = null,
    val runningToolCall: ToolCall? = null,
    val pendingApproval: PendingApproval? = null,
    val providerProfiles: List<ProviderProfile> = emptyList(),
    val presets: List<ModelPreset> = emptyList(),
    val activePreset: ModelPreset? = null,
    val activeReasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val activeApprovalMode: ApprovalMode = ApprovalMode.ASK,
    val estimatedContextTokens: Int = 0,
    val isGenerating: Boolean = false,
    val isCompacting: Boolean = false,
    val translatingMessageId: String? = null,
    val errorBanner: String? = null,
    val toastMessage: String? = null,
    val requestLogs: List<RequestLogEntry> = emptyList(),
    val usageOverview: UsageOverview = UsageOverview(0, 0, 0, 0, 0),
    val memories: List<MemoryDocEntity> = emptyList(),
    val skills: List<SkillDocument> = emptyList(),
    val activeSkillIds: Set<String> = emptySet(),
    val mcpServers: List<McpServerConfig> = emptyList(),
    val mcpDiscoveredTools: Map<String, List<McpToolDescriptor>> = emptyMap(),
    val sshEnvironments: List<SshEnvironmentConfig> = emptyList(),
    val activeSshEnvironment: SshEnvironmentConfig? = null,
    val workspaceStatus: EnvironmentStatus,
    val terminal: TerminalUiState = TerminalUiState(),
    val draftInsertion: String? = null,
    val media: MediaUiState = MediaUiState(),
)

data class MediaUiState(
    val composerAttachments: List<MessageAttachment> = emptyList(),
    val isImportingAttachment: Boolean = false,
    val speakingMessageId: String? = null,
    /** 全文搜索选中的消息，聊天页滚动到位后清除。 */
    val jumpToMessageId: String? = null,
    val backupBusy: Boolean = false,
)

@OptIn(ExperimentalCoroutinesApi::class)
class DalappViewModel(
    private val repo: DalappRepository,
    private val llmClient: DirectLlmClient,
    private val runner: AgentRunner,
    private val compactor: ContextCompactor,
    private val mcpClient: McpHttpClient,
    private val webTools: WebToolsClient,
    private val imageGen: ImageGenClient,
    private val attachmentImporter: AttachmentImporter,
    private val speechOutput: SpeechOutput,
    private val gallerySaver: GallerySaver,
    private val contentResolver: ContentResolver,
    private val workspace: LocalDirectoryWorkspace,
    private val localShell: LocalShellPort,
) : ViewModel() {

    val updateChecker: UpdateChecker = UpdateChecker(viewModelScope)

    private val composerAttachmentsFlow = MutableStateFlow<List<MessageAttachment>>(emptyList())
    private val importingAttachmentFlow = MutableStateFlow(false)
    private val jumpToMessageFlow = MutableStateFlow<String?>(null)
    private val backupBusyFlow = MutableStateFlow(false)
    private val mediaSliceFlow = combine(
        composerAttachmentsFlow,
        importingAttachmentFlow,
        speechOutput.speakingId,
        jumpToMessageFlow,
        backupBusyFlow,
    ) { atts, importing, speaking, jump, backup ->
        MediaUiState(atts, importing, speaking, jump, backup)
    }

    private val destinationFlow = MutableStateFlow(DalappDestination.CHAT)
    private val activeConvIdFlow = MutableStateFlow<String?>(null)
    private val streamingMessageFlow = MutableStateFlow<AgentMessage?>(null)
    private val runningToolFlow = MutableStateFlow<ToolCall?>(null)
    private val pendingApprovalFlow = MutableStateFlow<PendingApproval?>(null)
    private val isGeneratingFlow = MutableStateFlow(false)
    private val isCompactingFlow = MutableStateFlow(false)
    private val translatingIdFlow = MutableStateFlow<String?>(null)
    private val errorBannerFlow = MutableStateFlow<String?>(null)
    private val toastMessageFlow = MutableStateFlow<String?>(null)
    private val draftInsertionFlow = MutableStateFlow<String?>(null)
    private val skillsFlow = MutableStateFlow<List<SkillDocument>>(emptyList())
    private val mcpDiscoveredToolsFlow = MutableStateFlow<Map<String, List<McpToolDescriptor>>>(emptyMap())
    private val terminalStateFlow = MutableStateFlow(TerminalUiState())

    private var activeGenerationJob: Job? = null
    private var terminalCollectJob: Job? = null
    private var activeTerminalSession: InteractiveTerminalSession? = null
    private var cachedSshWorkspace: SshRemoteWorkspace? = null

    private val settingsFlow = repo.preferences.settings.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        AppSettings(),
    )
    private val mcpServersFlow = repo.observeMcpServers().stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        emptyList(),
    )
    private val sshEnvironmentsFlow = repo.observeSshEnvironments().stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        emptyList(),
    )
    private val conversationsFlow = repo.observeConversations().stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        emptyList(),
    )
    private val providerProfilesFlow = repo.observeProviderProfiles().stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        emptyList(),
    )
    private val logsFlow = repo.observeRequestLogs().stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        emptyList(),
    )
    private val usageFlow = repo.observeUsageOverview().stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        UsageOverview(0, 0, 0, 0, 0),
    )
    private val memoriesFlow = repo.observeMemories().stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        emptyList(),
    )
    private val memorySearchQueryFlow = MutableStateFlow("")

    private val messagesFlow = activeConvIdFlow.flatMapLatest { id ->
        if (id == null) flowOf(emptyList()) else repo.observeMessages(id)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val runtimeSliceFlow = combine(
        streamingMessageFlow,
        runningToolFlow,
        pendingApprovalFlow,
        isGeneratingFlow,
        isCompactingFlow,
    ) { stream, tool, approval, generating, compacting ->
        RuntimeSlice(stream, tool, approval, generating, compacting)
    }

    private val metaSliceFlow = combine(
        destinationFlow,
        translatingIdFlow,
        errorBannerFlow,
        toastMessageFlow,
        logsFlow,
    ) { dest, translating, err, toast, logs ->
        MetaSlice(dest, translating, err, toast, logs)
    }

    private val capabilitySliceFlow = combine(
        skillsFlow,
        mcpServersFlow,
        mcpDiscoveredToolsFlow,
        sshEnvironmentsFlow,
        terminalStateFlow,
    ) { skills, mcpServers, mcpTools, sshEnvs, terminal ->
        CapabilitySlice(skills, mcpServers, mcpTools, sshEnvs, terminal)
    }

    val uiState: StateFlow<ChatUiState> = combine(
        settingsFlow,
        conversationsFlow,
        activeConvIdFlow,
        messagesFlow,
        providerProfilesFlow,
    ) { settings, convs, activeId, msgs, profiles ->
        val presets = profiles.flatMap { it.toPresets() }
        val currentConv = convs.firstOrNull { it.id == activeId }
        val activePreset = presets.firstOrNull { it.id == currentConv?.presetId }
            ?: presets.firstOrNull { it.id == settings.defaultPresetId }
            ?: presets.firstOrNull()
        val reasoning = currentConv?.reasoningLevel ?: activePreset?.reasoningLevel ?: ReasoningLevel.AUTO
        val approval = currentConv?.approvalMode ?: ApprovalMode.ASK
        DataSlice(settings, convs, currentConv, msgs, profiles, presets, activePreset, reasoning, approval)
    }.combine(runtimeSliceFlow) { data, rt ->
        Pair(data, rt)
    }.combine(metaSliceFlow) { (data, rt), meta ->
        Triple(data, rt, meta)
    }.combine(usageFlow) { (data, rt, meta), usage ->
        Triple(Triple(data, rt, meta), usage, Unit)
    }.combine(memoriesFlow) { (triple, usage, _), memories ->
        Triple(triple, usage, memories)
    }.combine(capabilitySliceFlow) { (triple, usage, memories), cap ->
        Pair(Triple(triple, usage, memories), cap)
    }.combine(draftInsertionFlow) { (bundle, cap), draftInsert ->
        Triple(bundle, cap, draftInsert)
    }.combine(mediaSliceFlow) { (bundle, cap, draftInsert), media ->
        val (triple, usage, memories) = bundle
        val (data, rt, meta) = triple
        val displayMsgs = if (rt.streamingMessage != null) data.messages + rt.streamingMessage else data.messages
        val estTokens = HistoryProjector.estimateContextTokens(displayMsgs, DalappPrompts.BASE_SYSTEM_PROMPT)
        val activeSsh = cap.sshEnvironments.firstOrNull { it.id == data.settings.activeEnvironmentId }
        val activeStatus = activeSsh?.let { ssh ->
            EnvironmentStatus(
                id = ssh.id,
                name = ssh.name,
                kind = com.henry.dalapp.env.EnvironmentKind.SSH_REMOTE,
                rootPath = ssh.remoteRootDir.ifBlank { "${ssh.username}@${ssh.host}:${ssh.port}" },
                ready = true,
            )
        } ?: workspace.status
        val activeSkills = SkillActivationProjector.activeSkillIds(data.messages)
        ChatUiState(
            destination = meta.destination,
            settings = data.settings,
            conversations = data.conversations,
            currentConversation = data.currentConversation,
            messages = data.messages,
            streamingMessage = rt.streamingMessage,
            runningToolCall = rt.runningToolCall,
            pendingApproval = rt.pendingApproval,
            providerProfiles = data.providerProfiles,
            presets = data.presets,
            activePreset = data.activePreset,
            activeReasoningLevel = data.reasoning,
            activeApprovalMode = data.approval,
            estimatedContextTokens = estTokens,
            isGenerating = rt.isGenerating,
            isCompacting = rt.isCompacting,
            translatingMessageId = meta.translatingId,
            errorBanner = meta.errorBanner,
            toastMessage = meta.toastMessage,
            requestLogs = meta.logs,
            usageOverview = usage,
            memories = memories,
            skills = cap.skills,
            activeSkillIds = activeSkills,
            mcpServers = cap.mcpServers,
            mcpDiscoveredTools = cap.mcpTools,
            sshEnvironments = cap.sshEnvironments,
            activeSshEnvironment = activeSsh,
            workspaceStatus = activeStatus,
            terminal = cap.terminal,
            draftInsertion = draftInsert,
            media = media,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        ChatUiState(workspaceStatus = workspace.status),
    )

    init {
        viewModelScope.launch {
            settingsFlow.collect { settings ->
                val lastId = settings.lastConversationId
                if (activeConvIdFlow.value == null && lastId != null) {
                    val exists = repo.getConversation(lastId)
                    if (exists != null) {
                        activeConvIdFlow.value = exists.id
                    }
                }
            }
        }
        refreshMemories()
        refreshSkills()
        updateChecker.checkForUpdate(silent = true)
    }

    fun navigate(destination: DalappDestination) {
        destinationFlow.value = destination
        if (destination == DalappDestination.MEMORY_PERSONA) {
            refreshMemories()
        }
    }

    fun clearError() {
        errorBannerFlow.value = null
    }

    fun clearToast() {
        toastMessageFlow.value = null
    }

    fun selectConversation(id: String) {
        if (isGeneratingFlow.value) stopGeneration()
        activeConvIdFlow.value = id
        destinationFlow.value = DalappDestination.CHAT
        viewModelScope.launch {
            repo.preferences.update { it.copy(lastConversationId = id) }
        }
    }

    fun startNewConversation() {
        if (isGeneratingFlow.value) stopGeneration()
        activeConvIdFlow.value = null
        destinationFlow.value = DalappDestination.CHAT
        errorBannerFlow.value = null
    }

    fun deleteConversation(id: String) {
        viewModelScope.launch {
            if (activeConvIdFlow.value == id) {
                stopGeneration()
                activeConvIdFlow.value = null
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
        viewModelScope.launch {
            repo.preferences.update { it.copy(defaultPresetId = preset.id) }
            val convId = activeConvIdFlow.value
            if (convId != null) {
                repo.updateConversation(convId) {
                    it.copy(presetId = preset.id, reasoningLevel = preset.reasoningLevel)
                }
            }
        }
    }

    fun setReasoningLevel(level: ReasoningLevel) {
        viewModelScope.launch {
            val convId = activeConvIdFlow.value
            if (convId != null) {
                repo.updateConversation(convId) { it.copy(reasoningLevel = level) }
            }
            val activePreset = uiState.value.activePreset
            if (activePreset != null) {
                val owner = providerProfilesFlow.value.firstOrNull { p -> p.models.any { it.id == activePreset.id } }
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
            val convId = activeConvIdFlow.value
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
                activeConvIdFlow.value = created.id
            }
            toastMessageFlow.value = "已切换为${next.labelZh}"
        }
    }

    fun resolveApproval(approved: Boolean) {
        val pending = pendingApprovalFlow.value ?: return
        pendingApprovalFlow.value = null
        pending.deferred.complete(approved)
    }

    fun sendMessage(rawText: String) {
        val text = rawText.trim()
        val attachments = composerAttachmentsFlow.value
        if ((text.isEmpty() && attachments.isEmpty()) || isGeneratingFlow.value || importingAttachmentFlow.value) return
        val preset = uiState.value.activePreset
        if (preset == null || preset.model.isBlank()) {
            errorBannerFlow.value = "请先添加一个模型预设再发送消息。"
            return
        }

        errorBannerFlow.value = null
        composerAttachmentsFlow.value = emptyList()
        viewModelScope.launch {
            val titleSeed = text.ifEmpty { attachments.first().name }
            val conv = ensureConversationForSend(titleSeed, preset)
            // 先可靠落盘用户消息，落盘成功再启动模型请求
            val userMsg = AgentMessage(role = MessageRole.USER, content = text, attachments = attachments)
            repo.appendMessage(conv.id, userMsg)
            launchRun(conv.id, preset, uiState.value.activeReasoningLevel, uiState.value.activeApprovalMode)
        }
    }

    fun addComposerAttachment(uri: Uri) {
        importingAttachmentFlow.value = true
        viewModelScope.launch {
            try {
                val att = attachmentImporter.import(uri)
                composerAttachmentsFlow.value = composerAttachmentsFlow.value + att
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorBannerFlow.value = "添加附件失败：${e.message ?: "未知错误"}"
            } finally {
                importingAttachmentFlow.value = false
            }
        }
    }

    fun removeComposerAttachment(id: String) {
        val target = composerAttachmentsFlow.value.firstOrNull { it.id == id } ?: return
        composerAttachmentsFlow.value = composerAttachmentsFlow.value.filterNot { it.id == id }
        viewModelScope.launch { attachmentImporter.discard(target) }
    }

    fun saveImageToGallery(attachment: MessageAttachment) {
        viewModelScope.launch {
            try {
                gallerySaver.save(attachment)
                toastMessageFlow.value = "已保存到相册"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorBannerFlow.value = "保存到相册失败：${e.message ?: "未知错误"}"
            }
        }
    }

    fun toggleSpeak(message: AgentMessage) {
        if (speechOutput.speakingId.value == message.id) {
            speechOutput.stop()
            return
        }
        if (!speechOutput.speak(message.id, message.content, settingsFlow.value.ttsSpeechRate)) {
            errorBannerFlow.value = "系统没有可用的语音朗读引擎，请在系统设置中安装或启用文字转语音。"
        }
    }

    suspend fun searchMessages(query: String): List<MessageSearchHit> = repo.searchMessages(query)

    fun openSearchHit(hit: MessageSearchHit) {
        selectConversation(hit.conversationId)
        jumpToMessageFlow.value = hit.messageId
    }

    fun consumeJumpTarget() {
        jumpToMessageFlow.value = null
    }

    fun showToast(message: String) {
        toastMessageFlow.value = message
    }

    fun exportBackup(uri: Uri, includeSecrets: Boolean) {
        if (backupBusyFlow.value) return
        backupBusyFlow.value = true
        viewModelScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) {
                    val out = contentResolver.openOutputStream(uri, "wt") ?: throw IllegalStateException("无法写入所选位置")
                    out.use { repo.backupManager.export(it, includeSecrets) }
                }
                toastMessageFlow.value = "备份完成：${summary.conversations} 个对话、${summary.attachments} 个附件"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorBannerFlow.value = "备份失败：${e.message ?: "未知错误"}"
            } finally {
                backupBusyFlow.value = false
            }
        }
    }

    fun importBackup(uri: Uri) {
        if (backupBusyFlow.value || isGeneratingFlow.value) return
        backupBusyFlow.value = true
        viewModelScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) {
                    val input = contentResolver.openInputStream(uri) ?: throw IllegalStateException("无法读取所选文件")
                    input.use { repo.backupManager.import(it) }
                }
                refreshSkills()
                refreshMemories()
                val secretNote = if (summary.includeSecrets) "" else "（备份不含密钥，已有密钥保持不变）"
                toastMessageFlow.value = "已恢复 ${summary.conversations} 个对话$secretNote"
            } catch (e: CancellationException) {
                throw e
            } catch (e: RestoreIncompleteException) {
                errorBannerFlow.value = "恢复中断且未能完全撤回，部分附件、记忆、技能或设置可能已被备份内容替换：${e.message ?: "未知错误"}"
            } catch (e: Exception) {
                errorBannerFlow.value = "恢复失败，现有数据未改动：${e.message ?: "未知错误"}"
            } finally {
                backupBusyFlow.value = false
            }
        }
    }

    fun editAndResend(messageId: String, newText: String) {
        val cleaned = newText.trim()
        val convId = activeConvIdFlow.value ?: return
        val preset = uiState.value.activePreset ?: return
        if (cleaned.isEmpty() || isGeneratingFlow.value) return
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
        val convId = activeConvIdFlow.value ?: return
        val preset = uiState.value.activePreset ?: return
        if (isGeneratingFlow.value) return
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
        val convId = activeConvIdFlow.value ?: return
        if (isGeneratingFlow.value) return
        viewModelScope.launch {
            val filtered = repo.getMessages(convId).filterNot { it.id == messageId }
            repo.replaceMessages(convId, filtered)
        }
    }

    fun translateMessage(message: AgentMessage) {
        val preset = uiState.value.activePreset ?: run {
            errorBannerFlow.value = "请先配置模型预设"
            return
        }
        if (translatingIdFlow.value != null || message.content.isBlank()) return
        translatingIdFlow.value = message.id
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
                        conversationId = activeConvIdFlow.value,
                        reasoningLevel = ReasoningLevel.OFF,
                    ),
                )
                repo.recordRequestLog(result.requestLog)
                repo.updateMessageTranslation(message.id, result.text.trim())
            } catch (e: Throwable) {
                errorBannerFlow.value = "翻译失败：${e.message ?: "未知错误"}"
            } finally {
                translatingIdFlow.value = null
            }
        }
    }

    fun compactCurrentConversation() {
        val convId = activeConvIdFlow.value ?: return
        val preset = uiState.value.activePreset ?: run {
            errorBannerFlow.value = "请先配置模型预设"
            return
        }
        if (isGeneratingFlow.value || isCompactingFlow.value) return
        val currentMessages = uiState.value.messages
        if (HistoryProjector.projectForModel(currentMessages).size < 2) {
            toastMessageFlow.value = "当前对话内容还很少，暂无需压缩"
            return
        }
        isCompactingFlow.value = true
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
                    toastMessageFlow.value = "已创建上下文压缩检查点"
                }
            } catch (e: Throwable) {
                errorBannerFlow.value = "上下文压缩失败：${e.message ?: "未知错误"}"
            } finally {
                isCompactingFlow.value = false
            }
        }
    }

    fun stopGeneration() {
        pendingApprovalFlow.value?.deferred?.complete(false)
        pendingApprovalFlow.value = null
        activeGenerationJob?.cancel()
        activeGenerationJob = null
        val partial = streamingMessageFlow.value
        val convId = activeConvIdFlow.value
        streamingMessageFlow.value = null
        runningToolFlow.value = null
        isGeneratingFlow.value = false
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
        val currentId = activeConvIdFlow.value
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
        activeConvIdFlow.value = created.id
        return created
    }

    private fun launchRun(
        conversationId: String,
        preset: ModelPreset,
        reasoningLevel: ReasoningLevel,
        approvalMode: ApprovalMode,
    ) {
        activeGenerationJob?.cancel()
        isGeneratingFlow.value = true
        streamingMessageFlow.value = null
        runningToolFlow.value = null

        activeGenerationJob = viewModelScope.launch {
            try {
                val history = repo.getMessages(conversationId)
                val settings = settingsFlow.value
                val memorySummary = repo.memoryRepo.buildPromptSummary()
                val skillCatalog = SkillActivationProjector.buildCatalogPrompt(skillsFlow.value)
                val (activeWorkspacePort, activeShellPort, envDesc) = resolveActiveExecutionEnvironment()
                val isFirstRun = conversationsFlow.value.size <= 1 && history.size <= 1
                val systemPrompt = DalappPrompts.buildSystemPrompt(
                    personaPrompt = settings.personaPrompt,
                    memoryContext = memorySummary,
                    workspaceSummary = envDesc,
                    skillCatalog = skillCatalog,
                    isFirstRun = isFirstRun,
                )

                val conversationImages = history
                    .flatMap { it.attachments }
                    .filter { it.kind == AttachmentKind.IMAGE }
                    .toMutableList()
                val mcpTools = buildMcpAgentTools()
                val capabilityTools = buildList {
                    addAll(webTools.createTools { settingsFlow.value.webSearch })
                    if (settings.imageGen.provider != ImageGenProvider.NONE) {
                        add(
                            imageGen.createTool(
                                configProvider = { settingsFlow.value.imageGen },
                                conversationImagesProvider = { conversationImages.toList() },
                            ),
                        )
                    }
                }
                val toolRegistry = ToolRegistry(
                    activeWorkspacePort.createTools() +
                        listOf(createShellAgentTool(activeShellPort), repo.skillRepo.createReadSkillTool()) +
                        repo.memoryRepo.createTools() +
                        capabilityTools +
                        mcpTools,
                )
                val approver = object : ApprovalRequester {
                    override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean {
                        val deferred = CompletableDeferred<Boolean>()
                        pendingApprovalFlow.value = PendingApproval(call, tool, deferred)
                        return try {
                            deferred.await()
                        } finally {
                            if (pendingApprovalFlow.value?.deferred === deferred) {
                                pendingApprovalFlow.value = null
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
                        if (activeConvIdFlow.value == conversationId) {
                            streamingMessageFlow.value = draft
                        }
                    },
                    onEvent = { event ->
                        when (event) {
                            is AgentRunEvent.AssistantCommitted -> {
                                streamingMessageFlow.value = null
                                repo.appendMessage(conversationId, event.message)
                            }

                            is AgentRunEvent.ToolStarted -> {
                                runningToolFlow.value = event.call
                            }

                            is AgentRunEvent.ToolFinished -> {
                                runningToolFlow.value = null
                                repo.appendMessage(conversationId, event.message)
                                conversationImages.addAll(event.message.attachments.filter { it.kind == AttachmentKind.IMAGE })
                                if (event.message.toolName?.startsWith("memory_") == true) {
                                    refreshMemories()
                                }
                            }

                            is AgentRunEvent.RequestLogged -> {
                                repo.recordRequestLog(event.log)
                            }
                        }
                    },
                )
            } catch (_: CancellationException) {
                // Handled by stopGeneration
            } catch (e: Throwable) {
                val msg = e.message ?: "请求失败"
                repo.appendMessage(
                    conversationId,
                    AgentMessage(
                        role = MessageRole.NOTICE,
                        content = msg,
                        isError = true,
                    ),
                )
            } finally {
                streamingMessageFlow.value = null
                runningToolFlow.value = null
                pendingApprovalFlow.value = null
                isGeneratingFlow.value = false
            }
        }
    }

    // ---- Provider Profiles & Models ----

    fun saveProviderProfile(profile: ProviderProfile, preferredDefaultModelId: String? = null) {
        viewModelScope.launch {
            repo.saveProviderProfile(profile)
            val fallbackId = preferredDefaultModelId ?: profile.models.firstOrNull()?.id
            if (fallbackId != null && (preferredDefaultModelId != null || settingsFlow.value.defaultPresetId == null)) {
                repo.preferences.update { it.copy(defaultPresetId = fallbackId) }
            }
            toastMessageFlow.value = "已保存供应商「${profile.effectiveName()}」"
        }
    }

    fun deleteProviderProfile(profileId: String) {
        viewModelScope.launch {
            repo.deleteProviderProfile(profileId)
            toastMessageFlow.value = "已删除供应商预设"
        }
    }

    suspend fun fetchModelsForProfile(profile: ProviderProfile): Result<List<String>> = runCatching {
        val probe = ModelPreset(
            name = profile.effectiveName(),
            provider = profile.provider,
            baseUrl = profile.baseUrl.trim().ifBlank { profile.provider.defaultBaseUrl },
            apiKey = profile.apiKey.trim(),
            modelListAuth = profile.modelListAuth,
        )
        llmClient.fetchModels(probe)
    }

    // ---- Memory & Persona ----

    fun savePersona(assistantName: String, personaPrompt: String) {
        viewModelScope.launch {
            repo.preferences.update {
                it.copy(
                    assistantName = assistantName.trim().ifBlank { "Dalapp" },
                    personaPrompt = personaPrompt.trim(),
                )
            }
            toastMessageFlow.value = "已更新身份与人设"
        }
    }

    suspend fun searchMemories(query: String): List<MemoryDocEntity> =
        if (query.isBlank()) memoriesFlow.value else repo.memoryRepo.search(query)

    fun refreshMemories(query: String = "") {
        memorySearchQueryFlow.value = query
    }

    fun saveMemoryDoc(path: String, content: String) {
        if (path.isBlank()) return
        viewModelScope.launch {
            repo.memoryRepo.writeMemory(path, content)
            refreshMemories()
            toastMessageFlow.value = "已保存记忆文件"
        }
    }

    fun deleteMemoryDoc(path: String) {
        viewModelScope.launch {
            repo.memoryRepo.deleteMemory(path)
            refreshMemories()
            toastMessageFlow.value = "已删除记忆文件"
        }
    }

    // ---- Workspace ----

    fun insertDraftSnippet(snippet: String) {
        draftInsertionFlow.value = snippet
        destinationFlow.value = DalappDestination.CHAT
    }

    fun consumeDraftInsertion(): String? {
        val current = draftInsertionFlow.value
        draftInsertionFlow.value = null
        return current
    }

    fun listWorkspaceEntries(relativeDir: String = ""): List<java.io.File> {
        val root = java.io.File(workspace.status.rootPath).canonicalFile
        if (!root.exists()) root.mkdirs()
        val target = resolveWorkspaceFile(relativeDir) ?: root
        if (!target.exists() || !target.isDirectory) return emptyList()
        return target.listFiles().orEmpty()
            .sortedWith(compareBy<java.io.File> { !it.isDirectory }.thenBy { it.name.lowercase() })
    }

    fun searchWorkspaceFiles(query: String): List<java.io.File> {
        val root = java.io.File(workspace.status.rootPath).canonicalFile
        if (!root.exists()) root.mkdirs()
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return root.walkTopDown()
            .filter { it.isFile }
            .filter { f ->
                val rel = root.toPath().relativize(f.canonicalFile.toPath()).toString().replace('\\', '/')
                rel.contains(q, ignoreCase = true)
            }
            .take(100)
            .toList()
    }

    fun readWorkspaceFile(relativePath: String): String {
        val file = resolveWorkspaceFile(relativePath) ?: return ""
        return if (file.exists() && file.isFile) runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("") else ""
    }

    fun saveWorkspaceFile(relativePath: String, content: String): Boolean {
        val cleaned = relativePath.trim().removePrefix("/").removePrefix("\\")
        if (cleaned.isEmpty()) return false
        val file = resolveWorkspaceFile(cleaned) ?: return false
        file.parentFile?.mkdirs()
        file.writeText(content, Charsets.UTF_8)
        toastMessageFlow.value = "已保存 $cleaned"
        return true
    }

    fun createWorkspaceDirectory(relativePath: String): Boolean {
        val cleaned = relativePath.trim().removePrefix("/").removePrefix("\\")
        if (cleaned.isEmpty()) return false
        val dir = resolveWorkspaceFile(cleaned) ?: return false
        val ok = dir.mkdirs() || dir.isDirectory
        if (ok) toastMessageFlow.value = "已创建目录 $cleaned"
        return ok
    }

    fun renameWorkspaceEntry(oldRelativePath: String, newRelativePath: String): Boolean {
        val src = resolveWorkspaceFile(oldRelativePath) ?: return false
        val dst = resolveWorkspaceFile(newRelativePath) ?: return false
        if (!src.exists() || dst.exists()) return false
        dst.parentFile?.mkdirs()
        val ok = src.renameTo(dst)
        if (ok) toastMessageFlow.value = "已重命名为 ${newRelativePath.trim()}"
        return ok
    }

    fun deleteWorkspaceEntry(relativePath: String): Boolean {
        val target = resolveWorkspaceFile(relativePath) ?: return false
        val root = java.io.File(workspace.status.rootPath).canonicalFile
        if (target == root || !target.exists()) return false
        val ok = target.deleteRecursively()
        if (ok) toastMessageFlow.value = "已删除 $relativePath"
        return ok
    }

    private fun resolveWorkspaceFile(relativePath: String): java.io.File? {
        val root = java.io.File(workspace.status.rootPath).canonicalFile
        val cleaned = relativePath.trim().removePrefix("/").removePrefix("\\")
        val target = if (cleaned.isEmpty() || cleaned == ".") root else java.io.File(root, cleaned)
        val canonical = target.canonicalFile
        val within = canonical.path == root.path || canonical.path.startsWith(root.path + java.io.File.separator)
        return if (within) canonical else null
    }

    // ---- Skills ----

    fun refreshSkills() {
        skillsFlow.value = repo.skillRepo.listSkills()
    }

    fun saveSkill(skill: SkillDocument) {
        viewModelScope.launch {
            runCatching { repo.skillRepo.saveSkill(skill) }
                .onSuccess {
                    skillsFlow.value = repo.skillRepo.listSkills()
                    toastMessageFlow.value = "已保存技能「${it.name}」"
                }
                .onFailure { errorBannerFlow.value = "保存技能失败：${it.message}" }
        }
    }

    fun toggleSkillEnabled(skill: SkillDocument, enabled: Boolean) {
        saveSkill(skill.copy(enabled = enabled))
    }

    fun deleteSkill(id: String) {
        viewModelScope.launch {
            repo.skillRepo.deleteSkill(id)
            skillsFlow.value = repo.skillRepo.listSkills()
            toastMessageFlow.value = "已删除技能 $id"
        }
    }

    // ---- MCP Servers ----

    fun saveMcpServer(server: McpServerConfig) {
        viewModelScope.launch {
            repo.saveMcpServer(server)
            toastMessageFlow.value = "已保存 MCP 服务「${server.name}」"
            if (server.enabled) {
                refreshMcpServerTools(server)
            }
        }
    }

    fun deleteMcpServer(id: String) {
        viewModelScope.launch {
            repo.deleteMcpServer(id)
            mcpDiscoveredToolsFlow.value = mcpDiscoveredToolsFlow.value - id
            toastMessageFlow.value = "已删除 MCP 服务"
        }
    }

    fun refreshMcpServerTools(server: McpServerConfig, onResult: ((Result<List<McpToolDescriptor>>) -> Unit)? = null) {
        viewModelScope.launch {
            val res = runCatching { mcpClient.discoverTools(server) }
            res.onSuccess { list ->
                mcpDiscoveredToolsFlow.value = mcpDiscoveredToolsFlow.value + (server.id to list)
                toastMessageFlow.value = "「${server.name}」发现 ${list.size} 个工具"
            }.onFailure { err ->
                errorBannerFlow.value = "MCP 连接失败（${server.name}）：${err.message ?: "未知错误"}"
            }
            onResult?.invoke(res)
        }
    }

    private fun buildMcpAgentTools(): List<com.henry.dalapp.agent.AgentTool> {
        val enabledById = mcpServersFlow.value.filter { it.enabled }.associateBy { it.id }
        val result = mutableListOf<com.henry.dalapp.agent.AgentTool>()
        for ((serverId, descriptors) in mcpDiscoveredToolsFlow.value) {
            val cfg = enabledById[serverId] ?: continue
            for (desc in descriptors) {
                result.add(mcpClient.toAgentTool(cfg, desc))
            }
        }
        return result
    }

    // ---- Execution Environments & Interactive Terminal ----

    private fun resolveActiveExecutionEnvironment(): Triple<WorkspacePort, ShellExecutionPort, String> {
        val activeId = settingsFlow.value.activeEnvironmentId
        val sshCfg = sshEnvironmentsFlow.value.firstOrNull { it.id == activeId }
        if (sshCfg != null) {
            val existing = cachedSshWorkspace
            val sshWorkspace = if (existing != null && existing.config == sshCfg) {
                existing
            } else {
                existing?.close()
                SshRemoteWorkspace(sshCfg).also { cachedSshWorkspace = it }
            }
            val desc = "当前远程 SSH 服务器：${sshCfg.name}（${sshCfg.username}@${sshCfg.host}:${sshCfg.port}，目录 ${sshCfg.remoteRootDir.ifBlank { "用户主目录" }}；可使用 shell/read/write/edit/list_dir/glob/grep 工具）"
            return Triple(sshWorkspace, sshWorkspace, desc)
        }
        cachedSshWorkspace?.close()
        cachedSshWorkspace = null
        val desc = "当前本机工作区：${workspace.status.name}（可使用 shell/read/write/edit/list_dir/glob/grep 工具安全操作本机工作目录）"
        return Triple(workspace, localShell, desc)
    }

    fun selectActiveEnvironment(environmentId: String?) {
        viewModelScope.launch {
            repo.preferences.update { it.copy(activeEnvironmentId = environmentId) }
            closeTerminalSession()
            val label = if (environmentId == null) {
                workspace.status.name
            } else {
                sshEnvironmentsFlow.value.firstOrNull { it.id == environmentId }?.name ?: "SSH 环境"
            }
            toastMessageFlow.value = "已切换执行环境为：$label"
        }
    }

    fun saveSshEnvironment(config: SshEnvironmentConfig) {
        viewModelScope.launch {
            repo.saveSshEnvironment(config)
            if (cachedSshWorkspace?.config?.id == config.id) {
                cachedSshWorkspace?.close()
                cachedSshWorkspace = null
            }
            toastMessageFlow.value = "已保存 SSH 环境「${config.name}」"
        }
    }

    fun deleteSshEnvironment(id: String) {
        viewModelScope.launch {
            if (settingsFlow.value.activeEnvironmentId == id) {
                repo.preferences.update { it.copy(activeEnvironmentId = null) }
            }
            if (cachedSshWorkspace?.config?.id == id) {
                cachedSshWorkspace?.close()
                cachedSshWorkspace = null
            }
            repo.deleteSshEnvironment(id)
            toastMessageFlow.value = "已删除 SSH 环境"
        }
    }

    fun testSshConnection(config: SshEnvironmentConfig, onResult: (Result<String>) -> Unit) {
        viewModelScope.launch {
            val res = runCatching {
                SshRemoteWorkspace(config).use { temp -> temp.testConnection() }
            }
            onResult(res)
        }
    }

    fun openTerminalSession() {
        viewModelScope.launch {
            closeTerminalSession()
            val (_, shellPort, _) = resolveActiveExecutionEnvironment()
            val envName = uiState.value.workspaceStatus.name
            terminalStateFlow.value = TerminalUiState(
                sessionLabel = envName,
                outputText = "正在连接到 $envName …\n",
                isConnected = false,
                isConnecting = true,
            )
            runCatching { shellPort.openInteractiveTerminal() }
                .onSuccess { session ->
                    activeTerminalSession = session
                    terminalStateFlow.value = TerminalUiState(
                        sessionLabel = session.label,
                        outputText = "",
                        isConnected = true,
                        isConnecting = false,
                    )
                    terminalCollectJob = viewModelScope.launch {
                        session.output.collect { chunk ->
                            val current = terminalStateFlow.value.outputText
                            val next = (current + chunk).let { combined ->
                                if (combined.length > 60_000) combined.takeLast(50_000) else combined
                            }
                            terminalStateFlow.value = terminalStateFlow.value.copy(
                                outputText = next,
                                isConnected = session.isConnected,
                            )
                        }
                    }
                }
                .onFailure { err ->
                    terminalStateFlow.value = TerminalUiState(
                        sessionLabel = envName,
                        outputText = "终端连接失败：${err.message ?: "未知错误"}\n",
                        isConnected = false,
                        isConnecting = false,
                    )
                }
        }
    }

    fun sendTerminalCommand(command: String) {
        val session = activeTerminalSession ?: return
        viewModelScope.launch {
            runCatching { session.writeLine(command) }
                .onFailure { err ->
                    terminalStateFlow.value = terminalStateFlow.value.copy(
                        outputText = terminalStateFlow.value.outputText + "\n[发送失败: ${err.message}]\n",
                        isConnected = session.isConnected,
                    )
                }
        }
    }

    fun sendTerminalRaw(raw: String) {
        val session = activeTerminalSession ?: return
        viewModelScope.launch {
            runCatching { session.writeRaw(raw) }
        }
    }

    fun clearTerminalOutput() {
        terminalStateFlow.value = terminalStateFlow.value.copy(outputText = "")
    }

    fun closeTerminalSession() {
        terminalCollectJob?.cancel()
        terminalCollectJob = null
        runCatching { activeTerminalSession?.close() }
        activeTerminalSession = null
        terminalStateFlow.value = terminalStateFlow.value.copy(isConnected = false, isConnecting = false)
    }

    override fun onCleared() {
        super.onCleared()
        closeTerminalSession()
        speechOutput.stop()
        runCatching { cachedSshWorkspace?.close() }
        cachedSshWorkspace = null
    }

    // ---- Diagnostics & Settings ----

    fun clearRequestLogs() {
        viewModelScope.launch {
            repo.clearRequestLogs()
            toastMessageFlow.value = "已清空请求日志"
        }
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            repo.preferences.update(transform)
        }
    }

    private data class DataSlice(
        val settings: AppSettings,
        val conversations: List<ConversationSummary>,
        val currentConversation: ConversationSummary?,
        val messages: List<AgentMessage>,
        val providerProfiles: List<ProviderProfile>,
        val presets: List<ModelPreset>,
        val activePreset: ModelPreset?,
        val reasoning: ReasoningLevel,
        val approval: ApprovalMode,
    )

    private data class RuntimeSlice(
        val streamingMessage: AgentMessage?,
        val runningToolCall: ToolCall?,
        val pendingApproval: PendingApproval?,
        val isGenerating: Boolean,
        val isCompacting: Boolean,
    )

    private data class MetaSlice(
        val destination: DalappDestination,
        val translatingId: String?,
        val errorBanner: String?,
        val toastMessage: String?,
        val logs: List<RequestLogEntry>,
    )

    private data class CapabilitySlice(
        val skills: List<SkillDocument>,
        val mcpServers: List<McpServerConfig>,
        val mcpTools: Map<String, List<McpToolDescriptor>>,
        val sshEnvironments: List<SshEnvironmentConfig>,
        val terminal: TerminalUiState,
    )

    class Factory(private val app: DalappApplication) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return DalappViewModel(
                repo = app.repository,
                llmClient = app.llmClient,
                runner = app.agentRunner,
                compactor = app.compactor,
                mcpClient = app.mcpClient,
                webTools = app.webTools,
                imageGen = app.imageGen,
                attachmentImporter = app.attachmentImporter,
                speechOutput = app.speechOutput,
                gallerySaver = app.gallerySaver,
                contentResolver = app.contentResolver,
                workspace = app.workspace,
                localShell = app.localShell,
            ) as T
        }
    }
}
