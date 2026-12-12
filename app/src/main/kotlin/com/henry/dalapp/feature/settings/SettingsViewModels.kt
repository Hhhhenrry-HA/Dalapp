package com.henry.dalapp.feature.settings

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.agent.DirectLlmClient
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.McpToolDescriptor
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.RequestLogEntry
import com.henry.dalapp.agent.SkillActivationProjector
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.session.GenerationState
import com.henry.dalapp.session.McpToolbox
import com.henry.dalapp.session.SettingsState
import com.henry.dalapp.session.SkillCatalog
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.MemoryDocEntity
import com.henry.dalapp.storage.RestoreIncompleteException
import com.henry.dalapp.storage.UsageOverview
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * 设置类页面的 ViewModel：每个页面一个，只拿自己需要的依赖。
 */

/** 外观与交互、联网搜索与生图：都是改 AppSettings。 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class AppSettingsViewModel(
    private val repo: DalappRepository,
    settingsState: SettingsState,
) : ViewModel() {
    val settings: StateFlow<AppSettings> = settingsState.settings

    fun update(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch { repo.preferences.update(transform) }
    }
}

/** 供应商与模型。 */
data class ProvidersUiState(
    val profiles: List<ProviderProfile> = emptyList(),
    val activePresetId: String? = null,
)

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class ProvidersViewModel(
    private val repo: DalappRepository,
    private val llmClient: DirectLlmClient,
    private val session: ChatSession,
    private val settingsState: SettingsState,
    private val messages: UiMessages,
) : ViewModel() {
    val uiState: StateFlow<ProvidersUiState> = combine(session.providerProfiles, session.selection) { profiles, sel ->
        ProvidersUiState(profiles, sel.activePreset?.id)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ProvidersUiState())

    fun selectPreset(preset: ModelPreset) {
        viewModelScope.launch { session.selectPreset(preset) }
    }

    fun saveProfile(profile: ProviderProfile, preferredDefaultModelId: String? = null) {
        viewModelScope.launch {
            repo.saveProviderProfile(profile)
            val fallbackId = preferredDefaultModelId ?: profile.models.firstOrNull()?.id
            if (fallbackId != null && (preferredDefaultModelId != null || settingsState.settings.value.defaultPresetId == null)) {
                repo.preferences.update { it.copy(defaultPresetId = fallbackId) }
            }
            messages.toast("已保存供应商「${profile.effectiveName()}」")
        }
    }

    fun deleteProfile(profileId: String) {
        viewModelScope.launch {
            repo.deleteProviderProfile(profileId)
            messages.toast("已删除供应商预设")
        }
    }

    suspend fun fetchModels(profile: ProviderProfile): Result<List<String>> = runCatching {
        val probe = ModelPreset(
            name = profile.effectiveName(),
            provider = profile.provider,
            baseUrl = profile.baseUrl.trim().ifBlank { profile.provider.defaultBaseUrl },
            apiKey = profile.apiKey.trim(),
            modelListAuth = profile.modelListAuth,
        )
        llmClient.fetchModels(probe)
    }
}

/** 记忆与人设。记忆列表来自 Room，文件改动自动刷新。 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class MemoryViewModel(
    private val repo: DalappRepository,
    settingsState: SettingsState,
    private val messages: UiMessages,
) : ViewModel() {
    val settings: StateFlow<AppSettings> = settingsState.settings
    val memories: StateFlow<List<MemoryDocEntity>> =
        repo.observeMemories().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun savePersona(assistantName: String, personaPrompt: String) {
        viewModelScope.launch {
            repo.preferences.update {
                it.copy(
                    assistantName = assistantName.trim().ifBlank { "Dalapp" },
                    personaPrompt = personaPrompt.trim(),
                )
            }
            messages.toast("已更新身份与人设")
        }
    }

    suspend fun search(query: String): List<MemoryDocEntity> =
        if (query.isBlank()) memories.value else repo.memoryRepo.search(query)

    fun save(path: String, content: String) {
        if (path.isBlank()) return
        viewModelScope.launch {
            repo.memoryRepo.writeMemory(path, content)
            messages.toast("已保存记忆文件")
        }
    }

    fun delete(path: String) {
        viewModelScope.launch {
            repo.memoryRepo.deleteMemory(path)
            messages.toast("已删除记忆文件")
        }
    }
}

/** 技能。 */
data class SkillsUiState(
    val skills: List<SkillDocument> = emptyList(),
    val activeSkillIds: Set<String> = emptySet(),
)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class SkillsViewModel(
    private val catalog: SkillCatalog,
    repo: DalappRepository,
    session: ChatSession,
    private val messages: UiMessages,
) : ViewModel() {
    private val activeSkillIds = session.activeConversationId.flatMapLatest { id ->
        if (id == null) kotlinx.coroutines.flow.flowOf(emptyList()) else repo.observeMessages(id)
    }.map { SkillActivationProjector.activeSkillIds(it) }

    val uiState: StateFlow<SkillsUiState> = combine(catalog.skills, activeSkillIds, ::SkillsUiState)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SkillsUiState(catalog.skills.value))

    init {
        catalog.refresh()
    }

    fun save(skill: SkillDocument) {
        viewModelScope.launch {
            runCatching { catalog.save(skill) }
                .onSuccess { messages.toast("已保存技能「${it.name}」") }
                .onFailure { messages.error("保存技能失败：${it.message}") }
        }
    }

    fun toggleEnabled(skill: SkillDocument, enabled: Boolean) = save(skill.copy(enabled = enabled))

    fun delete(id: String) {
        viewModelScope.launch {
            catalog.delete(id)
            messages.toast("已删除技能 $id")
        }
    }
}

