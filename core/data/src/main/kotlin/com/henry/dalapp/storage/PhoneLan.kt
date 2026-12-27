package com.henry.dalapp.storage

import com.henry.dalapp.env.dalappLanAddress
import com.henry.dalapp.host.FamilyEndpoint
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket

/** One explicitly enabled LAN endpoint. Call [open] and [close] on IO. No automatic reopen. */
internal class PhoneLan : AutoCloseable {
    private val lock = Any()
    private var used = false
    private var closed = false
    private var listener: PhoneLanListener? = null

    fun addresses(): List<String> = privateAddresses().sorted()

    /** Initialization failures are thrown; [onFailure] reports loss after startup, not peer errors or shutdown. */
    fun open(
        scope: CoroutineScope,
        address: String,
        serverId: String,
        dispatch: suspend (HostRequest) -> HostReply,
        onFailure: () -> Unit,
    ): FamilyEndpoint {
        synchronized(lock) {
            check(!used && !closed)
            used = true
        }
        scope.ensureActive()
        val ip = dalappLanAddress(address)
        require(ip.isSiteLocalAddress && address in privateAddresses())
        val tls = PhoneLanIdentity.load()
        val endpoint = FamilyEndpoint(address, PORT, serverId, tls.fingerprint)
        synchronized(lock) {
            check(!closed)
            scope.ensureActive()
            require(address in privateAddresses())
            val server = ServerSocket()
            try {
                server.reuseAddress = true
                server.bind(InetSocketAddress(ip, PORT), PhoneLanListener.MAX_CONNECTIONS)
                val active = PhoneLanListener(scope, server, tls.context, serverId,
                    isPeerAllowed = { it is Inet4Address && it.isSiteLocalAddress },
                    isAddressAvailable = { address in privateAddresses() },
                    dispatch = dispatch, onFailure = onFailure)
                listener = active
                active.start()
            } catch (failure: Throwable) {
                listener?.close()
                listener = null
                try { server.close() } catch (closeFailure: Exception) { failure.addSuppressed(closeFailure) }
                throw failure
            }
        }
        return endpoint
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            listener?.close()
            listener = null
        }
    }

    private companion object {
        const val PORT = 37542

        fun privateAddresses(): Set<String> = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .asSequence().filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
            .flatMap { it.inetAddresses.toList().asSequence() }
            .filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }.toSet()
    }
}
