package com.henry.dalapp.server

import com.henry.dalapp.env.ClientLoginKey
import com.henry.dalapp.env.RelayPublisher
import com.henry.dalapp.env.RelayRoute
import com.henry.dalapp.env.RelayState
import com.henry.dalapp.host.HostRelayActions
import com.henry.dalapp.host.HostRelayStatus
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostWire
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/**
 * Windows only. Publishes the LAN TLS listener through the owner's VPS so a paired phone can
 * reach this host away from home. The login key and route are current-user DPAPI records: the
 * route must survive a restart, and the key must match the line the phone installed on the VPS.
 * Removing the route stops publishing; unpairing the host also clears it.
 */
internal class WindowsRelay(private val root: Path, private val localPort: () -> Int) {
    private val keyPath = root.resolve("relay.key")
    private val routePath = root.resolve("relay.route")
    private var publisher: RelayPublisher? = null
    @Volatile private var state = RelayState.OFF
    /** True while a route is saved; the LAN listener then also serves VPS loopback forwards. */
    @Volatile var active = false
        private set

    @Synchronized fun route(): RelayRoute? =
        if (Files.notExists(routePath, NOFOLLOW_LINKS)) null
        else HostWire.json.decodeFromString<RelayRoute>(unprotect(routePath).decodeToString())

    @Synchronized fun request(req: HostRequest): HostReply {
        when (req.action) {
            HostRelayActions.SET -> {
                val route = checkNotNull(req.relay)
                key() // The phone installs this key on the VPS before setting the route.
                save(route)
                restart(route)
            }
            HostRelayActions.CLEAR -> {
                clear()
                return HostReply(true)
            }
            HostRelayActions.STATUS -> Unit
            else -> return HostReply(false, "INVALID")
        }
        return HostReply(true, relay = HostRelayStatus(key().publicKey, route(), state))
    }

    /** Starts publishing a saved route after a restart. */
    @Synchronized fun resume() { if (publisher == null) route()?.let(::restart) }

    /** Also retires the login key, so a line the phone could not remove from the VPS matches nothing. */
    @Synchronized fun clear() {
        stop()
        if (Files.exists(routePath, NOFOLLOW_LINKS)) WindowsStorage.deleteRecord(routePath)
        if (Files.exists(keyPath, NOFOLLOW_LINKS)) WindowsStorage.deleteRecord(keyPath)
        active = false
    }

    @Synchronized fun close() = stop()

    private fun restart(route: RelayRoute) {
        stop()
        active = true
        lateinit var next: RelayPublisher
        // A stopped publisher still reports its exit; only the current one owns the state.
        next = RelayPublisher(route, key(), localPort()) { reported -> synchronized(this) { if (publisher === next) state = reported } }
        publisher = next
        Thread({ next.run() }, "dalapp-relay").apply { isDaemon = true }.start()
    }

    private fun stop() {
        publisher?.close()
        publisher = null
        state = RelayState.OFF
    }

    private fun key(): ClientLoginKey {
        if (Files.notExists(keyPath, NOFOLLOW_LINKS)) {
            val bytes = ClientLoginKey.generate().encodeForStorage()
            try { WindowsStorage.writeRecord(keyPath, root, WindowsUserProtection.protect(bytes), replace = false) }
            finally { bytes.fill(0) }
        }
        val bytes = unprotect(keyPath)
        return try { ClientLoginKey.restore(bytes) } finally { bytes.fill(0) }
    }

    private fun save(route: RelayRoute) {
        val bytes = HostWire.json.encodeToString(route).encodeToByteArray()
        WindowsStorage.writeRecord(routePath, root, WindowsUserProtection.protect(bytes), replace = true)
    }

    private fun unprotect(path: Path) = WindowsUserProtection.unprotect(WindowsStorage.readKey(path))
}