/** MCP 服务。 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class McpViewModel(
    private val repo: DalappRepository,
    private val toolbox: McpToolbox,
    private val messages: UiMessages,
) : ViewModel() {
    val servers: StateFlow<List<McpServerConfig>> = toolbox.servers
    val discoveredTools: StateFlow<Map<String, List<McpToolDescriptor>>> = toolbox.discovered

    fun save(server: McpServerConfig) {
        viewModelScope.launch {
            repo.saveMcpServer(server)
            messages.toast("已保存 MCP 服务「${server.name}」")
            if (server.enabled) refreshTools(server)
        }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            repo.deleteMcpServer(id)
            toolbox.forget(id)
            messages.toast("已删除 MCP 服务")
        }
    }

    fun refreshTools(server: McpServerConfig, onResult: ((Result<List<McpToolDescriptor>>) -> Unit)? = null) {
        viewModelScope.launch {
            val res = toolbox.discover(server)
            res.onSuccess { list -> messages.toast("「${server.name}」发现 ${list.size} 个工具") }
                .onFailure { err -> messages.error("MCP 连接失败（${server.name}）：${err.message ?: "未知错误"}") }
            onResult?.invoke(res)
        }
    }
}

/** 用量与请求日志。 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class DiagnosticsViewModel(
    private val repo: DalappRepository,
    private val messages: UiMessages,
) : ViewModel() {
    val logs: StateFlow<List<RequestLogEntry>> =
        repo.observeRequestLogs().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val usage: StateFlow<UsageOverview> =
        repo.observeUsageOverview().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UsageOverview(0, 0, 0, 0, 0))

    fun clearLogs() {
        viewModelScope.launch {
            repo.clearRequestLogs()
            messages.toast("已清空请求日志")
        }
    }
}

/** 备份与恢复。 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class BackupViewModel(
    private val repo: DalappRepository,
    private val contentResolver: ContentResolver,
    private val skills: SkillCatalog,
    private val generation: GenerationState,
    private val messages: UiMessages,
) : ViewModel() {
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    fun export(uri: Uri, includeSecrets: Boolean) {
        if (_busy.value) return
        _busy.value = true
        viewModelScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) {
                    val out = contentResolver.openOutputStream(uri, "wt") ?: throw IllegalStateException("无法写入所选位置")
                    out.use { repo.backupManager.export(it, includeSecrets) }
                }
                messages.toast("备份完成：${summary.conversations} 个对话、${summary.attachments} 个附件")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.error("备份失败：${e.message ?: "未知错误"}")
            } finally {
                _busy.value = false
            }
        }
    }

    fun import(uri: Uri) {
        if (_busy.value || generation.isGenerating.value) return
        _busy.value = true
        viewModelScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) {
                    val input = contentResolver.openInputStream(uri) ?: throw IllegalStateException("无法读取所选文件")
                    input.use { repo.backupManager.import(it) }
                }
                skills.refresh()
                val secretNote = if (summary.includeSecrets) "" else "（备份不含密钥，已有密钥保持不变）"
                messages.toast("已恢复 ${summary.conversations} 个对话$secretNote")
            } catch (e: CancellationException) {
                throw e
            } catch (e: RestoreIncompleteException) {
                messages.error("恢复中断且未能完全撤回，部分附件、记忆、技能或设置可能已被备份内容替换：${e.message ?: "未知错误"}")
            } catch (e: Exception) {
                messages.error("恢复失败，现有数据未改动：${e.message ?: "未知错误"}")
            } finally {
                _busy.value = false
            }
        }
    }
}
