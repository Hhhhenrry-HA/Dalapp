package com.henry.dalapp.server

import com.henry.dalapp.env.DalappRpcLimits
import com.henry.dalapp.env.LanBeaconResponder
import com.henry.dalapp.env.readDalappFrame
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.LanInvite
import com.henry.dalapp.host.LocalPairing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit.SECONDS
import javax.net.ssl.SSLSocket

/** Windows only. Bind a private interface, never a wildcard. An unpaired daemon does not listen
 * until the current user displays a code. A paired daemon reconnects independently of the window. */
internal class WindowsLan(
    private val root: Path,
    private val selected: () -> Pair<String, Inet4Address>? = { windowsLanAddress()?.let { it.hostAddress to it } },
    private val clock: () -> Long = System::nanoTime,
) : PhoneListener {
    private lateinit var scope: CoroutineScope
    private lateinit var engine: ServerEngine
    private var identity: WindowsLanIdentity? = null
    private var offer: LanInvite? = null
    private var expires = 0L
    private var closed = false
    private val listeners = mutableMapOf<String, ServerSocket>()
    /** Paired only: lets a paired device find this host again after its address changed. */
    private val beacons = mutableMapOf<String, LanBeaconResponder>()
    private val slots = Semaphore(12)
    private val port get() = 35000 + Math.floorMod(engine.serverId.hashCode(), 12000)
    private val relay = WindowsRelay(root) { port }

    override fun start(scope: CoroutineScope, engine: ServerEngine) {
        this.scope = scope
        this.engine = engine
        scope.launch {
            var failed = false
            while (isActive) {
                try {
                    synchronized(this@WindowsLan) {
                        if (!closed) try {
                            // An unpaired host has no owner who could reach it through the relay; a route saved
                            // before the pairing was lost must not resume for the next owner.
                            if (engine.paired) relay.resume() else relay.clear()
                        } catch (e: IOException) {
                            if (!failed) System.err.println("Dalapp relay unavailable (${e.javaClass.simpleName}).")
                        }
                        if (!closed && (engine.paired || offer != null || listeners.isNotEmpty())) reconcile(selected())
                    }
                    failed = false
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    // A LAN problem must not suspend local tasks, or expose private network details in logs.
                    if (!failed) System.err.println("Dalapp LAN listener unavailable (${e.javaClass.simpleName}).")
                    failed = true
                }
                delay(5_000)
            }
        }
    }

    /** Empty address only observes. Only the pipe may replace the current code, never a remote ping. */
    @Synchronized override fun pairing(address: String): LocalPairing {
        check(!closed)
        // The paired listener manages its own lifecycle. A missing adapter or bind failure must
        // never prevent an already paired owner from opening the local window offline.
        if (engine.paired) return LocalPairing(true, listeners.keys.filter { it != LOOPBACK })
        val network = selected()
        if (address.isNotEmpty() && address == network?.first) {
            val fingerprint = credentials().fingerprint
            offer = LanInvite(address, port, engine.serverId, fingerprint, UUID.randomUUID().toString())
            expires = clock() + SECONDS.toNanos(120)
        }
        // The network can change between the window's observation and issue requests.
        reconcile(network)
        val current = offer
        return LocalPairing(false, listOfNotNull(network?.first), current?.encode(),
            if (current == null) 0 else (SECONDS.convert((expires - clock()).coerceAtLeast(0), java.util.concurrent.TimeUnit.NANOSECONDS) + 1).toInt())
    }

    @Synchronized override fun consume(code: String): Boolean {
        val current = offer ?: return false
        if (closed || listeners[current.address]?.isClosed != false || expires - clock() <= 0 || !validUuid(code) ||
            !MessageDigest.isEqual(code.encodeToByteArray(), current.code.encodeToByteArray())) return false
        // Even a previously accepted socket must not redeem an old code between network polls.
        offer = null
        return selected()?.first == current.address && expires - clock() > 0
    }

    /** The phone authorized this host on its VPS first; publishing starts from the saved route. */
    @Synchronized override fun relay(req: HostRequest): HostReply {
        if (closed || !engine.paired) return HostReply(false, "AUTH")
        return try {
            relay.request(req).also { reconcile(selected()) }
        } catch (e: Exception) { HostReply(false, "UNAVAILABLE") }
    }

    private fun credentials() = identity ?: WindowsLanIdentity.open(root, engine.serverId, engine.paired).also { identity = it }

    private fun reconcile(network: Pair<String, Inet4Address>?) {
        if (engine.paired || expires - clock() <= 0 || offer?.address != network?.first) offer = null
        val wanted = buildMap {
            if (network != null && (engine.paired || offer != null)) put(network.first, network.second)
            // Only SSH relay forwarding needs a second, loopback-only listener.
            if (engine.paired && relay.active) put(LOOPBACK, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)) as Inet4Address)
        }
        listeners.keys.toList().forEach { address ->
            if (address !in wanted || listeners.getValue(address).isClosed) listeners.remove(address)?.close()
        }
        beacons.keys.toList().forEach { address ->
            if (address !in listeners || !engine.paired) beacons.remove(address)?.close()
        }
        var unavailable: IOException? = null
        for ((address, ip) in wanted) if (address !in listeners) {
            val tls = credentials()
            val server = ServerSocket()
            try {
                server.bind(InetSocketAddress(ip, port), 12)
            } catch (e: IOException) {
                server.close()
                unavailable = e
                continue
            }
            listeners[address] = server
            scope.launch {
                server.use {
                    while (isActive) {
                        val client = try { server.accept() } catch (e: IOException) {
                            if (!server.isClosed) System.err.println("Dalapp LAN accept failed (${e.javaClass.simpleName}).")
                            break
                        }
                        if (!(client.inetAddress.isSiteLocalAddress || ip.isLoopbackAddress && client.inetAddress.isLoopbackAddress) || !slots.tryAcquire()) {
                            client.close()
                            continue
                        }
                        scope.launch {
                            try { serve(client, tls) }
                            catch (_: IOException) { /* No retry: the phone must reconcile unconfirmed operations. */ }
                        }.invokeOnCompletion { try { client.close() } finally { slots.release() } }
                    }
                }
            }
        }
        if (unavailable != null && listeners.isEmpty()) {
            offer = null
            throw unavailable
        }
        if (engine.paired) for (address in listeners.keys) if (address != LOOPBACK && address !in beacons) {
            val responder = try { LanBeaconResponder(wanted.getValue(address), port, engine.serverId) }
                catch (_: IOException) { continue } // Rediscovery is optional; the TLS listener still serves.
            beacons[address] = responder
            scope.launch(kotlinx.coroutines.Dispatchers.IO) { responder.use { it.serve() } }
        }
    }

    private suspend fun serve(raw: Socket, identity: WindowsLanIdentity) {
        raw.tcpNoDelay = true
        val tls = raw.io(10_000) {
            val socket = identity.context.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
            socket.useClientMode = false
            socket.enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2")
            socket.startHandshake()
            socket
        } ?: return
        // Every lane starts with one public ping. Require authentication on all subsequent frames.
        var first = true
        var authenticated = false
        while (true) {
            val line = raw.io(if (authenticated) 90_000 else 10_000) {
                readDalappFrame(tls.inputStream, if (first || !engine.paired) 8192 else DalappRpcLimits.MAX_REQUEST_BYTES)?.toByteArray()
            } ?: return
            val reply = dispatch(engine, line, HostPeer.LAN_PHONE, expectPing = first) { authenticated = true }
            raw.io(30_000) { respond(tls.outputStream, reply) } ?: return
            if (reply.error == "AUTH" || reply.error == "PAIR_CODE" || !authenticated && !reply.ok) return
            first = false
        }
    }

    @Synchronized override fun close() {
        closed = true
        offer = null
        listeners.values.forEach { it.close() }
        listeners.clear()
        beacons.values.forEach { it.close() }
        beacons.clear()
        relay.close()
    }
}

private suspend fun <T> Socket.io(timeout: Long, block: () -> T): T? = withTimeoutOrNull(timeout) {
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { close() }
        if (continuation.isActive) continuation.resumeWith(runCatching(block))
    }
}

private const val LOOPBACK = "127.0.0.1"
