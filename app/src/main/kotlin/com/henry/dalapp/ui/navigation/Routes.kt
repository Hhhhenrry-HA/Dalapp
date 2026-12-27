package com.henry.dalapp.ui.navigation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.navigation3.runtime.NavKey
import com.henry.dalapp.feature.chat.SystemDestination
import kotlinx.serialization.Serializable

internal const val TASK_RUN_NOTIFICATION_PREFIX = "task-run:"

/** The same qualified key is used for navigation, system shortcuts, drafts and read markers. */
@Serializable
sealed interface Route : NavKey {
    @Serializable data object Messages : Route
    @Serializable data object Contacts : Route
    @Serializable data object Me : Route
    @Serializable data class Chat(val key: String) : Route {
        init { require(key.isNotBlank()) }
        val destination get() = SystemDestination.of(key)
    }
    @Serializable data class Contact(val key: String) : Route
    @Serializable data object MyProfile : Route
    @Serializable data object About : Route
    @Serializable data object SharedMemory : Route
    @Serializable data class Presets(val ownerId: String? = null) : Route
    /** 好友设定：name, identity and style. */
    @Serializable data class Persona(val key: String) : Route
    /** 私有记忆 of one friend. */
    @Serializable data class PrivateMemory(val key: String) : Route
    @Serializable data class HostedSkills(val key: String) : Route
    @Serializable data object Skills : Route
    @Serializable data object Mcp : Route
    @Serializable data class Workspace(val assistantId: String?, val sshId: String?) : Route {
        init { require((assistantId == null) != (sshId == null)) }
    }
    @Serializable data class HostedWorkspace(val sshId: String, val serverId: String, val assistantId: String) : Route
    @Serializable data object Environments : Route
    @Serializable data object Family : Route
    @Serializable data class FamilyChat(val clientId: String, val assistantId: String) : Route
    @Serializable data object Network : Route
    @Serializable data class Terminal(val assistantId: String?, val sshId: String?) : Route {
        init { require((assistantId == null) != (sshId == null)) }
    }
    @Serializable data object Diagnostics : Route
    @Serializable data object Settings : Route
    @Serializable data object CompactionSettings : Route
    @Serializable data object Appearance : Route
    @Serializable data class Search(val ownerId: String? = null) : Route
    @Serializable data object Speech : Route
    @Serializable data object SystemIntegration : Route
    @Serializable data object TaskAlerts : Route
    @Serializable data class Tasks(val runId: String? = null, val assistantId: String? = null) : Route
    @Serializable data class TaskJournal(val id: String) : Route
    @Serializable data object WebSearch : Route
    @Serializable data object BrowserSettings : Route
    @Serializable data object ImageGeneration : Route
    @Serializable data object DeliverResponse : Route
    @Serializable data object Backup : Route
}

/** Session-only navigation. Opening a conversation never leaves another person's chat underneath. */
class AppNavigator {
    private val stack = mutableStateListOf<Route>(Route.Messages)
    val backStack: List<Route> get() = stack
    val current: Route get() = stack.last()
    var location by mutableStateOf<Pair<String, String>?>(null)
        private set

    // A suspended lookup must not steal the foreground from a later intent, even after A → B → A.
    private var intentSerial = 0L
    fun beginLookup(): () -> Boolean {
        val request = ++intentSerial
        return { request == intentSerial }
    }

    fun navigate(route: Route) {
        intentSerial++
        if (route == current) return
        if (route is Route.Chat || route == Route.Messages || route == Route.Contacts || route == Route.Me) {
            // A chat is always one Back away from Messages, including shortcuts and search hits.
            while (stack.size > 1) stack.removeAt(stack.lastIndex)
            location = null
        }
        val previous = stack.indexOfLast { it == route }
        if (previous < 0) stack.add(route)
        else while (stack.lastIndex > previous) stack.removeAt(stack.lastIndex)
    }

    fun openChat(key: String, messageId: String? = null) {
        navigate(Route.Chat(key))
        location = messageId?.let { key to it }
    }

    /** A delayed deletion can complete after the owner has opened a child page or switched chats. */
    fun removed(key: String) {
        if (stack.removeAll { it.ownerKey() == key }) {
            intentSerial++
            if (location?.first == key) location = null
        }
    }

    private fun Route.ownerKey(): String? = when (this) {
        is Route.Chat -> key
        is Route.Contact -> key
        is Route.Persona -> key
        is Route.PrivateMemory -> key
        is Route.HostedSkills -> key
        is Route.HostedWorkspace -> com.henry.dalapp.host.HostedId(serverId, assistantId).key
        is Route.Search -> ownerId
        is Route.Presets -> ownerId
        is Route.Workspace -> assistantId
        is Route.Terminal -> assistantId
        is Route.Tasks -> assistantId
        else -> null
    }

    fun located(key: String, messageId: String?) {
        if (location == (key to messageId)) location = null
    }

    /** Reuse the most recent task center entry rather than stacking two copies. */
    fun openTaskRun(runId: String) {
        intentSerial++
        val target = Route.Tasks(runId)
        val index = stack.indexOfLast { it is Route.Tasks }
        if (index < 0) navigate(target) else {
            while (stack.lastIndex > index) stack.removeAt(stack.lastIndex)
            if (stack[index] != target) stack[index] = target
        }
    }

    fun back() {
        intentSerial++
        if (stack.size > 1 && stack.removeAt(stack.lastIndex) is Route.Chat) location = null
    }
}
