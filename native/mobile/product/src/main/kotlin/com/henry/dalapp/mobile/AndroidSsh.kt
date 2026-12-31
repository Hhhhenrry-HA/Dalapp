package com.henry.dalapp.mobile

import android.content.Context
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
import kotlinx.serialization.json.*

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

    private fun connectPinned(pins: JsonArray, port: Int): Socket {
        val deadline = android.os.SystemClock.elapsedRealtime() + 15_000L
        for ((index, pin) in pins.withIndex()) {
            val remaining = deadline - android.os.SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            val timeout = (remaining / (pins.size - index)).toInt().coerceAtLeast(1)
            val socket = Socket(NetworkProxy.NO_PROXY)
            try {
                socket.connect(InetSocketAddress(pin.jsonPrimitive.content, port), timeout)
                return socket
            } catch (failure: IOException) {
                socket.close()
                if (index == pins.lastIndex) throw failure
            }
        }
        throw java.net.SocketTimeoutException()
    }

    private fun Session.route(route: JsonObject?, destination: String, destinationPort: Int) {
        fun proxy(value: com.jcraft.jsch.Proxy) {
            gatewayProxy = value
            setProxy(value)
        }
        when (val mode = route?.string("mode")) {
            "http", "socks" -> {
                val server = checkNotNull(route).getValue("config").jsonObject
                val address = server.string("server")
                val port = server.getValue("port").jsonPrimitive.int
                if (mode == "socks") proxy(ProxySOCKS5(address, port))
                else proxy(ProxyHTTP(address, port).apply {
                    if ("username" in server || "password" in server) setUserPasswd(
                        server["username"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        server["password"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    )
                })
            }
            "core" -> {
                val gateway = AndroidProxy.acquire(checkNotNull(context), checkNotNull(route)) {
                    Thread.currentThread().isInterrupted
                }
                lease = gateway
                proxy(ProxyHTTP(gateway.address.hostString, gateway.address.port).apply {
                    setUserPasswd("app", gateway.password)
                })
            }
            null, "direct" -> {
                // Own the underlying socket even for a plain host or a literal IP.
                // A blocked channel write cannot be cancelled by disconnecting SSH first.
                val pins = route?.get("addresses")?.jsonArray ?: JsonArray(listOf(JsonPrimitive(destination)))
                val connected = connectPinned(pins, destinationPort)
                directSocket = connected
                setSocketFactory(object : SocketFactory {
                    override fun createSocket(host: String, port: Int): Socket = connected
                    override fun getInputStream(socket: Socket) = socket.getInputStream()
                    override fun getOutputStream(socket: Socket) = socket.getOutputStream()
                })
            }
            else -> throw java.io.IOException()
        }
    }

    // Only prepare the approved transport. Account credentials arrive after
    // Rust rechecks cancellation and the active route.
    override fun prepare(settings: ByteArray): Boolean {
        val options = try { settings.json().jsonObject } finally { settings.fill(0) }
        val account = options.getValue("account").jsonObject
        val port = account.getValue("port").jsonPrimitive.int
        val host = account.string("host").removeSurrounding("[", "]")
        val link = client.getSession(account.string("user"), host, port)
        session = link
        return try {
            if (Thread.currentThread().isInterrupted) return false
            link.route(options["route"] as? JsonObject, host, port)
            !Thread.currentThread().isInterrupted
        } catch (_: IOException) {
            false
        }
    }

    override fun connect(settings: ByteArray, command: ByteArray?): ByteArray {
        val account = try { settings.json().jsonObject } finally { settings.fill(0) }
        val expected = account.string("pin")
        var observed: String? = null
        client.setHostKeyRepository(object : HostKeyRepository by client.hostKeyRepository {
            override fun check(host: String, key: ByteArray): Int {
                val digest = MessageDigest.getInstance("SHA-256").digest(key)
                observed = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
                return if (expected == observed) HostKeyRepository.OK else HostKeyRepository.CHANGED
            }
        })
        fun status(code: String) = buildJsonObject {
            put("status", code)
            if (code == "probe") put("pin", observed)
            if (code == "connected") {
                val hostKey = checkNotNull(session).hostKey
                put("serverKey", hostKey.type + " " + hostKey.key)
            }
        }.toString().encodeToByteArray()
        val link = checkNotNull(session)
        link.serverAliveInterval = 12_000
        link.serverAliveCountMax = 4
        link.setConfig("StrictHostKeyChecking", "yes")
        link.setConfig("NumberOfPasswordPrompts", "1")
        if (expected.isNotEmpty()) {
            val password = account.string("password").encodeToByteArray()
            val key = account.string("key").encodeToByteArray()
            try {
                if (key.isEmpty()) {
                    link.setConfig("PreferredAuthentications", "keyboard-interactive,password")
                    link.setPassword(password.copyOf())
                } else {
                    link.setConfig("PreferredAuthentications", "publickey")
                    try { client.addIdentity("login", key, null, password.takeIf { it.isNotEmpty() }) }
                    catch (_: JSchException) { return status("key") }
                }
            } finally { password.fill(0); key.fill(0) }
        }
        if (Thread.currentThread().isInterrupted) return status("connection")
        try { link.connect(15000) }
        catch (failure: JSchException) {
            return status(when {
                observed == null -> "connection"
                expected.isEmpty() -> "probe"
                observed != expected -> "changed"
                failure.cause is IOException -> "connection"
                else -> "login"
            })
        }
        check(expected.isNotEmpty() && expected == observed)
        if (Thread.currentThread().isInterrupted) return status("connection")
        if (account["verify_only"]?.jsonPrimitive?.boolean == true) return status("ok")
        val loopback = account["loopback"]?.jsonPrimitive?.int
        val sftp = account["sftp"]?.jsonPrimitive?.boolean == true
        val shellStart = account["shell_start"]?.jsonPrimitive?.content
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
            return status(if (sftp) "no_sftp" else if (command == null) "no_shell" else "connection")
        }
        return status("connected")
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
