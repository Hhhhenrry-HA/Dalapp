package com.henry.dalapp.storage

import com.henry.dalapp.env.DalappLanHost
import com.henry.dalapp.env.DalappRpcConnection
import com.henry.dalapp.env.RelayTunnel
import com.henry.dalapp.env.SshEnvironmentConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.io.IOException

/** A Windows host reachable away from home through the owner's paired VPS. */
@Serializable
internal data class PairingRelay(val vpsId: String, val listenPort: Int)

/**
 * Direct LAN first, then the VPS relay; [preferRelay] reverses the order for a while after the
 * relay was needed. The route is chosen on the first exchange, which is always the public ping,
 * and only while nothing has been written: a request is never sent twice.
 * Both routes end in the same pinned TLS session with the host.
 */
internal class RoutedLanConnection(
    private val direct: () -> DalappRpcConnection,
    private val relay: (suspend () -> DalappRpcConnection)?,
    private val preferRelay: () -> Boolean,
    private val chosen: (relayed: Boolean) -> Unit,
) : DalappRpcConnection {
    private val route = Mutex()
    @Volatile private var current: DalappRpcConnection? = null
    @Volatile private var closed = false
    @Volatile private var relayed = false

    /** [chosen] records the working route, so [preferRelay] starts a sibling on it. */
    override fun openSibling(): DalappRpcConnection? =
        if (closed) null else RoutedLanConnection(direct, relay, preferRelay, chosen)

    override suspend fun rpc(request: JsonObject, responseTimeoutMs: Long,
        admit: suspend (suspend () -> Unit) -> Unit): JsonObject = route.withLock {
        current?.let { open ->
            if (relayed && !preferRelay()) comeHome(open)
            return@withLock checkNotNull(current).rpc(request, responseTimeoutMs, admit)
        }
        if (closed) throw IOException("Closed connection")
        val order = when {
            relay == null -> listOf(false)
            preferRelay() -> listOf(true, false)
            else -> listOf(false, true)
        }
        var directFailure: Throwable? = null
        var relayFailure: Throwable? = null
        for (viaRelay in order) {
            var written = false
            val connection = try { if (viaRelay) checkNotNull(relay)() else direct() }
            catch (e: CancellationException) { throw e }
            catch (e: IOException) {
                if (viaRelay) relayFailure = e else directFailure = e
                continue
            }
            current = connection
            if (closed) connection.close()
            try {
                val reply = connection.rpc(request, responseTimeoutMs) { start -> written = true; admit(start) }
                relayed = viaRelay
                chosen(viaRelay)
                return@withLock reply
            } catch (e: Throwable) {
                current = null
                connection.close()
                if (written || e !is IOException) throw e
                if (viaRelay) relayFailure = e else directFailure = e
            }
        }
        // The direct failure says more: it carries a changed certificate on the home network.
        throw directFailure ?: relayFailure ?: IOException("No route to device")
    }

    /**
     * Between requests only: the previous exchange finished and this one is not written yet.
     * The host expects a public ping first on every connection; the pin proves it is the same host.
     */
    private suspend fun comeHome(relayedConnection: DalappRpcConnection) {
        // A failed probe keeps the relay preferred again, so later requests do not each wait on it;
        // the fleet's home-network check clears the preference after the next confirmed sighting.
        val home = try { direct() } catch (e: IOException) { chosen(true); return }
        try {
            home.rpc(kotlinx.serialization.json.buildJsonObject { put("action", kotlinx.serialization.json.JsonPrimitive("ping")) }, 30_000L)
        } catch (e: CancellationException) { home.close(); throw e }
        catch (e: IOException) { home.close(); chosen(true); return }
        current = home
        relayed = false
        chosen(false)
        relayedConnection.close()
    }

    override fun close() {
        closed = true
        current?.close()
    }
}

/**
 * Phone-side SSH tunnels to relay ports on paired VPSes. Kept while relayed connections are open
 * and closed after five idle minutes, when the relay is turned off, or when the VPS login changes.
 */
internal class RelayTunnels(private val scope: CoroutineScope) {
    private class Entry(val tunnel: RelayTunnel) {
        var users = 0
        var lastUse = System.nanoTime()
        var sweeper: Job? = null
    }
    private val opening = Mutex()
    private val entries = mutableMapOf<Pair<String, Int>, Entry>()

    /** A pinned connection to the host's TLS listener through [config]'s VPS. */
    suspend fun connect(config: SshEnvironmentConfig, listenPort: Int, fingerprint: String): DalappRpcConnection {
        val key = config.id to listenPort
        val entry = opening.withLock {
            synchronized(entries) { entries[key]?.takeIf { it.tunnel.connected } }
                ?: withContext(Dispatchers.IO) { RelayTunnel(config, listenPort) }.let { tunnel ->
                    Entry(tunnel).also { fresh ->
                        val stale = synchronized(entries) { entries.put(key, fresh) }
                        stale?.let { it.sweeper?.cancel(); it.tunnel.close() }
                        fresh.sweeper = scope.launch { sweep(key, fresh) }
                    }
                }
        }
        val lane = synchronized(entries) {
            entry.users++
            entry.lastUse = System.nanoTime()
            try { DalappLanHost("127.0.0.1", entry.tunnel.localPort, fingerprint).openRpc() }
            catch (e: Throwable) { entry.users--; throw e }
        }
        return object : DalappRpcConnection by lane {
            private var released = false
            override fun openSibling(): DalappRpcConnection? = null
            override fun close() {
                try { lane.close() } finally {
                    synchronized(entries) {
                        if (!released) { released = true; entry.users--; entry.lastUse = System.nanoTime() }
                    }
                }
            }
        }
    }

    private suspend fun sweep(key: Pair<String, Int>, entry: Entry) {
        while (true) {
            delay(60_000)
            val idle = synchronized(entries) {
                val expired = entry.users == 0 && System.nanoTime() - entry.lastUse > 300_000_000_000L
                if ((expired || !entry.tunnel.connected) && entries[key] === entry) entries.remove(key)
                expired || entries[key] !== entry
            }
            if (idle) { entry.tunnel.close(); return }
        }
    }

    /** Closes tunnels through [vpsId], or all of them. Open relayed connections fail and reconcile. */
    fun close(vpsId: String? = null) {
        val removed = synchronized(entries) {
            entries.filterKeys { vpsId == null || it.first == vpsId }.also { gone -> gone.keys.forEach(entries::remove) }.values
        }
        removed.forEach { it.sweeper?.cancel(); it.tunnel.close() }
    }
}
