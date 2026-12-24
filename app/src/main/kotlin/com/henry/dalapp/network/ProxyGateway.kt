package com.henry.dalapp.network

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.Semaphore

private const val MAX_STREAMS = 64
private const val RELEASE_DELAY_MS = 60_000L
private const val DIRECT_DIAL_BUDGET_MS = 9_000
// Longer than the image transport's 360s first-byte timeout. No heartbeats or periodic probes.
private const val SILENT_STREAM_MS = 15 * 60_000L

internal class ProxyGateway(
    private val context: Context,
    initial: NetworkNode?,
    rules: Lazy<ChinaRules?>?,
    private val learn: suspend (ProxyGateway, NetworkNode, Boolean) -> Boolean,
) : Closeable {
    private val domestic = rules?.let { DomesticDns() }
    val split = rules?.let { DomesticRoute(it, checkNotNull(domestic)) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(MAX_STREAMS * 2 + 4))
    private val flight = RealityFlight(scope)
    private val server = loopback()
    val address = server.localSocketAddress as InetSocketAddress
    private val capacity = Semaphore(MAX_STREAMS)
    private val clients = mutableSetOf<Socket>()
    @Volatile private var node = initial
    val startupMillis get() = if (node?.let(::needsRealityProbe) == true) RealityProbe.STARTUP_MS else 0

    /** No I/O besides the lazy rule asset load; resolving and probing stay in serve(). */
    fun directSetupMillis(host: String): Int? = split?.needsDomesticDns(host)?.let { needsDns ->
        DIRECT_DIAL_BUDGET_MS + if (needsDns) DOMESTIC_DNS_BUDGET_MS else 0
    }

    private var core: ProxyCore? = null
    // Retuned processes own their existing streams but never receive another one.
    private val streams = mutableMapOf<ProxyCore, Int>()
    private var idle: Job? = null

    init {
        scope.launch {
            while (isActive) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                if (node == null || !capacity.tryAcquire()) { socket.close(); continue }
                synchronized(this@ProxyGateway) {
                    if (server.isClosed) socket.close() else {
                        clients.add(socket)
                        launch { serve(socket) }
                    }
                }
            }
        }
    }

    /** A manual retry may race first use. Recheck the mode after joining, not just at dispatch. */
    suspend fun negotiate(expected: NetworkNode): Boolean? = flight.join {
        val snapshot = node ?: return@join null
        if (snapshot.id != expected.id || !canLearnRealityPq(snapshot)) return@join null
        if (snapshot.realityPq != expected.realityPq) return@join snapshot.realityPq
        val mode = RealityProbe.probe(context, snapshot) ?: return@join null
        currentCoroutineContext().ensureActive()
        if (learn(this, snapshot, mode)) mode else null
    }

    /** Remove the previous CLI from admission immediately. Existing tunnels still own their CLI. */
    fun retune(updated: NetworkNode) {
        val retired = synchronized(this) {
            if (server.isClosed || node?.id != updated.id || node?.realityPq == updated.realityPq) return
            node = updated
            idle?.cancel()
            idle = null
            detachCore()?.takeUnless { it in streams }
        }
        retired?.close()
    }

    private suspend fun serve(client: Socket) {
        var remote: Socket? = null
        var admitted: ProxyCore? = null
        try {
            client.use { local ->
                if (!ownsClient(local)) return
                val firstLine = readRequestLine(local)
                val target = if (split != null) GatewayTarget.parse(firstLine) else null
                if (target != null && split != null) {
                    val origin = NetworkRoute.pinnedOrigin(address, local.remoteSocketAddress)
                    val direct = split.addresses(target.host, origin)
                    if (direct != null) {
                        serveDirect(local, target, direct)
                        return
                    }
                }
                // A failed check does not authorize another outbound. Try this node's original
                // settings once: the destination may work even if the test site is unreachable.
                node?.takeIf(::needsRealityProbe)?.let { expected ->
                    withTimeoutOrNull(RealityProbe.STARTUP_MS.toLong()) { negotiate(expected) }
                }
                currentCoroutineContext().ensureActive()
                val running = synchronized(this) {
                    if (server.isClosed) return
                    idle?.cancel()
                    idle = null
                    val selected = core?.takeIf { it.alive } ?: run {
                        detachCore()?.takeUnless { it in streams }?.close()
                        ProxyCore(context, checkNotNull(node)).also { core = it }
                    }
                    streams[selected] = streams.getOrDefault(selected, 0) + 1
                    admitted = selected
                    selected
                }
                val request = if (split != null && target?.tunnel != true) firstLine + singleRequest else firstLine
                running.connect(request).use { upstream ->
                    remote = upstream
                    synchronized(this) {
                        if (server.isClosed) return
                        clients.add(upstream)
                    }
                    Relay(local, upstream).run()
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            // Fail the original transport; never retry a payload or log its URL/credentials.
            if (e !is IOException) android.util.Log.w("Dalapp", "Proxy transport: ${e.javaClass.simpleName}")
        } finally {
            capacity.release()
            val retired = synchronized(this) {
                clients.remove(client)
                remote?.let { clients.remove(it) }
                admitted?.let(::release)
            }
            retired?.close()
        }
    }

    private suspend fun serveDirect(client: Socket, target: GatewayTarget, addresses: List<InetAddress>) {
        currentCoroutineContext().ensureActive()
        val input = client.getInputStream().buffered()
        client.soTimeout = 10_000
        val head = target.directHead(input)
        client.soTimeout = 0
        // Give both families a chance without multiplying the deadline by a large RRset.
        val candidates = addresses.distinctBy { it.address.size } + addresses
        val deadline = SystemClock.elapsedRealtime() + DIRECT_DIAL_BUDGET_MS
        for (ip in candidates.distinct().take(4)) {
            currentCoroutineContext().ensureActive()
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            java.net.Socket(java.net.Proxy.NO_PROXY).use { upstream ->
                synchronized(this) {
                    if (server.isClosed) throw IOException()
                    clients.add(upstream)
                }
                try {
                    try {
                        val timeout = if (addresses.size == 1) remaining else minOf(remaining, 3_000L)
                        upstream.connect(InetSocketAddress(ip, target.port), timeout.toInt())
                    } catch (_: IOException) { return@use }
                    currentCoroutineContext().ensureActive()
                    if (head == null) client.getOutputStream().write(tunnelReady)
                    else upstream.getOutputStream().write(head.bytes)
                    Relay(client, upstream).run(input, head?.bodySize)
                    return
                } finally {
                    synchronized(this) { clients.remove(upstream) }
                }
            }
        }
        throw IOException()
    }

    /** Under the gateway monitor. Only the returned, unused process may be closed by the caller. */
    private fun release(running: ProxyCore): ProxyCore? {
        val remaining = streams.getValue(running) - 1
        if (remaining > 0) {
            streams[running] = remaining
            return null
        }
        streams.remove(running)
        if (running !== core || server.isClosed) return running
        idle = scope.launch {
            delay(RELEASE_DELAY_MS)
            val retired = synchronized(this@ProxyGateway) {
                if (isActive && core === running && running !in streams) detachCore() else null
            }
            retired?.close()
        }
        return null
    }

    private fun detachCore() = core.also { core = null }

    /** IO thread only. Close both directions before waiting for the old process. */
    override fun close() {
        val retired = synchronized(this) {
            server.close()
            scope.cancel()
            clients.forEach { it.close() }
            streams.keys.toSet() + listOfNotNull(detachCore())
        }
        domestic?.close()
        retired.forEach { it.close() }
    }
}

private fun readRequestLine(client: Socket): ByteArray {
    client.soTimeout = 10_000
    val input = client.getInputStream()
    val line = ByteArrayOutputStream()
    while (line.size() < 16_384) {
        val byte = input.read()
        if (byte < 0) throw IOException()
        line.write(byte)
        if (byte == 10) {
            if (!line.toString("ISO-8859-1").matches(Regex("[A-Z]+ [^\\r\\n ]+ HTTP/1\\.[01]\\r\\n"))) throw IOException()
            client.soTimeout = 0
            return line.toByteArray()
        }
    }
    throw IOException()
}

private class Relay(private val client: Socket, private val remote: Socket) {
    @Volatile private var lastActivity = SystemClock.elapsedRealtime()

    suspend fun run(input: java.io.InputStream = client.getInputStream(), bodySize: Long? = null) = coroutineScope {
        val deadline = launch {
            while (isActive) {
                val remaining = SILENT_STREAM_MS - (SystemClock.elapsedRealtime() - lastActivity)
                if (remaining <= 0) { client.close(); remote.close(); break }
                delay(remaining)
            }
        }
        try {
            launch { copy(client, remote, input, bodySize) }
            copy(remote, client, remote.getInputStream())
        } finally { deadline.cancel() }
    }

    private fun copy(from: Socket, to: Socket, input: java.io.InputStream, bodySize: Long? = null) {
        try {
            val output = to.getOutputStream()
            if (bodySize != null) {
                copyHttpBody(bodySize, input, output) { lastActivity = SystemClock.elapsedRealtime() }
                input.read() // Wait for close/cancel or refuse a second request without forwarding it.
                return
            }
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val size = input.read(buffer)
                if (size < 0) return
                lastActivity = SystemClock.elapsedRealtime()
                output.write(buffer, 0, size)
            }
        } finally { from.close(); to.close() }
    }
}

private val random = SecureRandom()
internal fun loopback(): ServerSocket {
    val ip = ByteArray(4).also { random.nextBytes(it); it[0] = 127 }
    return ServerSocket(0, MAX_STREAMS, InetAddress.getByAddress(ip))
}
