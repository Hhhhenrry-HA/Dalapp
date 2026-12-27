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
import java.io.OutputStream
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val command = args.singleOrNull()
    if (command != "serve") {
        System.err.println("Usage: dalapp-server serve")
        exitProcess(2)
    }
    Thread.setDefaultUncaughtExceptionHandler { _, _ ->
        // A library worker's exception may include request URLs or provider response bodies.
        System.err.println("Dalapp worker failed.")
    }
    try {
        serve(serverPlatform.endpoint)
    } catch (failure: Exception) {
        System.err.println("Dalapp server could not start or continue (${failure.javaClass.simpleName}).")
        exitProcess(1)
    }
    // Only a requested shutdown returns. Library threads must not keep the installed files open.
    exitProcess(0)
}

private fun serve(endpoint: ServerEndpoint) {
    val root = endpoint.dataDirectory()
    endpoint.withLock(root) {
        ServerStore(root).use { store ->
            endpoint.prepareLocalListener(root).use { binding ->
                val safeErrors = CoroutineExceptionHandler { _, _ -> System.err.println("Dalapp background operation failed.") }
                val scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + safeErrors)
                val slots = Semaphore(40)
                val phones = endpoint.phones(root)
                val stopping = AtomicBoolean()
                try {
                    val logins = if (endpoint === LinuxEndpoint) LinuxClientLogins(root.parent) else null
                    val engine = ServerEngine(store, scope, DirectLlmClient(), phones = phones, logins = logins,
                        onShutdown = { stopping.set(true) })
                    phones?.start(scope, engine)
                    binding.listen { accept ->
                        scope.launch {
                            while (isActive) {
                                try { engine.runDue(System.currentTimeMillis()) }
                                catch (e: CancellationException) { throw e }
                                catch (e: Exception) { System.err.println("Task scheduling failed (${e.javaClass.simpleName}).") }
                                delay(5_000L)
                            }
                        }
                        while (true) {
                            val client = try { accept() } catch (e: java.io.IOException) { if (stopping.get()) break else throw e }
                            if (!slots.tryAcquire()) {
                                client.close()
                                continue
                            }
                            scope.launch {
                                try { serveRequest(client, engine) }
                                catch (_: java.io.IOException) { /* A disconnect cannot cancel an accepted run. */ }
                            }.invokeOnCompletion {
                                // Close the listener only after the shutdown reply has been written.
                                try { client.close() } finally { slots.release(); if (stopping.get()) binding.close() }
                            }
                        }
                    }
                } finally {
                    try { phones?.close() } finally { runBlocking { scope.coroutineContext[Job]?.cancelAndJoin() } }
                }
            }
        }
    }
}

private suspend fun serveRequest(connection: ServerConnection, engine: ServerEngine) {
    val unix = connection.peer == HostPeer.PAIRED_DEVICE
    val limit = if (unix) MAX_REQUEST_BYTES + CLIENT_HEADER_BYTES else MAX_REQUEST_BYTES
    val line = withTimeoutOrNull(15_000) {
        runInterruptible { readDalappFrame(connection.input, limit)?.toByteArray() }
    }
    val reply = when {
        line == null -> ServerEngine.error("INVALID")
        unix -> dispatchUnix(engine, line)
        else -> dispatch(engine, line, connection.peer)
    }
    withTimeoutOrNull(30_000) { runInterruptible { respond(connection.output, reply) } }
}

internal suspend fun dispatch(engine: ServerEngine, line: ByteArray, peer: HostPeer = HostPeer.PAIRED_DEVICE,
    expectPing: Boolean? = null, authenticated: () -> Unit = {}): HostReply {
    val request = try {
        val raw = HostWire.json.parseToJsonElement(line.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
            ?: return ServerEngine.error("INVALID")
        if (expectPing != null && (raw["action"] == JsonPrimitive("ping")) != expectPing) return ServerEngine.error("INVALID")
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
    return try {
        engine.request(request, peer).also { reply ->
            // Receiving a public nonce or registering an unconfirmed key does not grant idle time.
            if (reply.ok && request.action != "ping" && request.action != com.henry.dalapp.host.ClientActions.JOIN &&
                request.action != com.henry.dalapp.host.ClientActions.CHALLENGE) authenticated()
        }
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { ServerEngine.error("INTERNAL") }
}

internal fun respond(output: OutputStream, reply: HostReply) {
    val encoded = HostWire.json.encodeToString(reply).encodeToByteArray()
    output.line(if (encoded.size <= MAX_REPLY_BYTES) encoded
        else HostWire.json.encodeToString(ServerEngine.error("RESPONSE_TOO_LARGE")).encodeToByteArray())
}

private fun OutputStream.line(bytes: ByteArray) {
    write(bytes)
    write('\n'.code)
    flush()
}
