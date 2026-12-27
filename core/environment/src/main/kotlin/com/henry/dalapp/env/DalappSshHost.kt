package com.henry.dalapp.env

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

/** Fixed installer prerequisites, not restrictions on manual SSH or assistant authorization. */
enum class DalappHostBlocker {
    UNSUPPORTED_OS, UNSUPPORTED_ARCHITECTURE, JAVA_17_REQUIRED, USER_SYSTEMD_UNAVAILABLE,
    LINGER_REQUIRED, REQUIRED_TOOLS_MISSING, INSTALL_PATH_CONFLICT, DEPLOYMENT_PENDING, UNSUPPORTED_DATA,
}

data class DalappHostInspection(
    val os: String,
    val architecture: String,
    val javaVersion: Int?,
    val userSystemd: Boolean,
    val lingerEnabled: Boolean,
    val installed: Boolean,
    val running: Boolean,
    val availableBytes: Long?,
    val blockers: List<DalappHostBlocker>,
) {
    val ready get() = blockers.isEmpty()
}

class DalappHostOperationUnconfirmed : IOException("Dalapp operation not confirmed; inspect the host before retrying")
class DalappHostCommandFailed(val exitCode: Int) : IOException("Dalapp host command exited with status $exitCode")
class DalappHostNotReady(val inspection: DalappHostInspection) : IOException("Dalapp host prerequisites are not met")

enum class BackendInstallStep { UPLOAD, ACTIVATE, VERIFY, PAIR, SYNC }

/** Explicitly pinned device management. This is not a model tool and never uses the SSH workspace root. */
class DalappSshHost(private val config: SshEnvironmentConfig, private val expectedHostKey: String) {
    init {
        if (!config.hostVerified) throw SshHostUnverified()
        if (config.assistantHostKey != expectedHostKey) throw SshHostChanged()
    }

    suspend fun inspect(): DalappHostInspection = connect { inspect(it) }
    suspend fun install(archive: File, sha256: String, progress: (BackendInstallStep) -> Unit, validatePing: (JsonObject) -> Unit) =
        deploy(archive, sha256, upgrading = false, validatePing, progress)
    suspend fun upgrade(archive: File, sha256: String, validatePing: (JsonObject) -> Unit) =
        deploy(archive, sha256, upgrading = true, validatePing)

    /** Removes this managed service and release only. Assistant data and credential files are retained. */
    suspend fun uninstall(): Unit = connect { host ->
        host.dalappExec(DalappHostScripts.uninstall, null, 120_000)
        Unit
    }

    /** Only after an interrupted deployment: roll back pending activation or finish committed cleanup. */
    suspend fun recoverDeployment(): Unit = connect { host ->
        host.dalappExec(DalappHostScripts.recover, null, 120_000)
        Unit
    }

    suspend fun ping(): JsonObject = connect { ping(it) }

    /** Lets a paired Windows host publish itself on this VPS's loopback [listenPort] with [publicKey]. */
    suspend fun authorizeRelay(serverId: String, publicKey: String, listenPort: Int): Unit = connect { host ->
        host.dalappExec(DalappHostScripts.authorizeRelay(serverId, publicKey, listenPort), null, 30_000)
        Unit
    }

    suspend fun revokeRelay(serverId: String): Unit = connect { host ->
        host.dalappExec(DalappHostScripts.revokeRelay(serverId), null, 30_000)
        Unit
    }

    fun openRpc(): RpcConnection {
        val host = workspace()
        return RpcConnection(host::openDalappBridge, host::retireDalappConnection)
    }

    // One pinned SSH login; each lane owns its exec channel and verifies its own server handshake.
    class RpcConnection private constructor(private val session: SharedSession) : DalappRpcConnection {
        internal constructor(open: () -> DalappBridge, retire: () -> Unit) : this(SharedSession(open, retire))

        private class SharedSession(val open: () -> DalappBridge, val retire: () -> Unit) {
            private val references = java.util.concurrent.atomic.AtomicInteger(1)

            fun retain(): Boolean {
                while (true) {
                    val current = references.get()
                    if (current == 0) return false
                    if (references.compareAndSet(current, current + 1)) return true
                }
            }

            fun release() {
                if (references.decrementAndGet() == 0) retire()
            }
        }

