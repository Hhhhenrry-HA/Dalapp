package com.henry.dalapp.desktop

import com.henry.dalapp.env.LanIdentityChanged
import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import java.io.Closeable

internal const val LOCAL_DEVICE = "这台电脑"
internal typealias DesktopRpc = suspend (HostRequest) -> HostReply

/** Reference identity also separates two successive authorizations for the same home. */
internal data class ChatAddress(val home: DesktopHome, val assistant: String) {
    val tag get() = "${home.serverId}/$assistant"
}
internal data class DesktopFriend(val address: ChatAddress, val owner: HostAssistant, val rights: ClientRights)
internal enum class HomeState { CONNECTING, WAITING, UNCONFIRMED, ONLINE, OFFLINE, CHECK_ACCESS, IDENTITY_CHANGED, DENIED, CLOSED }

/** One roster cursor per device. Only a confirmed, scoped list can expose a remote conversation.
 * Offline retains drafts in memory. An identity failure or lost authorization removes the roster. */
internal class DesktopHome(
    val serverId: String,
    val label: String,
    private val rpc: DesktopRpc,
    val clientId: String? = null,
    confirmed: Boolean = true,
    private val onConfirmed: suspend () -> Unit = {},
    private val closeTransport: () -> Unit = {},
    awaitManager: Boolean = false,
    private val pairedHome: OwnerHome? = null,
) : Closeable {
    init { require(pairedHome == null || clientId == null && pairedHome.server == serverId) }
    val owned get() = clientId == null
    val local get() = owned && pairedHome == null
    val phone get() = pairedHome?.phone == true
    val device get() = when { local -> LOCAL_DEVICE; owned -> label; else -> "$label · ${serverId.take(8)}" }
    var confirmed = confirmed
        private set
    var state = if (awaitManager) HomeState.WAITING else HomeState.CONNECTING
        private set
    var services: DesktopServices? = null
        private set
    var friends = emptyList<DesktopFriend>()
        private set
    private var token = ""
    private var roster: FamilyRoster? = null
    private var watcher: Job? = null
    @Volatile private var closed = false
    val files = DesktopFiles(::call)

    suspend fun call(request: HostRequest): HostReply {
        require(request.serverId.isEmpty() && request.token.isEmpty() && request.proof == null)
        check(!closed)
        val response = rpc(request)
        currentCoroutineContext().ensureActive()
        check(!closed)
        if (!response.ok) throw Rejected(response.error)
        return response
    }

    fun watch(scope: CoroutineScope, changed: () -> Unit) {
        check(!closed)
        watcher?.cancel()
        watcher = scope.launch {
            val start = System.nanoTime()
            while (isActive) {
                val previous = state
                val oldToken = token
                val oldServices = services
                try {
                    val reply = call(HostRequest("list", changeToken = token))
                    val accepted = clientId?.let { FamilyRoster.accept(reply, serverId, it, roster) }
                    val next = checkedFriends(reply, accepted)
                    val view = checkNotNull(reply.desktopServices)
                    if (!confirmed) {
                        onConfirmed()
                        ensureActive()
                        confirmed = true
                    }
                    token = reply.changeToken
                    roster = accepted
                    friends = next
                    services = view
                    state = HomeState.ONLINE
                } catch (error: Exception) {
                    ensureActive()
                    state = when {
                        error is LanIdentityChanged || error is com.henry.dalapp.env.SshHostChanged -> HomeState.IDENTITY_CHANGED
                        error is com.henry.dalapp.env.ClientLoginUnconfirmed ||
                            error is Rejected && error.code == "LOGIN_UNCONFIRMED" -> HomeState.CHECK_ACCESS
                        error is Rejected && error.code == "AUTH" && !local -> if (confirmed) HomeState.DENIED else HomeState.WAITING
                        else -> HomeState.OFFLINE
                    }
                    if (state == HomeState.DENIED || state == HomeState.IDENTITY_CHANGED || state == HomeState.CHECK_ACCESS) {
                        roster = null
                        token = ""
                        services = null
                        friends = emptyList()
                    }
                }
                if (previous != state || token != oldToken || services != oldServices) changed()
                if (state == HomeState.DENIED || state == HomeState.IDENTITY_CHANGED || state == HomeState.CHECK_ACCESS) break
                // Stop polling an abandoned application. A manual check or restart can still recover
                // a successful grant whose initial reply was lost, without submitting JOIN again.
                if (!confirmed && System.nanoTime() - start >= ClientInvitation.LIFETIME_SECONDS * 1_000_000_000L) {
                    state = HomeState.UNCONFIRMED
                    changed()
                    break
                }
                delay(if (state == HomeState.OFFLINE) 5_000 else 2_000)
            }
        }
    }

    private fun checkedFriends(reply: HostReply, accepted: FamilyRoster?): List<DesktopFriend> {
        if (accepted != null) {
            if (token == accepted.token) return friends
            return accepted.friends.map { owner ->
                DesktopFriend(ChatAddress(this, owner.id), owner, accepted.grant.assistants.getValue(owner.id))
            }
        }
        check(owned && reply.clientGrant == null && reply.changeToken.isNotEmpty())
        if (token == reply.changeToken) return friends
        val owners = reply.assistants
        check(owners.map { it.id }.toSet().size == owners.size && owners.all { it.id.isNotBlank() && it.name.isNotBlank() })
        return owners.map { owner ->
            val rights = ClientRights(send = true, approve = true, stop = true, files = !phone)
            DesktopFriend(ChatAddress(this, owner.id), owner, rights)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        watcher?.cancel()
        roster = null
        services = null
        friends = emptyList()
        state = HomeState.CLOSED
        closeTransport()
    }
}
