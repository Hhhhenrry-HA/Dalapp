package com.henry.dalapp.server

import java.io.InputStream
import java.io.OutputStream
import java.net.StandardProtocolFamily.UNIX
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

internal interface ServerEndpoint {
    fun dataDirectory(): Path
    fun withLock(root: Path, serve: () -> Unit)
    fun prepareLocalListener(root: Path): ServerLocalBinding
    fun phones(root: Path): PhoneListener? = null
}

internal interface PhoneListener : AutoCloseable {
    fun start(scope: kotlinx.coroutines.CoroutineScope, engine: ServerEngine)
    fun pairing(address: String): com.henry.dalapp.host.LocalPairing
    fun consume(code: String): Boolean
    /** Management relay requests; null when this platform cannot publish through a VPS. */
    fun relay(req: com.henry.dalapp.host.HostRequest): com.henry.dalapp.host.HostReply? = null
}

/** The listening handle closes before workers are joined; the address is cleaned up afterward. */
internal interface ServerLocalBinding : AutoCloseable {
    fun listen(serve: (accept: () -> ServerConnection) -> Unit)
}

internal sealed interface HostPeer {
    data object PAIRED_DEVICE : HostPeer
    data object LOCAL_WINDOWS_USER : HostPeer
    data object LAN_PHONE : HostPeer
    data class SshClient(val home: String, val client: String) : HostPeer
}

internal interface ServerConnection : AutoCloseable {
    val peer: HostPeer get() = HostPeer.PAIRED_DEVICE
    val input: InputStream
    val output: OutputStream
}

// The fixed SSH command supplies both ids, never the stdin frame. One frame per private socket.
// The marker is not JSON, so an old daemon rejects it. Never retry a failed parse as management.
private const val CLIENT_MARKER = "!d1:"
internal const val CLIENT_HEADER_BYTES = 4 + 36 + 1 + 36 + 1

internal suspend fun dispatchUnix(engine: ServerEngine, line: ByteArray): com.henry.dalapp.host.HostReply {
    val limit = com.henry.dalapp.env.DalappRpcLimits.MAX_REQUEST_BYTES
    if (line.firstOrNull() != '!'.code.toByte()) {
        return if (line.size <= limit) dispatch(engine, line) else ServerEngine.error("INVALID")
    }
    if (line.size !in (CLIENT_HEADER_BYTES + 1)..(CLIENT_HEADER_BYTES + limit)) return ServerEngine.error("INVALID")
    val header = String(line, 0, CLIENT_HEADER_BYTES, Charsets.US_ASCII)
    val parts = header.removePrefix(CLIENT_MARKER).split(':')
    if (!header.startsWith(CLIENT_MARKER) || parts.size != 3 || parts[2].isNotEmpty() ||
        !validUuid(parts[0]) || !validUuid(parts[1])) return ServerEngine.error("INVALID")
    return dispatch(engine, line.copyOfRange(CLIENT_HEADER_BYTES, line.size), HostPeer.SshClient(parts[0], parts[1]))
}

internal object LinuxEndpoint : ServerEndpoint {
    override fun dataDirectory(): Path = privateDirectory(
        Path.of(System.getProperty("user.home"), ".local", "share", "dalapp-server", "data"),
    )

    override fun withLock(root: Path, serve: () -> Unit) {
        val lockFile = serverLock(root)
        FileChannel.open(lockFile, setOf(CREATE, WRITE, NOFOLLOW_LINKS), mode("rw-------")).use { file ->
            restrict(lockFile, "rw-------")
            val lock = checkNotNull(file.tryLock()) { "Another server is already running" }
            lock.use { serve() }
        }
    }

    override fun prepareLocalListener(root: Path): ServerLocalBinding {
        val socket = root.resolve("api.sock")
        removeSocket(socket)
        return UnixLocalBinding(socket)
    }
}

private class UnixLocalBinding(private val socket: Path) : ServerLocalBinding {
    override fun listen(serve: (() -> ServerConnection) -> Unit) {
        ServerSocketChannel.open(UNIX).use { server ->
            server.bind(UnixDomainSocketAddress.of(socket))
            restrict(socket, "rw-------")
            serve { UnixConnection(server.accept()) }
        }
    }

    override fun close() = removeSocket(socket)
}

private class UnixConnection(private val socket: SocketChannel) : ServerConnection {
    override val input: InputStream get() = Channels.newInputStream(socket)
    override val output: OutputStream get() = Channels.newOutputStream(socket)

    override fun close() = socket.close()
}

/** Never unlink an unrelated file at the reserved socket path, including during startup recovery. */
private fun removeSocket(socket: Path) {
    if (Files.notExists(socket, NOFOLLOW_LINKS)) return
    val socketMode = Files.getAttribute(socket, "unix:mode", NOFOLLOW_LINKS) as Int
    check((socketMode and 0xf000) == 0xc000) { "Unexpected object at Dalapp socket path" }
    Files.delete(socket)
}
