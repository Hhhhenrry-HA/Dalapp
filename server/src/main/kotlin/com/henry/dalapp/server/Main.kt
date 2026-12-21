package com.henry.dalapp.server

import com.henry.dalapp.agent.DirectLlmClient
import com.henry.dalapp.agent.ProviderType
import com.henry.dalapp.env.DalappRpcLimits.MAX_REPLY_BYTES
import com.henry.dalapp.env.DalappRpcLimits.MAX_REQUEST_BYTES
import com.henry.dalapp.env.readDalappFrame
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostWire
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.ByteArrayOutputStream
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
import java.util.concurrent.Semaphore
import kotlin.system.exitProcess

private const val SOCKET_FILE = "api.sock"

fun main(args: Array<String>) {
    val command = args.singleOrNull()
    if (command != "serve" && command != "rpc") {
        System.err.println("Usage: dalapp-server serve | rpc")
        exitProcess(2)
    }
    Thread.setDefaultUncaughtExceptionHandler { _, _ ->
        // A library worker's exception may include request URLs or provider response bodies.
        System.err.println("Dalapp worker failed.")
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
    // An abandoned SSH channel must not keep the shared deployment lock forever.
    val idle = java.util.Timer("rpc-idle", true)
    try {
        while (true) {
            val expiry = object : java.util.TimerTask() {
                override fun run() { exitProcess(1) }
            }
            idle.schedule(expiry, 60_000L)
            val input = readDalappFrame(System.`in`, MAX_REQUEST_BYTES) ?: return
            expiry.cancel()
            idle.purge()
            // Keep daemon admission and authentication per request. No socket slot while idle.
            SocketChannel.open(UNIX).use { channel ->
                channel.connect(UnixDomainSocketAddress.of(socket))
                val reply = try {
                    Channels.newOutputStream(channel).forward(input)
                    readDalappFrame(Channels.newInputStream(channel), MAX_REPLY_BYTES)
                } catch (_: java.io.IOException) {
                    // A partial write or missing reply is not proof that a command failed.
                    return
                } ?: return
                System.out.forward(reply)
                if (System.out.checkError()) return
            }
        }
    } finally {
        idle.cancel()
    }
}

private fun serve(root: Path) {
    val lockFile = serverLock(root)
    FileChannel.open(lockFile, setOf(CREATE, WRITE, NOFOLLOW_LINKS), mode("rw-------")).use { file ->
        restrict(lockFile, "rw-------")
        val lock = checkNotNull(file.tryLock()) { "Another server is already running" }
        lock.use {
            val socket = root.resolve(SOCKET_FILE)
            ServerStore(root).use { store ->
                removeSocket(socket)
                val safeErrors = CoroutineExceptionHandler { _, _ -> System.err.println("Dalapp background operation failed.") }
                val scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + safeErrors)
                val slots = Semaphore(40)
                try {
                    val engine = ServerEngine(store, scope, DirectLlmClient())
                    ServerSocketChannel.open(UNIX).use { server ->
                        server.bind(UnixDomainSocketAddress.of(socket))
                        restrict(socket, "rw-------")
                        scope.launch {
                            while (isActive) {
                                try { engine.runDue(System.currentTimeMillis()) }
                                catch (e: CancellationException) { throw e }
                                catch (e: Exception) { System.err.println("Task scheduling failed (${e.javaClass.simpleName}).") }
                                delay(5_000L)
                            }
                        }
                        while (true) {
                            val client = server.accept()
                            if (!slots.tryAcquire()) {
                                client.close()
                                continue
                            }
                            scope.launch {
                                try { serveRequest(client, engine) }
                                catch (_: java.io.IOException) { /* A disconnect cannot cancel an accepted run. */ }
                            }.invokeOnCompletion {
                                try { client.close() } finally { slots.release() }
                            }
                        }
                    }
                } finally {
                    runBlocking { scope.coroutineContext[Job]?.cancelAndJoin() }
                    removeSocket(socket)
                }
            }
        }
    }
}

/** Never unlink an unrelated file at the reserved socket path, including during startup recovery. */
private fun removeSocket(socket: Path) {
    if (Files.notExists(socket, NOFOLLOW_LINKS)) return
    val mode = Files.getAttribute(socket, "unix:mode", NOFOLLOW_LINKS) as Int
    check((mode and 0xf000) == 0xc000) { "Unexpected object at Dalapp socket path" }
    Files.delete(socket)
}

private suspend fun serveRequest(socket: SocketChannel, engine: ServerEngine) {
    val line = withTimeoutOrNull(15_000) {
        runInterruptible { readDalappFrame(Channels.newInputStream(socket), MAX_REQUEST_BYTES)?.toByteArray() }
    }
    val reply = if (line == null) ServerEngine.error("INVALID") else dispatch(engine, line)
    withTimeoutOrNull(30_000) { runInterruptible { respond(Channels.newOutputStream(socket), reply) } }
}

internal suspend fun dispatch(engine: ServerEngine, line: ByteArray): HostReply {
    val request = try {
        val raw = HostWire.json.parseToJsonElement(line.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
            ?: return ServerEngine.error("INVALID")
        if (raw["action"] != JsonPrimitive("ping") && raw["version"] != JsonPrimitive(HostWire.VERSION)) {
            return ServerEngine.error("UNSUPPORTED")
        }
        // Revocation must arrive as an explicit null/empty item, never as a missing field.
        when (raw["action"]) {
            JsonPrimitive("memoryPull") -> if ("approved" !in raw) return ServerEngine.error("INVALID")
            JsonPrimitive("sync") -> if ("provider" !in raw) return ServerEngine.error("INVALID")
            JsonPrimitive("user"), JsonPrimitive("skill"), JsonPrimitive("mcp") -> if ("text" !in raw) return ServerEngine.error("INVALID")
            else -> Unit
        }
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
    return try { engine.request(request) } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { ServerEngine.error("INTERNAL") }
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

private fun OutputStream.forward(frame: ByteArrayOutputStream) {
    frame.writeTo(this)
    write('\n'.code)
    flush()
}
