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
// Longer than the image transport's 360s first-byte timeout. No heartbeats or periodic probes.
private const val SILENT_STREAM_MS = 15 * 60_000L

internal class ProxyGateway(private val context: Context, private val node: NetworkNode?) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(MAX_STREAMS * 2 + 4))
    private val server = loopback()
    val address = server.localSocketAddress as InetSocketAddress
    private val capacity = Semaphore(MAX_STREAMS)
    private val clients = mutableSetOf<Socket>()
    private var core: ProxyCore? = null
    private var activeStreams = 0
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

    private suspend fun serve(client: Socket) {
        var remote: Socket? = null
        var admitted = false
        try {
            client.use { local ->
                if (!ownsClient(local)) return
                val firstLine = readRequestLine(local)
                val running = synchronized(this) {
                    if (server.isClosed) return
                    admitted = true
                    activeStreams++
                    idle?.cancel()
                    idle = null
                    core?.takeIf { it.alive } ?: ProxyCore(context, checkNotNull(node)).also { core = it }
                }
                running.connect(firstLine).use { upstream ->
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
            synchronized(this) {
                clients.remove(client)
                remote?.let { clients.remove(it) }
                if (admitted) activeStreams--
                if (admitted && activeStreams == 0 && !server.isClosed && core != null) {
                    idle = scope.launch {
                        delay(RELEASE_DELAY_MS)
                        val retired = synchronized(this@ProxyGateway) {
                            if (isActive && activeStreams == 0) detachCore() else null
                        }
                        retired?.close()
                    }
                }
            }
        }
    }

    private fun detachCore() = core.also { core = null }

    /** IO thread only. Close both directions before waiting for the old process. */
    override fun close() {
        val retired = synchronized(this) {
            server.close()
            scope.cancel()
            clients.forEach { it.close() }
            detachCore()
        }
        retired?.close()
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

    suspend fun run() = coroutineScope {
        val deadline = launch {
            while (isActive) {
                val remaining = SILENT_STREAM_MS - (SystemClock.elapsedRealtime() - lastActivity)
                if (remaining <= 0) { client.close(); remote.close(); break }
                delay(remaining)
            }
        }
        try {
            launch { copy(client, remote) }
            copy(remote, client)
        } finally { deadline.cancel() }
    }

    private fun copy(from: Socket, to: Socket) {
        try {
            val input = from.getInputStream()
            val output = to.getOutputStream()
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