        override fun openSibling(): RpcConnection? = if (session.retain()) RpcConnection(session) else null

        private val exchange = Mutex()
        private val bridge = java.util.concurrent.atomic.AtomicReference<DalappBridge?>()
        private val closed = java.util.concurrent.atomic.AtomicBoolean()

        override suspend fun rpc(
            request: JsonObject,
            responseTimeoutMs: Long,
            admit: suspend (suspend () -> Unit) -> Unit,
        ): JsonObject = exchange.withLock {
            if (closed.get()) throw DalappHostOperationUnconfirmed()
            val input = encodeDalappRpc(request)
            try {
                withTimeoutOrNull(responseTimeoutMs) {
                    // Recheck the lease even on a warm bridge, immediately before writing.
                    admit {
                        runInterruptible(Dispatchers.IO) {
                            val current = bridge.get() ?: session.open().also { bridge.set(it) }
                            if (closed.get()) {
                                // Invalidation may win while JSch is still opening this channel.
                                bridge.getAndSet(null)?.close()
                                throw DalappHostOperationUnconfirmed()
                            }
                            current.send(input)
                        }
                    }
                    runInterruptible(Dispatchers.IO) { (bridge.get() ?: throw DalappHostOperationUnconfirmed()).receive() }
                } ?: throw DalappHostOperationUnconfirmed()
            } catch (failure: Throwable) {
                // Never let a late reply become the next command's acknowledgment.
                close()
                throw failure
            } finally {
                input.fill(0)
            }
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                try { bridge.getAndSet(null)?.close() } finally { session.release() }
            }
        }
    }

    private suspend fun deploy(archive: File, sha256: String, upgrading: Boolean, validatePing: (JsonObject) -> Unit,
        progress: (BackendInstallStep) -> Unit = {}) {
        withContext(Dispatchers.IO) { validateDalappArchive(archive, sha256) }
        connect { host ->
            val inspection = inspect(host)
            if (!inspection.ready) throw DalappHostNotReady(inspection)
            if (inspection.installed != upgrading) throw IOException("Dalapp install state changed; inspect before retrying")
            val stage = host.dalappExec(DalappHostScripts.stage, null, 15_000).trimEnd('\n', '\r')
            if (!isDalappStage(stage)) throw IOException("Invalid Dalapp staging path")
            val token = UUID.randomUUID().toString()
            try {
                // JSch SFTP destinations contain glob syntax. Quote metacharacters for its parser.
                val destination = (stage + "/release.zip").replace(Regex("[\\\\*?]")) { "\\" + it.value }
                progress(BackendInstallStep.UPLOAD)
                host.dalappUpload(archive, destination)
                progress(BackendInstallStep.ACTIVATE)
                host.dalappExec(DalappHostScripts.activate(stage, sha256.lowercase(), token, upgrading), null, 120_000)
                try {
                    progress(BackendInstallStep.VERIFY)
                    validatePing(ping(host, token))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: DalappHostOperationUnconfirmed) {
                    throw DalappHostOperationUnconfirmed()
                } catch (error: IOException) {
                    try {
                        host.dalappExec(DalappHostScripts.finish(token, commit = false), null, 120_000)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        throw DalappHostOperationUnconfirmed()
                    }
                    throw error
                }
                host.dalappExec(DalappHostScripts.finish(token, commit = true), null, 30_000)
            } catch (error: DalappHostCommandFailed) {
                if (error.exitCode == 75) throw DalappHostOperationUnconfirmed()
                throw error
            } finally {
                // A disconnect may leave a private upload directory. Never replay the deployment.
                try {
                    host.dalappExec(DalappHostScripts.cleanup(stage), null, 15_000)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Removal of the temporary upload cannot change the lifecycle outcome.
                }
            }
        }
    }

    private suspend fun inspect(host: SshRemoteWorkspace) =
        parseDalappInspection(host.dalappExec(DalappHostScripts.inspect, null, 30_000))

    private suspend fun ping(host: SshRemoteWorkspace, token: String? = null): JsonObject {
        val command = token?.let(DalappHostScripts::pendingRpc) ?: DalappHostScripts.rpc
        val request = JsonObject(mapOf("action" to JsonPrimitive("ping")))
        // systemd may report active before the new daemon has opened SQLite and bound its socket.
        // This is a public readiness probe, not an activation, pairing or execution retry.
        val deadline = System.nanoTime() + 15_000_000_000L
        while (true) {
            val reply = executeDalappRpc(host, command, request, 120_000L)
            if (reply["ok"] == JsonPrimitive(true)) return reply
            if (token == null || reply["error"] != JsonPrimitive("UNAVAILABLE") || System.nanoTime() - deadline >= 0) {
                throw IOException("Dalapp health check failed")
            }
            kotlinx.coroutines.delay(350L)
        }
    }

    private fun workspace() =
        SshRemoteWorkspace(config.copy(assistantIds = emptySet(), remoteRootDir = ""),
            sftpRequestTimeoutMs = 180_000)

    private suspend fun <T> connect(action: suspend (SshRemoteWorkspace) -> T): T = workspace().use { action(it) }
}

