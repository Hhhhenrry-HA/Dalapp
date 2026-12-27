package com.henry.dalapp.storage

import com.henry.dalapp.env.DalappRpcLimits
import com.henry.dalapp.env.readDalappFrame
import com.henry.dalapp.host.ClientActions
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostWire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit.NANOSECONDS
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/** Owns a bound socket and all accepted lanes. Plain JVM code; Android only selects the address and identity. */
internal class PhoneLanListener(
    parent: CoroutineScope,
    private val server: ServerSocket,
    private val tlsContext: SSLContext,
    private val serverId: String,
    private val isPeerAllowed: (InetAddress) -> Boolean,
    private val isAddressAvailable: () -> Boolean,
    private val dispatch: suspend (HostRequest) -> HostReply,
    private val onFailure: () -> Unit,
) : AutoCloseable {
    private val lifetime = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + lifetime + Dispatchers.IO)
    private val lock = Any()
    private val clients = mutableSetOf<Socket>()
    private var stopped = false

    fun start() {
        scope.launch {
            try {
                while (isActive) {
                    suspendCancellableCoroutine<Unit> { continuation ->
                        continuation.invokeOnCancellation { server.disconnect() }
                        if (continuation.isActive) continuation.resumeWith(runCatching { accept(server.accept()) })
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                stop(failed = true)
            } finally {
                close()
            }
        }.invokeOnCompletion { close() } // Also close if the parent cancelled before the accept job ran.
        scope.launch {
            while (isActive) {
                delay(ADDRESS_CHECK_MS)
                val available = try { isAddressAvailable() } catch (_: Exception) { false }
                if (!available) {
                    stop(failed = true)
                    return@launch
                }
            }
        }
    }

    private fun accept(raw: Socket) {
        synchronized(lock) {
            if (stopped || clients.size >= MAX_CONNECTIONS || !isPeerAllowed(raw.inetAddress)) {
                raw.disconnect()
                return
            }
            clients.add(raw)
        }
        scope.launch {
            try { withTimeoutOrNull(LIFETIME_MS) { serve(raw) } }
            catch (_: IOException) { /* One peer lost its lane. Never retry a dispatch. */ }
        }.invokeOnCompletion {
            raw.disconnect()
            synchronized(lock) { clients.remove(raw) }
        }
    }

    private suspend fun serve(raw: Socket) {
        val started = System.nanoTime()
        raw.tcpNoDelay = true
        val tls = tlsContext.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
        try {
            raw.io(HANDSHAKE_MS) {
                tls.useClientMode = false
                tls.enabledProtocols = tls.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
                tls.startHandshake()
            } ?: return
            val input = tls.inputStream
            val output = tls.outputStream
            var first = true
            var authenticated = false
            var challenged = false
            while (true) {
                val readMs = if (authenticated) IDLE_MS else {
                    val left = PRE_AUTH_MS - NANOSECONDS.toMillis(System.nanoTime() - started)
                    if (left <= 0) return
                    minOf(HANDSHAKE_MS, left)
                }
                val limit = if (authenticated || challenged) DalappRpcLimits.MAX_REQUEST_BYTES else PRE_AUTH_BYTES
                val line = raw.io(readMs) { readDalappFrame(input, limit)?.toByteArray() } ?: return
                val exchange = try { exchange(line, first) } finally { line.fill(0) }
                val keep = raw.io(WRITE_MS) {
                    val bytes = encodeReply(exchange.reply)
                    try {
                        output.write(bytes ?: TOO_LARGE_REPLY)
                        output.write('\n'.code)
                        output.flush()
                    } finally { bytes?.fill(0) }
                    bytes != null && exchange.reply.ok
                } ?: return
                if (!keep) return
                first = false
                challenged = exchange.action == ClientActions.CHALLENGE
                if (exchange.authenticated) authenticated = true
            }
        } finally {
            raw.disconnect()
            tls.disconnect()
        }
    }

    private data class Exchange(val reply: HostReply, val action: String = "", val authenticated: Boolean = false)

    private suspend fun exchange(line: ByteArray, first: Boolean): Exchange {
        val request = try {
            val text = line.decodeToString(throwOnInvalidSequence = true)
            if (!hasBoundedNesting(text)) return Exchange(HostReply(false, error = "INVALID"))
            val raw = HostWire.json.parseToJsonElement(text) as? JsonObject
                ?: return Exchange(HostReply(false, error = "INVALID"))
            if ((raw["action"] == JsonPrimitive("ping")) != first) return Exchange(HostReply(false, error = "INVALID"))
            val version = raw["version"]
            if ((!first || version != null) && version != JsonPrimitive(HostWire.VERSION)) {
                return Exchange(HostReply(false, error = "UNSUPPORTED"))
            }
            // Keep strict HostWire decoding: there is no transport tag field to add or remove.
            HostWire.json.decodeFromJsonElement(HostRequest.serializer(), raw)
        } catch (_: IllegalArgumentException) {
            return Exchange(HostReply(false, error = "INVALID"))
        } catch (_: CharacterCodingException) {
            return Exchange(HostReply(false, error = "INVALID"))
        }
        if (first) return Exchange(HostReply(true, serverId = serverId))
        val isJoin = request.action == ClientActions.JOIN
        val isChallenge = request.action == ClientActions.CHALLENGE
        if (request.token.isNotEmpty() || request.serverId != serverId || request.action in ClientActions.management ||
            (if (isChallenge) request.proof != null else request.proof == null)) {
            return Exchange(HostReply(false, error = "AUTH"))
        }
        val reply = try {
            // A timeout may follow a committed operation; close the lane as unconfirmed.
            withTimeout(DISPATCH_MS) { dispatch(request) }
        } catch (cancel: CancellationException) { throw cancel }
          catch (_: Exception) { HostReply(false, error = "INTERNAL") }
        if (reply.ok && reply.serverId.isNotEmpty() && reply.serverId != serverId) {
            return Exchange(HostReply(false, error = "INTERNAL"))
        }
        return Exchange(reply.copy(version = HostWire.VERSION, serverId = if (reply.ok) serverId else ""),
            request.action, reply.ok && !isChallenge && !isJoin)
    }

    private fun encodeReply(reply: HostReply): ByteArray? {
        val encoded = HostWire.json.encodeToString(HostReply.serializer(), reply)
        if (encoded.length > DalappRpcLimits.MAX_REPLY_BYTES) return null
        val bytes = encoded.encodeToByteArray()
        if (bytes.size <= DalappRpcLimits.MAX_REPLY_BYTES) return bytes
        bytes.fill(0)
        return null
    }

    override fun close() = stop(failed = false)

    private fun stop(failed: Boolean) {
        val notify = synchronized(lock) {
            if (stopped) return
            stopped = true
            server.disconnect()
            clients.forEach { it.disconnect() }
            clients.clear()
            failed && lifetime.isActive
        }
        lifetime.cancel()
        if (notify) onFailure()
    }

    companion object {
        const val MAX_CONNECTIONS = 8
        private const val PRE_AUTH_BYTES = 8192
        private const val ADDRESS_CHECK_MS = 5_000L
        private const val HANDSHAKE_MS = 10_000L
        private const val PRE_AUTH_MS = 30_000L
        private const val IDLE_MS = 90_000L
        private const val DISPATCH_MS = 30_000L
        private const val WRITE_MS = 30_000L
        private const val LIFETIME_MS = 15 * 60_000L
        private val TOO_LARGE_REPLY = HostWire.json.encodeToString(HostReply.serializer(),
            HostReply(false, error = "RESPONSE_TOO_LARGE")).encodeToByteArray()
    }
}

// Closing the raw socket on timeout/cancellation also interrupts TLS reads, slow-drip frames and writes.
private suspend fun <T> Socket.io(timeout: Long, block: () -> T): T? = withTimeoutOrNull(timeout) {
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { disconnect() }
        if (continuation.isActive) continuation.resumeWith(runCatching(block))
    }
}

private fun Closeable.disconnect() {
    try { close() } catch (_: IOException) { /* Already retiring this socket. */ }
}

// Limit nesting before constructing a JSON tree from an untrusted frame; braces in strings are data.
private fun hasBoundedNesting(text: String): Boolean {
    var depth = 0
    var quoted = false
    var escaped = false
    for (char in text) {
        if (quoted) {
            if (escaped) escaped = false
            else if (char == '\\') escaped = true
            else if (char == '"') quoted = false
        } else when (char) {
            '"' -> quoted = true
            '{', '[' -> if (++depth > 64) return false
            '}', ']' -> if (--depth < 0) return false
        }
    }
    return depth == 0 && !quoted
}
