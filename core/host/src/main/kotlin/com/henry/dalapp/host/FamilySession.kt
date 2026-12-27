package com.henry.dalapp.host

import com.henry.dalapp.env.ClientLoginKey
import com.henry.dalapp.env.ClientSshHost
import com.henry.dalapp.env.DalappLanHost
import com.henry.dalapp.env.DalappRpcConnection
import com.henry.dalapp.env.LanIdentityChanged
import com.henry.dalapp.env.confirmLanAddress
import com.henry.dalapp.env.findLanDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.Closeable
import java.io.IOException
import java.security.KeyPair

/** One usage identity, never a management transport. Keep a long poll off the command lane.
 * Each connection authenticates the endpoint before any client id, application or chat is sent. */
class FamilySession(
    private val serverId: String,
    private val clientId: String,
    private val keys: KeyPair,
    private val login: VpsLogin?,
    private val openPinned: () -> DalappRpcConnection,
    /** LAN only: looks for the same certificate at a new address after a connection failed. */
    private val relocate: (suspend () -> Boolean)? = null,
) : Closeable {
    constructor(serverId: String, clientId: String, keys: KeyPair, openPinned: () -> DalappRpcConnection) :
        this(serverId, clientId, keys, null, openPinned)

    constructor(endpoint: FamilyEndpoint, clientId: String, keys: KeyPair, ssh: ClientLoginKey? = null) :
        this(endpoint, clientId, keys, ssh, if (endpoint.sshUser == null) LanRoute(endpoint) else null)

    private constructor(endpoint: FamilyEndpoint, clientId: String, keys: KeyPair, ssh: ClientLoginKey?, lan: LanRoute?) : this(
        endpoint.serverId, clientId, keys, ssh?.let { VpsLogin(requireNotNull(endpoint.vpsBinding), it.publicKey) },
        lan?.let { it::open }
            ?: ClientSshHost(endpoint.address, endpoint.port, requireNotNull(endpoint.sshUser), endpoint.fingerprint, requireNotNull(ssh))::openRpc,
        lan?.let { route -> suspend { route.relocate() } })

    /**
     * The saved address is a hint. The address found here lives only in this session; a restarted
     * client finds it again. The certificate pin and server id never change.
     */
    private class LanRoute(private val endpoint: FamilyEndpoint) {
        @Volatile private var address = endpoint.address
        private var lastSearch = 0L
        fun open(): DalappRpcConnection = DalappLanHost(address, endpoint.port, endpoint.fingerprint).openRpc()
        suspend fun relocate(): Boolean {
            val now = System.nanoTime()
            synchronized(this) {
                if (lastSearch != 0L && now - lastSearch < 30_000_000_000L) return false
                lastSearch = now
            }
            val found = confirmLanAddress(findLanDevice(endpoint.serverId, endpoint.port), address, endpoint.port,
                endpoint.fingerprint) ?: return false
            address = found
            return true
        }
    }

    val viaSsh get() = login != null
    private val fingerprint = ClientIdentity.fingerprint(serverId, clientId, ClientIdentity.encode(keys.public), login)
    val checkCode = clientCheckCode(fingerprint)
    private val commands = Lane()
    private val polls = Lane()

    /** Persist the key before calling. Even a lost JOIN response is recovered by a signed list. */
    suspend fun join(invitation: ClientInvitation, name: String): HostReply = withContext(Dispatchers.IO) {
        require(!viaSsh && invitation.vpsBinding == null && validClientName(name) && invitation.id == clientId)
        commands.useConnection { socket ->
            socket.send(ClientIdentity.join(serverId, invitation, name, keys.public, keys.private))
        }
    }

    suspend fun request(operation: HostRequest): HostReply = withContext(Dispatchers.IO) {
        require(operation.token.isEmpty() && operation.proof == null && operation.action !in ClientActions.management &&
            operation.action !in ClientActions.vpsManagement && operation.clientLogin == null)
        val lane = if (operation.waitMillis > 0) polls else commands
        lane.useConnection { socket ->
            val reply = ClientConnection(serverId, clientId, keys.private) { socket.send(it) }.request(operation)
            if (reply.ok && operation.action == "list") {
                val grant = reply.clientGrant
                if (grant?.id != clientId || grant.fingerprint != fingerprint ||
                    grant.assistants.values.any { !it.validFor(viaSsh) }) throw LanIdentityChanged()
            }
            reply
        }
    }

    private suspend fun DalappRpcConnection.send(request: HostRequest): HostReply {
        val raw = rpc(HostWire.json.encodeToJsonElement(request).jsonObject, 45_000)
        if (raw["version"] != JsonPrimitive(HostWire.VERSION)) throw IOException("Unexpected Dalapp version")
        return HostWire.json.decodeFromJsonElement<HostReply>(raw).also {
            if (it.ok && it.serverId != serverId) throw LanIdentityChanged()
        }
    }

    private inner class Lane {
        private val exchange = Mutex()
        private var closed = false
        private var socket: DalappRpcConnection? = null

        suspend fun useConnection(block: suspend (DalappRpcConnection) -> HostReply): HostReply = exchange.withLock {
            val (current, fresh) = synchronized(this) {
                if (closed) throw IOException("Closed client")
                socket?.let { it to false } ?: (openPinned().also { socket = it } to true)
            }
            var keep = false
            try {
                if (fresh) {
                    val hello = try { current.send(HostRequest("ping")) } catch (e: IOException) {
                        // Nothing but the public ping was sent. Look for a moved device for the next attempt.
                        if (e !is LanIdentityChanged) try { relocate?.invoke() } catch (_: IOException) { /* Try again later. */ }
                        throw e
                    }
                    if (!hello.ok) throw IOException("Cannot verify home")
                    if (hello.restrictedClient != clientId.takeIf { viaSsh }) throw LanIdentityChanged()
                }
                block(current).also { reply -> synchronized(this) {
                    if (closed) throw IOException("Closed client")
                    keep = reply.ok
                } }
            } finally {
                if (!keep) synchronized(this) { socket = null; current.close() }
            }
        }

        @Synchronized fun close() {
            closed = true
            socket?.close()
            socket = null
        }
    }

    override fun close() {
        try { polls.close() } finally { commands.close() }
    }
}