private suspend fun executeDalappRpc(
    host: SshRemoteWorkspace, command: String, request: JsonObject, timeoutMs: Long,
): JsonObject {
    val input = encodeDalappRpc(request)
    try {
        return parseDalappRpc(host.dalappExec(command, input, timeoutMs))
    } finally {
        input.fill(0)
    }
}

/** One in-flight request per bridge. Extra bytes in a frame are never a second request. */
fun readDalappFrame(input: InputStream, maximum: Int): ByteArrayOutputStream? {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    val bytes = ByteArrayOutputStream()
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return null
        var length = 0
        while (length < count && buffer[length] != '\n'.code.toByte()) length++
        if (length > maximum - bytes.size()) return null
        bytes.write(buffer, 0, length)
        if (length < count) return bytes.takeIf { length + 1 == count && it.size() > 0 }
    }
}

internal class DalappBridge(
    private val replies: InputStream,
    private val requests: OutputStream,
    private val disconnect: () -> Unit = {},
) : java.io.Closeable {
    override fun close() = disconnect()

    fun send(frame: ByteArray) {
        if (replies.available() != 0) throw DalappHostOperationUnconfirmed()
        requests.write(frame)
        requests.flush()
    }

    fun receive(): JsonObject {
        val frame = readDalappFrame(replies, DalappRpcLimits.MAX_REPLY_BYTES) ?: throw DalappHostOperationUnconfirmed()
        val line = try {
            frame.toByteArray().decodeToString(throwOnInvalidSequence = true)
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw IOException("Invalid Dalapp response encoding")
        }
        return parseDalappLine(line)
    }
}

/** The payload limits exclude LF. SSH stdout must also fit the final byte. */
object DalappRpcLimits {
    const val MAX_REQUEST_BYTES = 4 * 1024 * 1024
    internal const val MAX_STDOUT_BYTES = 8 * 1024 * 1024
    const val MAX_REPLY_BYTES = MAX_STDOUT_BYTES - 1
}

class DalappRequestTooLarge : IOException("Dalapp request is too large")

internal fun encodeDalappRpc(request: JsonObject): ByteArray {
    val text = request.toString()
    if (text.length > DalappRpcLimits.MAX_REQUEST_BYTES) throw DalappRequestTooLarge()
    val frame = (text + "\n").encodeToByteArray()
    if (frame.size - 1 > DalappRpcLimits.MAX_REQUEST_BYTES) {
        frame.fill(0)
        throw DalappRequestTooLarge()
    }
    return frame
}

/** JSch drains output on its receiver thread; never throw there or retain remote stderr. */
internal class DalappOutput(private val discard: Boolean = false) : ByteArrayOutputStream() {
    private var overflow = false

    @Synchronized override fun write(b: Int) {
        if (!discard) {
            if (count < DalappRpcLimits.MAX_STDOUT_BYTES) super.write(b) else overflow = true
        }
    }

    @Synchronized override fun write(b: ByteArray, off: Int, len: Int) {
        if (!discard) {
            if (len <= DalappRpcLimits.MAX_STDOUT_BYTES - count) super.write(b, off, len) else overflow = true
        }
    }

    @Synchronized fun text(): String {
        if (overflow) throw IOException("Dalapp response is too large")
        return try {
            buf.decodeToString(0, count, throwOnInvalidSequence = true)
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw IOException("Invalid Dalapp response encoding")
        }
    }
}

