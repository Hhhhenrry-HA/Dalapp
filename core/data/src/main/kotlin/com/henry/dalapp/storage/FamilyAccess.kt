package com.henry.dalapp.storage

import android.app.Application
import android.os.SystemClock
import com.henry.dalapp.env.ClientLoginUnconfirmed
import com.henry.dalapp.env.LanIdentityChanged
import com.henry.dalapp.env.SshHostChanged
import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class FamilyStatus { SAVED, CONNECTING, WAITING, UNCONFIRMED, ONLINE, OFFLINE, CHECK_ACCESS, IDENTITY_CHANGED, DENIED }

data class FamilyDevices(val loaded: Boolean = false, val failed: Boolean = false, val devices: List<FamilyDevice> = emptyList())

class FamilyDevice internal constructor(
    val clientId: String, val endpoint: FamilyEndpoint, val label: String, val checkCode: String,
    val confirmed: Boolean, val status: FamilyStatus, val application: String?,
    roster: FamilyRoster?, private val rooms: Map<String, FamilyConversation>,
) {
    val friends = roster?.friends.orEmpty()
    val rights = roster?.grant?.assistants.orEmpty()
    fun conversation(assistantId: String) = rooms[assistantId]
}

/** This phone uses another home. The only persistent capability is a sealed FamilyKey; this
 * component has no reference to HostFleet, local model configuration or a management transport.
 * The gate orders storage changes and publication, never network waits. */
