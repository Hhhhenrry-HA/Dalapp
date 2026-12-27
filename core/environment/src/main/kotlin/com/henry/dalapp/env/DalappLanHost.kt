package com.henry.dalapp.env

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** A lane must preserve its authenticated connection from the public ping to the final reply. */
interface DalappRpcConnection : Closeable {
    fun openSibling(): DalappRpcConnection?
    suspend fun rpc(request: JsonObject, responseTimeoutMs: Long = 120_000L): JsonObject =
        rpc(request, responseTimeoutMs) { start -> start() }
    suspend fun rpc(request: JsonObject, responseTimeoutMs: Long, admit: suspend (suspend () -> Unit) -> Unit): JsonObject
}

class LanIdentityChanged : IOException("Dalapp certificate does not match the paired device")

/** Strict numeric address, no DNS, proxy, redirects or public destinations. */
fun dalappLanAddress(value: String): Inet4Address {
    require(value.length in 7..15)
    val octets = value.split('.')
    require(octets.size == 4)
    val bytes = ByteArray(4) { index ->
        val part = octets[index]
        val number = requireNotNull(part.toIntOrNull())
        require(number in 0..255 && number.toString() == part)
        number.toByte()
    }
    return (InetAddress.getByAddress(bytes) as Inet4Address).also { require(it.isSiteLocalAddress || it.isLoopbackAddress) }
}

fun lanFingerprint(certificate: X509Certificate): String =
    MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02x".format(it) }

/** The QR pin is the only trust anchor; matching a system CA or hostname cannot substitute for it. */
class DalappLanHost(address: String, port: Int, private val fingerprint: String) {
    private val endpoint = InetSocketAddress(dalappLanAddress(address), port)
    init { require(port > 0 && fingerprint.matches(Regex("[0-9a-f]{64}"))) }

    fun openRpc(): DalappRpcConnection = Lane()

    /** Connects and completes the TLS handshake only. False for any failure, including a different certificate. */
    suspend fun presentsPin(): Boolean = withContext(Dispatchers.IO) {
        val lane = Lane()
        try { withTimeoutOrNull(10_000) { lane.handshake() } == true } catch (_: IOException) { false } finally { lane.close() }
    }

    private inner class Lane : DalappRpcConnection {
        private val raw = Socket(Proxy.NO_PROXY)
        private val exchange = Mutex()
        private var bridge: DalappBridge? = null
        override fun openSibling() = if (raw.isClosed) null else openRpc()
        override fun close() = raw.close()

        suspend fun handshake(): Boolean = io { connect(); true }

        private fun connect(): DalappBridge {
            val pin = CertificatePin(fingerprint)
            val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(pin), null) }
            raw.connect(endpoint, 8_000)
            raw.tcpNoDelay = true
            raw.soTimeout = 10_000
            val socket = context.socketFactory.createSocket(raw, endpoint.address.hostAddress, endpoint.port, true) as SSLSocket
            socket.enabledProtocols = socket.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
            try { socket.startHandshake() } catch (failure: SSLException) {
                if (pin.rejected) throw LanIdentityChanged()
                throw failure
            }
            if (!pin.verified) throw LanIdentityChanged()
            socket.soTimeout = 0 // rpc's deadline closes the underlying socket, including a stalled write.
            return DalappBridge(socket.inputStream, socket.outputStream, ::close)
        }

        // Socket reads do not reliably honour Thread.interrupt. Attach cancellation before connecting
        // and keep socket ownership in the calling coroutine until the actual I/O stops.
        private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { close() }
                if (continuation.isActive) continuation.resumeWith(runCatching(block))
            }
        }

        override suspend fun rpc(request: JsonObject, responseTimeoutMs: Long,
            admit: suspend (suspend () -> Unit) -> Unit): JsonObject = exchange.withLock {
            if (raw.isClosed) throw DalappHostOperationUnconfirmed()
            val frame = encodeDalappRpc(request)
            try {
                withTimeoutOrNull(responseTimeoutMs) {
                    val channel = bridge ?: io { connect() }.also { bridge = it }
                    admit { io { channel.send(frame) } }
                    io { channel.receive() }
                } ?: throw DalappHostOperationUnconfirmed()
            } catch (failure: Throwable) {
                close()
                throw failure
            } finally { frame.fill(0) }
        }
    }
}

private class CertificatePin(private val expected: String) : X509TrustManager {
    @Volatile var rejected = false
        private set
    @Volatile var verified = false
        private set
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String): Nothing = throw CertificateException()
    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        val leaf = chain.singleOrNull()
        if (leaf == null || lanFingerprint(leaf) != expected) {
            rejected = true
            throw CertificateException("Unexpected Dalapp certificate")
        }
        leaf.checkValidity()
        verified = true
    }
}
