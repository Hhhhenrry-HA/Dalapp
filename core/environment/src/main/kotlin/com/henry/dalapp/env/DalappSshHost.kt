package com.henry.dalapp.env

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

/** Fixed installer prerequisites, not restrictions on manual SSH or assistant authorization. */
enum class DalappHostBlocker {
    UNSUPPORTED_OS, UNSUPPORTED_ARCHITECTURE, JAVA_17_REQUIRED, USER_SYSTEMD_UNAVAILABLE,
    LINGER_REQUIRED, REQUIRED_TOOLS_MISSING, INSTALL_PATH_CONFLICT, DEPLOYMENT_PENDING,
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

/** Explicitly pinned device management. This is not a model tool and never uses the SSH workspace root. */
class DalappSshHost(private val config: SshEnvironmentConfig, private val expectedHostKey: String) {
    init { require(Regex("SHA256:[A-Za-z0-9+/]{43}").matches(expectedHostKey)) }

    suspend fun inspect(): DalappHostInspection = connect { inspect(it) }
    suspend fun install(archive: File, sha256: String) = deploy(archive, sha256, upgrading = false)
    suspend fun upgrade(archive: File, sha256: String) = deploy(archive, sha256, upgrading = true)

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

    /** Pairing and subsequent calls use stdin/stdout, without a PTY, shell arguments or diagnostic logging. */
    suspend fun rpc(request: JsonObject): JsonObject = connect { rpc(it, DalappHostScripts.rpc, request) }

    private suspend fun deploy(archive: File, sha256: String, upgrading: Boolean) {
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
                host.dalappUpload(archive, destination)
                host.dalappExec(DalappHostScripts.activate(stage, sha256.lowercase(), token, upgrading), null, 120_000)
                try {
                    ping(host, token)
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
        val reply = rpc(host, token?.let(DalappHostScripts::pendingRpc) ?: DalappHostScripts.rpc,
            JsonObject(mapOf("action" to JsonPrimitive("ping"))))
        if (reply["ok"] != JsonPrimitive(true)) throw IOException("Dalapp health check failed")
        return reply
    }

    private suspend fun rpc(host: SshRemoteWorkspace, command: String, request: JsonObject): JsonObject {
        val input = (request.toString() + "\n").encodeToByteArray()
        try {
            require(input.size <= DALAPP_RPC_LIMIT) { "Dalapp RPC request is too large" }
            return parseDalappRpc(host.dalappExec(command, input, 120_000))
        } finally {
            input.fill(0)
        }
    }

    private suspend fun <T> connect(action: suspend (SshRemoteWorkspace) -> T): T =
        SshRemoteWorkspace(config.copy(assistantHostKey = expectedHostKey), sftpRequestTimeoutMs = 180_000)
            .use { action(it) }
}

internal const val DALAPP_RPC_LIMIT = 8 * 1024 * 1024

/** JSch drains output on its receiver thread; never throw there or retain remote stderr. */
internal class DalappOutput(private val discard: Boolean = false) : OutputStream() {
    private val bytes = ByteArrayOutputStream()
    private var overflow = false

    @Synchronized override fun write(b: Int) {
        if (!discard) {
            if (bytes.size() < DALAPP_RPC_LIMIT) bytes.write(b) else overflow = true
        }
    }

    @Synchronized override fun write(b: ByteArray, off: Int, len: Int) {
        if (!discard) {
            if (len <= DALAPP_RPC_LIMIT - bytes.size()) bytes.write(b, off, len) else overflow = true
        }
    }

    @Synchronized fun text(): String {
        if (overflow) throw IOException("Dalapp response is too large")
        return try {
            bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw IOException("Invalid Dalapp response encoding")
        }
    }
}

internal fun parseDalappRpc(output: String): JsonObject {
    val line = output.removeSuffix("\n").removeSuffix("\r")
    if ('\n' in line || '\r' in line) throw IOException("Expected one Dalapp response line")
    // Do not chain parsing exceptions: serialization errors may include private input fragments.
    return try { Json.parseToJsonElement(line) as? JsonObject } catch (_: IllegalArgumentException) { null }
        ?: throw IOException("Invalid Dalapp response")
}

internal fun parseDalappInspection(output: String): DalappHostInspection {
    val rows = output.trimEnd('\r', '\n').lines()
    val keys = listOf("os", "arch", "java", "systemd", "linger", "installed", "running", "bytes", "tools", "conflict", "pending")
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
        var launcher = false
        for (entry in zip.entries().asSequence()) {
            val name = entry.name.removeSuffix("/")
            if (name != "dalapp-server" && !name.startsWith("dalapp-server/")) throw IOException("Invalid Dalapp archive root")
            if (name.split('/').any { it == ".." || it == "." || it.isEmpty() } ||
                name.any { it == '\\' || it.isISOControl() } || !paths.add(name)) {
                throw IOException("Invalid Dalapp archive entry")
            }
            if (name == "dalapp-server/bin/dalapp-server" && !entry.isDirectory) launcher = true
        }
        if (!launcher) throw IOException("Missing Dalapp launcher")
    }
}
