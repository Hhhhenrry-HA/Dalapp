package com.henry.dalapp.mobile

import android.content.Context
import com.henry.dalapp.contract.resident.WireSshLogin
import com.henry.dalapp.contract.resident.WireSshOutcome
import com.henry.dalapp.contract.resident.WireSshSetup
import com.henry.dalapp.network.AndroidProxy
import com.jcraft.jsch.*
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Proxy as NetworkProxy
import java.net.Socket
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import com.henry.dalapp.contract.resident.WireTransportRoute

/** Authentication checks close the session before opening any remote channel. */
internal interface AndroidSsh : Closeable {
    fun prepare(settings: ByteArray): Boolean
    fun connect(settings: ByteArray, command: ByteArray?): ByteArray
    fun write(frame: ByteArray)
    fun poll(): ByteArray?
}

internal class JschChannel(private val context: Context?) : AndroidSsh {
    private val client = JSch()
    private var session: Session? = null
    private var channel: Channel? = null
    private var directSocket: Socket? = null
    private var gatewayProxy: com.jcraft.jsch.Proxy? = null
    private var lease: AndroidProxy.Lease? = null
    private lateinit var input: InputStream
    private lateinit var output: OutputStream

    private fun connectPinned(pins: List<String>, port: Int): Socket {
        val deadline = android.os.SystemClock.elapsedRealtime() + 15_000L
        for ((index, pin) in pins.withIndex()) {
            val remaining = deadline - android.os.SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            val timeout = (remaining / (pins.size - index)).toInt().coerceAtLeast(1)
            val socket = Socket(NetworkProxy.NO_PROXY)
            try {
                socket.connect(InetSocketAddress(pin, port), timeout)
                return socket
            } catch (failure: IOException) {
                socket.close()
                if (index == pins.lastIndex) throw failure
            }
        }
        throw java.net.SocketTimeoutException()
    }

    private fun Session.route(route: WireTransportRoute?, destination: String, destinationPort: Int) {
        fun proxy(value: com.jcraft.jsch.Proxy) {
            gatewayProxy = value
            setProxy(value)
        }
        when (route) {
            is WireTransportRoute.Socks -> proxy(ProxySOCKS5(route.config.server, route.config.port))
            is WireTransportRoute.Http -> {
                val server = route.config
                proxy(ProxyHTTP(server.server, server.port).apply {
                    if (server.username != null || server.password != null) {
                        setUserPasswd(server.username.orEmpty(), server.password.orEmpty())
                    }
                })
            }
            is WireTransportRoute.Core -> {
                val gateway = AndroidProxy.acquire(checkNotNull(context), route) {
                    Thread.currentThread().isInterrupted
                }
                lease = gateway
                proxy(ProxyHTTP(gateway.address.hostString, gateway.address.port).apply {
                    setUserPasswd("app", gateway.password)
                })
            }
            null, is WireTransportRoute.Direct -> {
                // Own the underlying socket even for a plain host or a literal IP.
                // A blocked channel write cannot be cancelled by disconnecting SSH first.
                val pins = (route as? WireTransportRoute.Direct)?.addresses ?: listOf(destination)
                val connected = connectPinned(pins, destinationPort)
                directSocket = connected
                setSocketFactory(object : SocketFactory {
                    override fun createSocket(host: String, port: Int): Socket = connected
                    override fun getInputStream(socket: Socket) = socket.getInputStream()
                    override fun getOutputStream(socket: Socket) = socket.getOutputStream()
                })
            }
            is WireTransportRoute.SystemHttp, is WireTransportRoute.SystemDirect -> throw IOException()
        }
    }

    // Only prepare the approved transport. Account credentials arrive after
    // Rust rechecks cancellation and the active route.
    override fun prepare(settings: ByteArray): Boolean {
        val setup = try { WireSshSetup.read(settings.json()) } finally { settings.fill(0) }
        val link = client.getSession(setup.user, setup.host, setup.port)
        session = link
        return try {
            if (Thread.currentThread().isInterrupted) return false
            link.route(setup.route, setup.host, setup.port)
            !Thread.currentThread().isInterrupted
        } catch (_: IOException) {
            false
        }
    }

