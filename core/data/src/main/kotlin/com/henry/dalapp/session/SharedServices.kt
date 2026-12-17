package com.henry.dalapp.session

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.McpHttpClient
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.McpToolDescriptor
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.LocalShellPort
import com.henry.dalapp.env.ShellExecutionPort
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.env.SshRemoteWorkspace
import com.henry.dalapp.env.WorkspacePort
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
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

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
    val isGenerating = MutableStateFlow(false)
    private val operation = AtomicReference<Any?>(null)

    fun tryAcquireChatOperation(): (() -> Unit)? = tryAcquire()

    fun tryAcquireBackupRestore(): (() -> Unit)? = tryAcquire()

    private fun tryAcquire(): (() -> Unit)? {
        val token = Any()
        if (!operation.compareAndSet(null, token)) return null
        return { operation.compareAndSet(token, null) }
    }
}

/** 应用设置的共享热流，避免每个 ViewModel 各自订阅 DataStore。 */
class SettingsState(repo: DalappRepository, scope: CoroutineScope) {
    val settings: StateFlow<AppSettings> =
        repo.preferences.settings.stateIn(scope, SharingStarted.Eagerly, AppSettings())
}

/** 本次 Agent 运行要用的工作区、Shell 和给模型看的环境说明。 */
data class ActiveEnvironment(
    val workspace: WorkspacePort,
    val shell: ShellExecutionPort,
    val description: String,
)

/** 当前执行环境（本机或某台 SSH），并缓存 SSH 连接。 */
class ExecutionEnvironments(
    repo: DalappRepository,
    settingsState: SettingsState,
    private val workspace: LocalDirectoryWorkspace,
    private val localShell: LocalShellPort,
    scope: CoroutineScope,
) {
    private val settings = settingsState.settings
    val sshEnvironments: StateFlow<List<SshEnvironmentConfig>> =
        repo.observeSshEnvironments().stateIn(scope, SharingStarted.Eagerly, emptyList())

    val activeSsh: StateFlow<SshEnvironmentConfig?> = combine(settings, sshEnvironments) { s, envs ->
        envs.firstOrNull { it.id == s.activeEnvironmentId }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    val activeStatus: StateFlow<EnvironmentStatus> = activeSsh.map { ssh ->
        ssh?.let {
            EnvironmentStatus(
                id = it.id,
                name = it.name,
                kind = EnvironmentKind.SSH_REMOTE,
                rootPath = it.remoteRootDir.ifBlank { "${it.username}@${it.host}:${it.port}" },
                ready = true,
            )
        } ?: workspace.status
    }.stateIn(scope, SharingStarted.Eagerly, workspace.status)

    private var cachedSsh: SshRemoteWorkspace? = null

    @Synchronized
    fun resolveActive(): ActiveEnvironment {
        val sshCfg = sshEnvironments.value.firstOrNull { it.id == settings.value.activeEnvironmentId }
        if (sshCfg != null) {
            val existing = cachedSsh
            val ssh = if (existing != null && existing.config == sshCfg) {
                existing
            } else {
                existing?.close()
                SshRemoteWorkspace(sshCfg).also { cachedSsh = it }
            }
            val desc = "当前远程 SSH 服务器：${sshCfg.name}（${sshCfg.username}@${sshCfg.host}:${sshCfg.port}，目录 ${sshCfg.remoteRootDir.ifBlank { "用户主目录" }}；可使用 shell/read/write/edit/list_dir/glob/grep 工具）"
            return ActiveEnvironment(ssh, ssh, desc)
        }
        cachedSsh?.close()
        cachedSsh = null
        val desc = "当前本机工作区：${workspace.status.name}（可使用 shell/read/write/edit/list_dir/glob/grep 工具安全操作本机工作目录）"
        return ActiveEnvironment(workspace, localShell, desc)
    }

    /** 某个 SSH 配置被修改或删除时，丢弃它的缓存连接。 */
    @Synchronized
    fun invalidate(configId: String) {
        if (cachedSsh?.config?.id == configId) {
            cachedSsh?.close()
            cachedSsh = null
        }
    }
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

    val tools: List<AgentTool> = listOf(
        repo.skillRepo.createReadSkillTool(),
        com.henry.dalapp.agent.SkillSaveTool(repo.skillRepo, ::save),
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
    scope: CoroutineScope,
) {
    private val settings = settingsState.settings
    val activeConversationId = MutableStateFlow<String?>(null)
    /** 从工作区等页面引用到聊天输入框的文字，聊天页取走后清空。 */
    data class DraftInsertion(val owner: String?, val text: String)
    val draftInsertion = MutableStateFlow<DraftInsertion?>(null)
    /** 全文搜索选中的消息，聊天页滚动到位后清空。 */
    val jumpToMessage = MutableStateFlow<String?>(null)

    val conversations: StateFlow<List<ConversationSummary>> =
        repo.observeConversations().stateIn(scope, SharingStarted.Eagerly, emptyList())
    val providerProfiles: StateFlow<List<ProviderProfile>> =
        repo.observeProviderProfiles().stateIn(scope, SharingStarted.Eagerly, emptyList())

    val selection: StateFlow<Selection> = combine(settings, conversations, activeConversationId, providerProfiles) { s, convs, id, profiles ->
        val presets = profiles.flatMap { it.toPresets() }
        val current = convs.firstOrNull { it.id == id }
        val preset = presets.firstOrNull { it.id == current?.presetId }
            ?: presets.firstOrNull { it.id == s.defaultPresetId }
            ?: presets.firstOrNull()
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

    init {
        // Read once. A settings change must never reopen an old chat over a new draft.
        scope.launch {
            val lastId = repo.preferences.settings.first().lastConversationId ?: return@launch
            if (repo.getConversation(lastId) != null && !selectedByUser) activeConversationId.value = lastId
        }
    }

    private var selectedByUser = false

    fun selectConversation(id: String?) {
        selectedByUser = true
        activeConversationId.value = id
    }

    /** 给当前对话（没有就只改默认）换模型。 */
    suspend fun selectPreset(preset: ModelPreset) {
        val convId = activeConversationId.value
        repo.preferences.update { it.copy(defaultPresetId = preset.id) }
        if (convId == null) return
        repo.updateConversation(convId) { it.copy(presetId = preset.id, reasoningLevel = preset.reasoningLevel) }
    }
}