package com.henry.dalapp.feature.extensions
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.McpToolDescriptor
import com.henry.dalapp.agent.SkillActivationProjector
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.agent.SkillEditException
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.session.McpToolbox
import com.henry.dalapp.session.SkillCatalog
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.DalappRepository
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch


internal const val SKILL_GENERATION_DRAFT = "把这段对话中可复用的流程整理并保存为技能。"

/** 技能。 */
data class SkillsUiState(
    val skills: List<SkillDocument> = emptyList(),
    val activeSkillIds: Set<String> = emptySet(),
    val isMutating: Boolean = false,
)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class SkillsViewModel(
    private val catalog: SkillCatalog,
    private val fleet: com.henry.dalapp.storage.HostFleet,
    repo: DalappRepository,
    private val session: ChatSession,
    private val messages: UiMessages,
) : ViewModel() {
    private val isMutating = MutableStateFlow(false)
    private val activeSkillIds = session.activeConversationId.flatMapLatest { id ->
        if (id == null) kotlinx.coroutines.flow.flowOf(emptyList()) else repo.observeMessages(id)
    }.map { SkillActivationProjector.activeSkillIds(it) }

    val uiState: StateFlow<SkillsUiState> = combine(catalog.skills, activeSkillIds, isMutating, ::SkillsUiState)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SkillsUiState(catalog.skills.value))

    fun save(original: SkillDocument?, skill: SkillDocument, onSuccess: () -> Unit) {
        mutate("未能保存技能，请重试。") {
            val saved = fleet.saveSkill(original, skill)
            messages.toast("已保存技能「${saved.name}」")
            onSuccess()
        }
    }

    fun toggleEnabled(skill: SkillDocument, enabled: Boolean) =
        save(skill, skill.copy(enabled = enabled)) {}

    fun delete(skill: SkillDocument) {
        mutate("未能删除技能，请重试。") {
            catalog.delete(skill)
            messages.toast("已删除技能「${skill.name}」")
        }
    }

    fun prepareGeneration() = session.prepareDraftInsertion(SKILL_GENERATION_DRAFT)

    private fun mutate(failureMessage: String, action: suspend () -> Unit) {
        if (!isMutating.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: SkillEditException) {
                messages.toast(error.message ?: failureMessage)
            } catch (_: java.io.IOException) {
                messages.toast(failureMessage)
            } finally {
                isMutating.value = false
            }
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
    val sshMcp = toolbox.sshMcp
    val servers: StateFlow<List<McpServerConfig>> = toolbox.servers
    val discoveredTools: StateFlow<Map<String, List<McpToolDescriptor>>> = toolbox.discovered

    fun save(server: McpServerConfig) {
        viewModelScope.launch {
            val stored = try { repo.saveMcpServer(server) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) {
                messages.error("保存失败，请重新打开服务，检查地址和请求头。")
                return@launch
            }
            toolbox.forget(server.id)
            messages.toast("已保存 MCP 服务「${stored.name}」")
            if (stored.enabled) refreshTools(stored)
        }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            repo.deleteMcpServer(id)
            toolbox.forget(id)
            messages.toast("已删除 MCP 服务")
        }
    }

    suspend fun test(server: McpServerConfig): Result<List<McpToolDescriptor>> = toolbox.probe(server)

    fun refreshTools(server: McpServerConfig, onResult: ((Result<List<McpToolDescriptor>>) -> Unit)? = null) {
        viewModelScope.launch {
            val res = toolbox.discover(server)
            res.onSuccess { list -> messages.toast("「${server.name}」发现 ${list.size} 个工具") }
                .onFailure { err -> messages.error("MCP 连接失败（${server.name}）：${err.message ?: "未知错误"}") }
            onResult?.invoke(res)
        }
    }
}

