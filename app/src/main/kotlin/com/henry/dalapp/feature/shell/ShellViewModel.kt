package com.henry.dalapp.feature.shell

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.session.ExecutionEnvironments
import com.henry.dalapp.session.McpToolbox
import com.henry.dalapp.session.SettingsState
import com.henry.dalapp.session.SkillCatalog
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.ConversationSummary
import com.henry.dalapp.ui.navigation.AppNavigator
import com.henry.dalapp.ui.navigation.Route
import com.henry.dalapp.update.UpdateChecker
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** 侧栏与设置总入口要显示的摘要。 */
data class ShellUiState(
    val settings: AppSettings = AppSettings(),
    val conversations: List<ConversationSummary> = emptyList(),
    val currentConversation: ConversationSummary? = null,
    val activePreset: ModelPreset? = null,
    val skills: List<SkillDocument> = emptyList(),
    val mcpServers: List<McpServerConfig> = emptyList(),
    val workspaceStatus: EnvironmentStatus,
)

/** 应用外壳：导航返回栈、侧栏、设置总入口、Toast、更新检查。 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class ShellViewModel(
    settingsState: SettingsState,
    session: ChatSession,
    skills: SkillCatalog,
    mcp: McpToolbox,
    environments: ExecutionEnvironments,
    workspace: LocalDirectoryWorkspace,
    private val messages: UiMessages,
) : ViewModel() {

    /** 页面返回栈（Navigation 3）。只活在本次运行内。 */
    val navigator = AppNavigator()

    val updateChecker: UpdateChecker = UpdateChecker(viewModelScope)

    val toast: StateFlow<String?> = messages.toast

    val uiState: StateFlow<ShellUiState> = combine(
        settingsState.settings,
        session.conversations,
        session.selection,
        combine(skills.skills, mcp.servers, ::Pair),
        environments.activeStatus,
    ) { settings, convs, sel, (skillList, servers), status ->
        ShellUiState(
            settings = settings,
            conversations = convs,
            currentConversation = sel.currentConversation,
            activePreset = sel.activePreset,
            skills = skillList,
            mcpServers = servers,
            workspaceStatus = status,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ShellUiState(workspaceStatus = workspace.status))

    init {
        updateChecker.checkForUpdate(silent = true)
    }

    fun navigate(route: Route) = navigator.navigate(route)

    fun navigateBack() = navigator.back()

    fun returnToChat() = navigator.returnToChat()

    fun clearToast() {
        messages.toast.value = null
    }
}
