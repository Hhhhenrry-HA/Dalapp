package com.henry.dalapp.ui.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

internal const val TASK_RUN_NOTIFICATION_PREFIX = "task-run:"

/**
 * 类型化路由。以后需要带参数的页面（例如某个远程会话）直接写成 data class。
 * 返回栈最后一项是当前页面，第一项永远是 [Chat]。
 */
@Serializable
sealed interface Route : NavKey {
    @Serializable data object Chat : Route
    @Serializable data object Presets : Route
    @Serializable data object MemoryPersona : Route
    @Serializable data class HostedSkills(val key: String) : Route
    @Serializable data class HostedMemory(val key: String) : Route
    @Serializable data object Skills : Route
    @Serializable data object Mcp : Route
    @Serializable data class Workspace(val assistantId: String?, val sshId: String?) : Route {
        init { require((assistantId == null) != (sshId == null)) }
    }
    @Serializable data class HostedWorkspace(val sshId: String, val serverId: String, val assistantId: String) : Route
    @Serializable data object Environments : Route
    @Serializable data class Terminal(val assistantId: String?, val sshId: String?) : Route {
        init { require((assistantId == null) != (sshId == null)) }
    }
    @Serializable data object Diagnostics : Route
    @Serializable data object Settings : Route
    @Serializable data object Appearance : Route
    @Serializable data class Search(val ownerId: String? = null) : Route
    @Serializable data object Speech : Route
    @Serializable data object SystemIntegration : Route
    @Serializable data object TaskAlerts : Route
    @Serializable data class Tasks(val runId: String? = null) : Route
    @Serializable data class TaskJournal(val id: String) : Route
    @Serializable data object WebSearch : Route
    @Serializable data object BrowserSettings : Route
    @Serializable data object ImageGeneration : Route
    @Serializable data object DeliverResponse : Route
    @Serializable data object Backup : Route
}

/**
 * 页面返回栈。只活在本次运行内（与改版前一致）。
 * 规则：去聊天页清空到只剩聊天；去当前页不动；其他页压栈；返回弹栈，栈底是聊天。
 */
class AppNavigator {
    val backStack: MutableList<Route> = androidx.compose.runtime.mutableStateListOf<Route>(Route.Chat)

    // Explicit chat destinations (search hits, model selection, notifications) dismiss the drawer.
    private val reset = androidx.compose.runtime.mutableIntStateOf(0)
    val chatReset: Int get() = reset.intValue

    val current: Route get() = backStack.last()

    fun navigate(route: Route) {
        if (route == current) return
        if (route == Route.Chat) {
            returnToChat()
        } else {
            backStack.add(route)
        }
    }

    /** Reuse the most recent task center entry rather than stacking two copies. */
    fun openTaskRun(runId: String) {
        val target = Route.Tasks(runId)
        val index = backStack.indexOfLast { it is Route.Tasks }
        if (index < 0) {
            navigate(target)
        } else {
            while (backStack.lastIndex > index) backStack.removeAt(backStack.lastIndex)
            if (backStack[index] != target) backStack[index] = target
        }
    }

    fun back() {
        if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
    }

    fun returnToChat() {
        if (backStack.size > 1) reset.intValue++
        while (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
        if (backStack.first() != Route.Chat) {
            backStack.clear()
            backStack.add(Route.Chat)
        }
    }
}
