package com.henry.dalapp.server

import com.henry.dalapp.agent.DirectLlmClient
import com.henry.dalapp.agent.ProviderType
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostWire
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

private const val SOCKET_FILE = "api.sock"
private const val MAX_REQUEST_BYTES = 4 * 1024 * 1024
// The SSH bridge caps stdout at 8 MiB, including the trailing newline.
private const val MAX_REPLY_BYTES = 8 * 1024 * 1024 - 1

fun main(args: Array<String>) {
    val command = args.singleOrNull()
    if (command != "serve" && command != "rpc") {
        System.err.println("Usage: dalapp-server serve | rpc")
        exitProcess(2)
    }
    try {
        check(System.getProperty("os.name") == "Linux")
        val data = Path.of(System.getProperty("user.home"), ".local", "share", "dalapp-server", "data")
        when (command) {
            "serve" -> serve(privateDirectory(data))
            "rpc" -> rpc(data.resolve(SOCKET_FILE))
        }
    } catch (failure: Exception) {
        // Requests and credentials never appear on stderr, even after malformed input.
        if (command == "rpc") respond(System.out, ServerEngine.error("UNAVAILABLE"))
        else {
            System.err.println("Dalapp server could not start or continue (${failure.javaClass.simpleName}).")
            exitProcess(1)
        }
    }
}

private fun rpc(socket: Path) {
    val input = readLine(System.`in`, MAX_REQUEST_BYTES)
    if (input == null) { respond(System.out, ServerEngine.error("INVALID")); return }
    SocketChannel.open(UNIX).use { channel ->
        channel.connect(UnixDomainSocketAddress.of(socket))
        Channels.newOutputStream(channel).line(input)
        val reply = readLine(Channels.newInputStream(channel), MAX_REPLY_BYTES)
        if (reply != null) System.out.line(reply) else respond(System.out, ServerEngine.error("UNAVAILABLE"))
    }
}

private fun serve(root: Path) {
    val lockFile = root.resolve("server.lock")
    FileChannel.open(lockFile, setOf(CREATE, WRITE, NOFOLLOW_LINKS), mode("rw-------")).use { file ->
        restrict(lockFile, "rw-------")
        val lock = checkNotNull(file.tryLock()) { "Another server is already running" }
        lock.use {
            val socket = root.resolve(SOCKET_FILE)
            Files.deleteIfExists(socket)
            val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            val pool = ThreadPoolExecutor(8, 8, 0, TimeUnit.SECONDS, ArrayBlockingQueue(32)) { work ->
                Thread(work, "dalapp-rpc").apply { isDaemon = true }
            }
            try {
                val engine = ServerEngine(ServerStore(root), scope, DirectLlmClient())
                ServerSocketChannel.open(UNIX).use { server ->
                    server.bind(UnixDomainSocketAddress.of(socket))
                    restrict(socket, "rw-------")
                    while (true) {
                        val client = server.accept()
                        try {
                            pool.execute {
                                client.use {
                                    try { serveRequest(it, engine) }
                                    catch (_: java.io.IOException) { /* Client disconnected; accepted runs remain owned by the daemon. */ }
                                }
                            }
                        } catch (_: RejectedExecutionException) {
                            client.close()
                        }
                    }
                }
            } finally {
                pool.shutdownNow()
                runBlocking { scope.coroutineContext[Job]?.cancelAndJoin() }
                Files.deleteIfExists(socket)
            }
        }
    }
}

private fun serveRequest(socket: SocketChannel, engine: ServerEngine) {
    val line = readLine(Channels.newInputStream(socket), MAX_REQUEST_BYTES)
    val reply = if (line == null) ServerEngine.error("INVALID") else dispatch(engine, line)
    respond(Channels.newOutputStream(socket), reply)
}

internal fun dispatch(engine: ServerEngine, line: ByteArray): HostReply {
    val request = try {
        val raw = HostWire.json.parseToJsonElement(line.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
            ?: return ServerEngine.error("INVALID")
        // A newer phone may send a provider type this executable cannot deserialize. Authenticate
        // the request without the payload, but never treat it as a null/tombstone update.
        val provider = raw["provider"] as? JsonObject
        val type = (provider?.get("provider") as? JsonPrimitive)?.content
        val unsupported = raw["action"] == JsonPrimitive("sync") && type != null && ProviderType.entries.none { it.name == type }
        if (unsupported) HostWire.json.decodeFromJsonElement<HostRequest>(JsonObject(raw - "provider"))
            .copy(action = "unsupported-provider")
        else HostWire.json.decodeFromJsonElement<HostRequest>(raw)
    } catch (_: IllegalArgumentException) {
        return ServerEngine.error("INVALID")
    } catch (_: java.nio.charset.CharacterCodingException) {
        return ServerEngine.error("INVALID")
    }
    return try { runBlocking { engine.request(request) } } catch (_: Exception) { ServerEngine.error("INTERNAL") }
}

private fun respond(output: OutputStream, reply: HostReply) {
    val encoded = HostWire.json.encodeToString(reply).encodeToByteArray()
    output.line(if (encoded.size <= MAX_REPLY_BYTES) encoded
        else HostWire.json.encodeToString(ServerEngine.error("RESPONSE_TOO_LARGE")).encodeToByteArray())
}

private fun OutputStream.line(bytes: ByteArray) {
    write(bytes)
    write('\n'.code)
    flush()
}

private fun readLine(input: InputStream, maximum: Int): ByteArray? {
    val stream = BufferedInputStream(input)
    val bytes = ByteArrayOutputStream()
    while (true) {
        when (val byte = stream.read()) {
            -1 -> return null
            '\n'.code -> return bytes.toByteArray().takeIf { it.isNotEmpty() }
            else -> if (bytes.size() == maximum) return null else bytes.write(byte)
        }
    }
}
