package com.henry.dalapp.feature.extensions
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.McpToolDescriptor
import com.henry.dalapp.agent.SkillActivationProjector
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.session.McpToolbox
import com.henry.dalapp.session.SkillCatalog
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.DalappRepository
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch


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