    override fun connect(settings: ByteArray, command: ByteArray?): ByteArray {
        val login = try { WireSshLogin.read(settings.json()) } finally { settings.fill(0) }
        val expected = login.pin
        var observed: String? = null
        client.setHostKeyRepository(object : HostKeyRepository by client.hostKeyRepository {
            override fun check(host: String, key: ByteArray): Int {
                val digest = MessageDigest.getInstance("SHA-256").digest(key)
                observed = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
                return if (expected == observed) HostKeyRepository.OK else HostKeyRepository.CHANGED
            }
        })
        fun status(outcome: WireSshOutcome) = outcome.wire().toString().encodeToByteArray()
        val link = checkNotNull(session)
        link.serverAliveInterval = 12_000
        link.serverAliveCountMax = 4
        link.setConfig("StrictHostKeyChecking", "yes")
        link.setConfig("NumberOfPasswordPrompts", "1")
        if (expected.isNotEmpty()) {
            val password = login.password.encodeToByteArray()
            val key = login.private_key.encodeToByteArray()
            try {
                if (key.isEmpty()) {
                    link.setConfig("PreferredAuthentications", "keyboard-interactive,password")
                    link.setPassword(password.copyOf())
                } else {
                    link.setConfig("PreferredAuthentications", "publickey")
                    try { client.addIdentity("login", key, null, password.takeIf { it.isNotEmpty() }) }
                    catch (_: JSchException) { return status(WireSshOutcome.Key) }
                }
            } finally { password.fill(0); key.fill(0) }
        }
        if (Thread.currentThread().isInterrupted) return status(WireSshOutcome.Connection)
        try { link.connect(15000) }
        catch (failure: JSchException) {
            val seen = observed
            return status(when {
                seen == null -> WireSshOutcome.Connection
                expected.isEmpty() -> WireSshOutcome.Probe(seen)
                seen != expected -> WireSshOutcome.Changed
                failure.cause is IOException -> WireSshOutcome.Connection
                else -> WireSshOutcome.Login
            })
        }
        check(expected.isNotEmpty() && expected == observed)
        if (Thread.currentThread().isInterrupted) return status(WireSshOutcome.Connection)
        if (login.verify_only) return status(WireSshOutcome.Ok)
        val loopback = login.loopback
        val sftp = login.sftp
        val shellStart = login.shell_start
        val stream: Channel = if (sftp) {
            (link.openChannel("subsystem") as ChannelSubsystem).apply {
                setSubsystem("sftp")
                setWantReply(true)
            }
        } else if (loopback != null) {
            require(command == null && loopback in 49152..65535)
            (link.openChannel("direct-tcpip") as com.jcraft.jsch.ChannelDirectTCPIP).apply {
                setHost("127.0.0.1")
                setPort(loopback)
                setOrgIPAddress("127.0.0.1")
                setOrgPort(0)
            }
        } else if (shellStart != null) {
            (link.openChannel("exec") as ChannelExec).apply {
                setPty(true)
                setPtyType("xterm-256color", 80, 24, 0, 0)
                setCommand(shellStart)
            }
        } else if (command == null) {
            (link.openChannel("shell") as ChannelShell).apply {
                setPtyType("xterm-256color")
                setPtySize(80, 24, 0, 0)
            }
        } else (link.openChannel("exec") as ChannelExec).apply { setCommand(command) }
        channel = stream
        input = stream.inputStream
        output = stream.outputStream
        try { stream.connect(15000) }
        catch (_: JSchException) {
            return status(if (sftp) WireSshOutcome.NoSftp else if (command == null) WireSshOutcome.NoShell else WireSshOutcome.Connection)
        }
        val hostKey = link.hostKey
        return status(WireSshOutcome.Connected(hostKey.type + " " + hostKey.key))
    }

    private inline fun boundWrite(send: () -> Unit) {
        // A socket read timeout does not bound a blocked SSH channel write.
        val alarm = object : java.util.TimerTask() {
            override fun run() {
                try {
                    (directSocket ?: gatewayProxy?.socket)?.close()
                } catch (_: IOException) {
                    // The writer also observes a concurrent close.
                }
            }
        }
        writes.schedule(alarm, 15_000L)
        try { send() } finally {
            alarm.cancel()
            writes.purge()
        }
    }

    override fun write(frame: ByteArray) = boundWrite {
        output.write(frame)
        output.flush()
    }

    private companion object {
        val writes = java.util.Timer("ssh-write-timeout", true)
    }

    override fun poll(): ByteArray? {
        val size = input.available().coerceAtMost(32768)
        if (size == 0) return if ((channel?.isClosed == true || session?.isConnected != true) &&
            input.available() == 0) null else byteArrayOf()
        val bytes = ByteArray(size)
        val count = input.read(bytes)
        return if (count < 0) null else bytes.copyOf(count)
    }

    override fun close() {
        try {
            boundWrite {
                try { channel?.disconnect() } finally { session?.disconnect() }
            }
        } finally {
            try { directSocket?.close() }
            finally { try { client.removeAllIdentity() } finally { lease?.close() } }
        }
    }
}