class FamilyAccess internal constructor(
    private val keys: FamilyKeys, private val scope: CoroutineScope,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val open: (FamilyKey) -> FamilySession = { FamilySession(it.endpoint, it.clientId, it.key, it.login) },
) {
    constructor(app: Application, scope: CoroutineScope) : this(FamilyKeys(app.noBackupFilesDir), scope)

    private val gate = Mutex()
    private val homes = linkedMapOf<String, Home>()
    private val directory = MutableStateFlow(FamilyDevices())
    val state = directory.asStateFlow()

    private inner class Home(val key: FamilyKey, val code: String) {
        val observer = Mutex()
        var confirmed = key.confirmed
        var status = if (confirmed) FamilyStatus.SAVED else FamilyStatus.WAITING
        var application: String? = null
        var session: FamilySession? = null
        var roster: FamilyRoster? = null
        var rooms = emptyMap<String, FamilyConversation>()

        fun view() = FamilyDevice(key.clientId, key.endpoint, key.label, code, confirmed, status, application, roster, rooms)
        fun clear() {
            rooms.values.forEach { it.retire() }
            rooms = emptyMap()
            roster = null
        }
        fun accept(next: FamilyRoster) {
            val allowed = next.grant.assistants
            rooms.forEach { (id, room) -> if (room.rights != allowed[id]) room.retire() }
            rooms = allowed.mapValues { (id, rights) ->
                rooms[id]?.takeIf { it.rights == rights } ?: FamilyConversation(id, rights) { request ->
                    exchange(this, request)
                }
            }
            rooms.values.forEach { it.services(next.services) }
            roster = next
            application = null
            status = FamilyStatus.ONLINE
        }
    }

    private fun publish() { directory.value = FamilyDevices(loaded = true, devices = homes.values.map { it.view() }) }

    suspend fun load() = withContext(Dispatchers.IO) {
        gate.withLock {
            if (state.value.loaded) return@withLock
            try {
                val stored = keys.load().map { key -> open(key).use { Home(key, it.checkCode) } }
                for (home in stored) homes[home.key.clientId] = home
                publish()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { directory.value = FamilyDevices(failed = true) }
        }
    }

    suspend fun add(invite: FamilyInvite, label: String, name: String) = withContext(Dispatchers.IO) {
        require(validClientName(label) && validClientName(name))
        val id = invite.invitation.id
        val home = gate.withLock {
            check(state.value.loaded)
            val key = keys.create(invite.endpoint, id, label)
            val created = try {
                open(key).use { session -> Home(key, session.checkCode).apply {
                    if (key.login != null) application = VpsApplication.create(invite, name, key.key, key.login).encode()
                } }
            } catch (e: Exception) {
                // No application has been exposed or sent yet.
                keys.remove(invite.endpoint.serverId, id)
                throw e
            }
            // Publish the LAN record only once the single JOIN has settled. A newly composed card
            // must not start an authenticated list or remove the registration during enrollment.
            if (key.login != null) {
                homes[id] = created
                publish()
            }
            created
        }
        if (home.key.login != null) {
            scope.launch {
                delay(ClientInvitation.LIFETIME_SECONDS * 1000L)
                gate.withLock {
                    if (homes[id] === home && home.application != null) { home.application = null; publish() }
                }
            }
        } else {
            // One attempt only. Even if its reply is lost the saved identity can check the roster.
            val joined = try { open(home.key).use { it.join(invite.invitation, name) }; null }
                catch (e: CancellationException) { withContext(NonCancellable) { reveal(id, home, null) }; throw e }
                catch (e: Exception) { e }
            reveal(id, home, joined)
        }
        Unit
    }

    /** The saved LAN identity becomes visible after its only JOIN settles, whatever its outcome. */
    private suspend fun reveal(id: String, home: Home, failed: Exception?) = gate.withLock {
        if (homes.putIfAbsent(id, home) != null) return@withLock
        if (failed != null) home.status = failure(failed, false)
        publish()
    }

    suspend fun remove(clientId: String) = withContext(Dispatchers.IO) {
        val old = gate.withLock {
            val home = homes[clientId] ?: return@withContext
            keys.remove(home.key.endpoint.serverId, clientId)
            homes.remove(clientId)
            home.clear()
            publish()
            home.session.also { home.session = null }
        }
        old?.close()
        Unit
    }

    /** The visible page owns the network lifetime. A manual recheck or a new page gets a new
     * transport, not a replay of JOIN. A denied SSH login must not start an authentication loop. */
    suspend fun watch(clientId: String) = withContext(Dispatchers.IO) {
        val home = gate.withLock { homes[clientId] } ?: return@withContext
        home.observer.withLock {
            open(home.key).use { link ->
                gate.withLock {
                    if (homes[clientId] !== home) return@withContext
                    home.session = link
                    home.status = FamilyStatus.CONNECTING
                    publish()
                }
                val started = clock()
                try {
                    while (isActive) {
                        val previous = gate.withLock {
                            if (home.session !== link) return@withContext
                            home.roster
                        }
                        try {
                            val reply = link.request(HostRequest("list", changeToken = previous?.token.orEmpty()))
                            if (!reply.ok) throw HostFailure(reply.error)
                            val next = FamilyRoster.accept(reply, home.key.endpoint.serverId, clientId, previous)
                            gate.withLock {
                                ensureActive()
                                if (home.session !== link) return@withContext
                                if (!home.confirmed) {
                                    keys.confirm(home.key.endpoint.serverId, clientId)
                                    home.confirmed = true
                                }
                                if (previous?.token != next.token || previous.services != next.services || home.status != FamilyStatus.ONLINE) {
                                    home.accept(next)
                                    publish()
                                }
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            gate.withLock {
                                if (home.session !== link) return@withContext
                                if (reject(home, e)) return@withContext
                                if (!home.confirmed && clock() - started >= ClientInvitation.LIFETIME_SECONDS * 1000L) {
                                    home.status = FamilyStatus.UNCONFIRMED
                                    publish()
                                    return@withContext
                                }
                            }
                        }
                        delay(if (home.status == FamilyStatus.OFFLINE) 5_000 else 2_000)
                    }
                } finally {
                    withContext(NonCancellable) {
                        gate.withLock {
                            if (home.session === link) {
                                home.session = null
                                if (home.confirmed) home.status = FamilyStatus.SAVED
                                publish()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun failure(e: Exception, confirmed: Boolean) = when {
        e is LanIdentityChanged || e is SshHostChanged -> FamilyStatus.IDENTITY_CHANGED
        e is ClientLoginUnconfirmed || e is HostFailure && e.code == "LOGIN_UNCONFIRMED" -> FamilyStatus.CHECK_ACCESS
        e is HostFailure && e.code == "AUTH" -> if (confirmed) FamilyStatus.DENIED else FamilyStatus.WAITING
        else -> FamilyStatus.OFFLINE
    }

    private fun reject(home: Home, error: Exception): Boolean {
        home.status = failure(error, home.confirmed)
        val terminal = home.status in setOf(FamilyStatus.IDENTITY_CHANGED, FamilyStatus.CHECK_ACCESS, FamilyStatus.DENIED)
        if (terminal) {
            home.session = null
            home.clear()
        }
        publish()
        return terminal
    }

    private suspend fun exchange(home: Home, request: HostRequest): HostReply {
        val link = gate.withLock {
            check(home.status == FamilyStatus.ONLINE && home.roster?.grant?.permits(request) == true)
            checkNotNull(home.session)
        }
        try {
            val reply = link.request(request)
            if (!reply.ok) throw HostFailure(reply.error)
            return gate.withLock {
                check(home.session === link && home.roster?.grant?.permits(request) == true)
                reply
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (e !is HostFailure || e.code == "AUTH" || e.code == "LOGIN_UNCONFIRMED") {
                val close = gate.withLock { home.session === link && reject(home, e) }
                if (close) link.close()
            }
            throw e
        }
    }
}
