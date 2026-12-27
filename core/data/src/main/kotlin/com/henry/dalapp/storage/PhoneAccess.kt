package com.henry.dalapp.storage

import com.henry.dalapp.host.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One lifetime per listener. Closing invalidates every nonce, pending enrollment and queued write,
 * but does not revoke a durable grant or cancel an assistant's already committed work. */
internal class PhoneAccess(
    private val registry: PhoneRegistry,
    private val residents: suspend () -> Map<String, String>,
    private val operation: suspend (PhoneLease, HostRequest) -> HostReply,
    clock: () -> Long = System::nanoTime,
) {
    val home = registry.home
    private val directory = ClientDirectory(home, registry, clock = clock)
    private val gate = Mutex()
    private var closed = false

    suspend fun retire() = gate.withLock { closed = true }

    suspend fun manage(action: String, id: String = "", grant: ClientGrant? = null): ClientDirectoryView = gate.withLock {
        check(!closed && action in ClientActions.management)
        val selected = if (action == ClientActions.CONFIRM) residents() else emptyMap()
        registry.manage(directory, HostRequest(action, home, itemId = id, clientGrant = grant), selected)
    }

    suspend fun dispatch(request: HostRequest): HostReply {
        if (request.version != HostWire.VERSION || request.token.isNotEmpty() || request.serverId != home) return denied
        when (request.action) {
            ClientActions.JOIN -> return gate.withLock { if (closed) denied else directory.join(request) }
            ClientActions.CHALLENGE -> return gate.withLock { if (closed) denied else directory.challenge(request) }
        }
        val grant = directory.authenticate(request) ?: return denied
        if (!grant.permits(request)) return HostReply(false, "FORBIDDEN")
        val owner = request.assistantId
        val lease = gate.withLock {
            if (closed || directory.whileCurrent(grant) { true } == null) return denied
            val bindings = registry.bindings(grant.id)
            val live = residents()
            val valid = grant.assistants.filterKeys { bindings.getValue(it) == live[it] }
            if (request.action != "list" && owner !in valid) return HostReply(false, "NOT_FOUND")
            PhoneLease(grant.id, valid, bindings[owner], grant) { block ->
                gate.withLock {
                    if (closed || directory.whileCurrent(grant) { true } == null) denied
                    else {
                        val latest = residents()
                        if (valid.keys.any { (owner.isEmpty() || it == owner) && bindings.getValue(it) != latest[it] })
                            HostReply(false, "NOT_FOUND") else block()
                    }
                }
            }
        }
        val reply = operation(lease, request)
        return lease.admit { reply.copy(serverId = home) }
    }

    private val denied = HostReply(false, "AUTH")
}

/** Only short decisions and the original question transaction go through this gate. Never hold it
 * while awaiting a stream, preparing compression, waiting for the user, or running tools. */
internal class PhoneLease(
    val client: String, val assistants: Map<String, ClientRights>, val resident: String?,
    val invitation: ClientGrant?, val admit: suspend (suspend () -> HostReply) -> HostReply,
)
