package com.henry.dalapp.session

import kotlinx.coroutines.flow.filterNotNull
import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.McpHttpClient
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.McpToolDescriptor
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.env.LocalShellPort
import com.henry.dalapp.env.WorkspaceEndpoint
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.ConversationSummary
import com.henry.dalapp.storage.DalappRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn

/*
 * 跨功能共享、活在整个进程里的状态。
 * 各功能的 ViewModel 只通过这些类互相影响，彼此不直接依赖。
 * 都是普通类，由 app 的依赖图按单例提供。
 */

/** 全局提示：Toast 和聊天页顶部的错误横幅。 */
class UiMessages {
    val toast = MutableStateFlow<String?>(null)
    val error = MutableStateFlow<String?>(null)

    fun toast(message: String) { toast.value = message }
    fun error(message: String) { error.value = message }
}

/** Shared reservation for chat writes/runs and backup restore, including their setup phases. */
class GenerationState {
    private val owners = mutableMapOf<String, Any>()
    private var exclusive: Any? = null
    private val released = MutableStateFlow(0L)

    /** Both admission and release can run on a WorkManager thread. Late cleanup must not
     * free a newer operation, even if an owner has already started its next turn. */
    @Synchronized fun tryAcquireChatOperation(owner: String): (() -> Unit)? {
        if (exclusive != null || owner in owners) return null
        val token = Any()
        owners[owner] = token
        return { synchronized(this) {
            if (owners[owner] === token) {
                owners.remove(owner)
                released.value++
            }
        } }
    }

    @Synchronized fun isBusy(owner: String): Boolean = owner in owners

    /** Wait for the existing chat/restore gate, without polling or admitting parallel writes. */
    suspend fun acquireChatOperationWhenFree(owner: String): () -> Unit {
        while (true) {
            val observed = released.value
            tryAcquireChatOperation(owner)?.let { return it }
            released.first { it != observed }
        }
    }

    @Synchronized fun tryAcquireBackupRestore(): (() -> Unit)? {
        if (exclusive != null || owners.isNotEmpty()) return null
        val token = Any()
        exclusive = token
        return { synchronized(this) {
            if (exclusive === token) {
                exclusive = null
                released.value++
            }
        } }
    }
}

/** 应用设置的共享热流，避免每个 ViewModel 各自订阅 DataStore。 */
class SettingsState(repo: DalappRepository, scope: CoroutineScope) {
    val settings: StateFlow<AppSettings> =
        repo.preferences.settings.stateIn(scope, SharingStarted.Eagerly, AppSettings())
}

/** Assistant turns and manual device pages never share a connection or a selection. */
class ExecutionEnvironments(
    private val repo: DalappRepository,
    scope: CoroutineScope,
) {
    val sshEnvironments: StateFlow<List<SshEnvironmentConfig>> =
        repo.observeSshEnvironments().stateIn(scope, SharingStarted.Eagerly, emptyList())

    fun phone(assistantId: String): WorkspaceEndpoint {
        val workspace = repo.workspaceFor(assistantId)
        return WorkspaceEndpoint(workspace, LocalShellPort(java.io.File(workspace.status.rootPath), workspace.status.name))
    }

    fun forTurn(assistantId: String) =
        AssistantWorkspaces(repo, repo.workspaceFor(assistantId), assistantId, null, sshEnvironments.value)

    // A background turn is admitted against storage, not an asynchronously updated UI projection.
    suspend fun forStoredTurn(assistantId: String, targetId: String? = null) =
        AssistantWorkspaces(repo, repo.workspaceFor(assistantId), assistantId, targetId, repo.observeSshEnvironments().first())
}

/** 技能目录（文件系统里的 SKILL.md）。 */
class SkillCatalog(private val repo: DalappRepository) {
    private val _skills = MutableStateFlow(repo.skillRepo.listSkills())
    val skills: StateFlow<List<SkillDocument>> = _skills.asStateFlow()

    fun refresh() {
        _skills.value = repo.skillRepo.listSkills()
    }

    suspend fun save(original: SkillDocument?, skill: SkillDocument): SkillDocument = repo.editSkills {
        saveSkill(original, skill).also { refresh() }
    }

    suspend fun delete(original: SkillDocument) = repo.editSkills {
        deleteSkill(original)
        refresh()
    }

    val tools = com.henry.dalapp.env.AssistantSkillTools(
        read = repo.skillRepo::readSkill,
        write = com.henry.dalapp.agent.SkillSaveTool(repo.skillRepo, ::save),
    )
}