internal fun parseDalappRpc(output: String): JsonObject {
    if (!output.endsWith('\n')) throw IOException("Incomplete Dalapp response")
    return parseDalappLine(output.dropLast(1))
}

private fun parseDalappLine(raw: String): JsonObject {
    val line = raw.removeSuffix("\r")
    if ('\n' in line || '\r' in line) throw IOException("Expected one Dalapp response line")
    // Do not chain parsing exceptions: serialization errors may include private input fragments.
    return try { Json.parseToJsonElement(line) as? JsonObject } catch (_: IllegalArgumentException) { null }
        ?: throw IOException("Invalid Dalapp response")
}

internal fun parseDalappInspection(output: String): DalappHostInspection {
    val rows = output.trimEnd('\r', '\n').lines()
    val keys = listOf("os", "arch", "java", "systemd", "linger", "installed", "running", "bytes", "tools", "conflict", "pending", "unsupported_data")
    if (rows.size != keys.size || rows.zip(keys).any { (value, key) -> !value.startsWith("$key=") }) {
        throw IOException("Invalid Dalapp host inspection")
    }
    val values = rows.map { it.substringAfter('=') }
    fun flag(index: Int): Boolean = when (values[index]) {
        "1" -> true
        "0" -> false
        else -> throw IOException("Invalid Dalapp host inspection flag")
    }
    val os = values[0]
    val architecture = values[1]
    val java = values[2].toIntOrNull()
    val systemd = flag(3)
    val linger = flag(4)
    return DalappHostInspection(os, architecture, java, systemd, linger, flag(5), flag(6),
        values[7].toLongOrNull()?.takeIf { it >= 0 }, buildList {
            if (os != "Linux") add(DalappHostBlocker.UNSUPPORTED_OS)
            if (architecture !in setOf("x86_64", "aarch64", "arm64")) add(DalappHostBlocker.UNSUPPORTED_ARCHITECTURE)
            if (java == null || java < 17) add(DalappHostBlocker.JAVA_17_REQUIRED)
            if (!systemd) add(DalappHostBlocker.USER_SYSTEMD_UNAVAILABLE)
            if (!linger) add(DalappHostBlocker.LINGER_REQUIRED)
            if (!flag(8)) add(DalappHostBlocker.REQUIRED_TOOLS_MISSING)
            if (flag(9)) add(DalappHostBlocker.INSTALL_PATH_CONFLICT)
            if (flag(10)) add(DalappHostBlocker.DEPLOYMENT_PENDING)
            if (flag(11)) add(DalappHostBlocker.UNSUPPORTED_DATA)
        })
}

internal fun isDalappStage(path: String): Boolean =
    path.startsWith('/') && path.split('/').drop(1).none { it.isEmpty() || it == "." || it == ".." } &&
        path.substringAfterLast('/').matches(Regex("\\.dalapp-stage\\.[a-zA-Z0-9]{10}")) && path.none { it.isISOControl() || it == '§' }

internal fun validateDalappArchive(archive: File, sha256: String) {
    require(sha256.matches(Regex("[A-Fa-f0-9]{64}"))) { "Invalid Dalapp archive digest" }
    val digest = MessageDigest.getInstance("SHA-256")
    archive.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    if (!digest.digest().joinToString("") { "%02x".format(it) }.equals(sha256, ignoreCase = true)) {
        throw IOException("Dalapp archive digest mismatch")
    }
    ZipFile(archive).use { zip ->
        val paths = mutableSetOf<String>()
        val required = mutableSetOf("dalapp-server/bin/dalapp-server", "dalapp-server/libexec/dalapp-rpc-amd64",
            "dalapp-server/libexec/dalapp-rpc-arm64")
        for (entry in zip.entries().asSequence()) {
            val name = entry.name.removeSuffix("/")
            if (name != "dalapp-server" && !name.startsWith("dalapp-server/")) throw IOException("Invalid Dalapp archive root")
            if (name.split('/').any { it == ".." || it == "." || it.isEmpty() } ||
                name.any { it == '\\' || it.isISOControl() } || !paths.add(name)) {
                throw IOException("Invalid Dalapp archive entry")
            }
            if (!entry.isDirectory) required.remove(name)
        }
        if (required.isNotEmpty()) throw IOException("Missing Dalapp executable")
    }
}