/** MCP 服务配置和已发现的工具；聊天运行时把启用服务的工具交给模型。 */
class McpToolbox(
    repo: DalappRepository,
    private val client: McpHttpClient,
    scope: CoroutineScope,
) {
    val servers: StateFlow<List<McpServerConfig>> =
        repo.observeMcpServers().stateIn(scope, SharingStarted.Eagerly, emptyList())
    private val _discovered = MutableStateFlow<Map<String, List<McpToolDescriptor>>>(emptyMap())
    val discovered: StateFlow<Map<String, List<McpToolDescriptor>>> = _discovered.asStateFlow()

    suspend fun discover(server: McpServerConfig): Result<List<McpToolDescriptor>> =
        runCatching { client.discoverTools(server) }
            .onSuccess { list -> _discovered.value = _discovered.value + (server.id to list) }

    /** 编辑中的配置试连：只返回结果，不写入已发现工具，避免未保存的配置进入聊天。 */
    suspend fun probe(server: McpServerConfig): Result<List<McpToolDescriptor>> =
        try {
            Result.success(client.discoverTools(server))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    fun forget(serverId: String) {
        _discovered.value = _discovered.value - serverId
    }

    fun agentTools(): List<AgentTool> {
        val enabledById = servers.value.filter { it.enabled }.associateBy { it.id }
        return _discovered.value.flatMap { (serverId, descriptors) ->
            val cfg = enabledById[serverId] ?: return@flatMap emptyList()
            descriptors.map { client.toAgentTool(cfg, it) }
        }
    }
}

/** 当前在聊的对话、对话列表、供应商与当前模型。侧栏、聊天、模型预设、设置页共用。 */
class ChatSession(
    private val repo: DalappRepository,
    settingsState: SettingsState,
    private val generation: GenerationState,
    scope: CoroutineScope,
) {
    private val settings = settingsState.settings
    val activeConversationId = MutableStateFlow<String?>(null)
    /** 从工作区等页面引用到聊天输入框的文字，聊天页取走后清空。 */
    data class DraftInsertion(val owner: String, val text: String)
    val draftInsertion = MutableStateFlow<DraftInsertion?>(null)

    fun prepareDraftInsertion(text: String, owner: String? = currentAssistant()?.id): Boolean {
        if (owner == null || conversations.value.none { it.isAssistant && it.id == owner }) return false
        draftInsertion.value = DraftInsertion(owner, text)
        return true
    }
    /** 全文搜索选中的消息，聊天页滚动到位后清空。 */
    val jumpToMessage = MutableStateFlow<String?>(null)

    // A first real empty result must be distinguishable from the startup placeholder.
    val conversationRoster: StateFlow<List<ConversationSummary>?> =
        repo.observeConversations().stateIn(scope, SharingStarted.Eagerly, null)
    val conversations: StateFlow<List<ConversationSummary>> =
        conversationRoster.filterNotNull().stateIn(scope, SharingStarted.Eagerly, emptyList())
    val providerProfiles: StateFlow<List<ProviderProfile>> =
        repo.observeProviderProfiles().stateIn(scope, SharingStarted.Eagerly, emptyList())

    val selection: StateFlow<Selection> = combine(settings, conversations, activeConversationId, providerProfiles) { s, convs, id, profiles ->
        val presets = profiles.flatMap { it.toPresets() }
        val current = convs.firstOrNull { it.id == id }
        val preset = current.resolvePreset(presets, s.defaultPresetId)
        Selection(
            currentConversation = current,
            presets = presets,
            activePreset = preset,
            reasoningLevel = current?.reasoningLevel ?: preset?.reasoningLevel ?: ReasoningLevel.AUTO,
            approvalMode = current?.approvalMode ?: ApprovalMode.ASK,
        )
    }.stateIn(scope, SharingStarted.Eagerly, Selection())

    data class Selection(
        val currentConversation: ConversationSummary? = null,
        val presets: List<ModelPreset> = emptyList(),
        val activePreset: ModelPreset? = null,
        val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
        val approvalMode: ApprovalMode = ApprovalMode.ASK,
    )

    /** Complete profile and private-memory hydration before exposing an assistant to editors. */
    suspend fun restoreSelection() {
        val firstAssistant = repo.ensureAssistant()
        val last = repo.preferences.settings.first().lastConversationId?.let { repo.getConversation(it) }
        if (!selectedByUser) activeConversationId.value = last?.takeIf { it.isAssistant }?.id ?: firstAssistant
    }

    private var selectedByUser = false

    fun selectConversation(id: String) {
        selectedByUser = true
        activeConversationId.value = id
    }

    /** Both the model settings screen and the composer reserve the captured assistant before writing. */
    suspend fun selectPreset(preset: ModelPreset, owner: String? = currentAssistant()?.id) {
        val release = checkNotNull(generation.tryAcquireChatOperation(owner ?: "default-preset"))
        try {
            if (owner != null) {
                checkNotNull(repo.updateConversation(owner) {
                    check(it.isAssistant)
                    it.copy(presetId = preset.id, reasoningLevel = preset.reasoningLevel)
                })
            }
            repo.preferences.update { it.copy(defaultPresetId = preset.id) }
        } finally { release() }
    }
}