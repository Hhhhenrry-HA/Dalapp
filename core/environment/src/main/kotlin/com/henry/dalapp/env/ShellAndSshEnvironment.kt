package com.henry.dalapp.env

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.PreparedTool
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.Security
import java.util.Properties
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

private class SshCommandUnconfirmed(cause: Exception) : java.io.IOException("SSH 命令结果未确认，请先核对服务器上的执行情况。", cause)

@Serializable
data class ShellExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
)

/** The approval directory and the action that rechecks it must come from the same endpoint. */
class PreparedCommand(val directory: String, val execute: suspend () -> ShellExecResult)

interface ShellExecutionPort {
    suspend fun prepareCommand(
        command: String,
        relativeWorkingDir: String = "",
        timeoutMs: Long = 30_000L,
    ): PreparedCommand

    suspend fun openInteractiveTerminal(cols: Int = 80, rows: Int = 24): InteractiveTerminalSession
}

interface InteractiveTerminalSession : Closeable {
    val label: String
    val output: SharedFlow<String>
    val isConnected: Boolean
    suspend fun writeLine(line: String)
    suspend fun writeRaw(text: String)
    fun resize(cols: Int, rows: Int)
}

@Serializable
enum class SshAuthType {
    PASSWORD,
    PRIVATE_KEY,
}

private val assistantHostKeyPattern = Regex("SHA256:[A-Za-z0-9+/]{43}")

@Serializable
data class SshEnvironmentConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    val port: Int = 22,
    val username: String,
    val authType: SshAuthType = SshAuthType.PASSWORD,
    val password: String = "",
    val privateKeyPem: String = "",
    val passphrase: String = "",
    val remoteRootDir: String = "",
    val updatedAt: Long = System.currentTimeMillis(),
    // Device-local consent lives on the SSH row, never in a portable backup.
    @kotlinx.serialization.Transient val assistantHostKey: String? = null,
    @kotlinx.serialization.Transient val assistantIds: Set<String> = emptySet(),
) {
    // Host identity is independent of which assistants may use this device.
    val hostVerified: Boolean get() = assistantHostKey?.matches(assistantHostKeyPattern) == true
    override fun toString() = "SshEnvironmentConfig($id)"

    val assistantAllowed: Boolean
        get() = id.isNotBlank() && id != LOCAL_WORKSPACE_ID &&
            hostVerified &&
            assistantIds.isNotEmpty() && assistantIds.none { it.isBlank() }

    fun allowsAssistant(id: String): Boolean = assistantAllowed && id in assistantIds
}

/**
 * 为本地应用工作区补充真实 Shell 命令执行与交互终端会话（基于 Android `/system/bin/sh` 或主机 shell）。
 */
class LocalShellPort(
    private val workspaceRoot: File,
    private val displayName: String = "本机工作区",
) : ShellExecutionPort {

    private fun resolveShellCommand(command: String): List<String> {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        return when {
            os.contains("win") -> listOf("cmd.exe", "/c", command)
            File("/system/bin/sh").canExecute() -> listOf("/system/bin/sh", "-c", command)
            else -> listOf("/bin/sh", "-c", command)
        }
    }

    private fun resolveInteractiveShell(): List<String> {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        return when {
            os.contains("win") -> listOf("cmd.exe")
            File("/system/bin/sh").canExecute() -> listOf("/system/bin/sh")
            else -> listOf("/bin/sh")
        }
    }

    override suspend fun prepareCommand(
        command: String,
        relativeWorkingDir: String,
        timeoutMs: Long,
    ): PreparedCommand = withContext(Dispatchers.IO) {
        val relative = relativePath(relativeWorkingDir, allowRoot = true)
        val root = workspaceRoot.canonicalFile
        val workDir = root.resolve(relative)
        // Never create a directory or silently follow a link while preparing the approval.
        if (workDir.canonicalFile != workDir) throw SecurityException("Working directory is an alias")
        PreparedCommand(relative.ifEmpty { "." }) { exec(command, root, workDir, timeoutMs) }
    }

    private suspend fun exec(command: String, root: File, workDir: File, timeoutMs: Long): ShellExecResult = withContext(Dispatchers.IO) {
        if (workspaceRoot.canonicalFile != root || workDir.canonicalFile != workDir) {
            throw SecurityException("Working directory changed")
        }
        if (!workDir.isDirectory && !workDir.mkdirs()) throw java.io.IOException("Cannot create working directory")
        val process = ProcessBuilder(resolveShellCommand(command))
            .directory(workDir)
            .apply {
                environment()["HOME"] = root.path
                environment()["PWD"] = workDir.path
            }
            .start()

        val stdoutBuf = StringBuilder()
        val stderrBuf = StringBuilder()
        val outThread = Thread {
            runCatching {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                    val chunk = CharArray(2048)
                    while (true) {
                        val n = r.read(chunk)
                        if (n <= 0) break
                        if (stdoutBuf.length < 40_000) stdoutBuf.append(chunk, 0, n)
                    }
                }
            }
        }
        val errThread = Thread {
            runCatching {
                process.errorStream.bufferedReader(Charsets.UTF_8).use { r ->
                    val chunk = CharArray(2048)
                    while (true) {
                        val n = r.read(chunk)
                        if (n <= 0) break
                        if (stderrBuf.length < 20_000) stderrBuf.append(chunk, 0, n)
                    }
                }
            }
        }
        outThread.start()
        errThread.start()

        val finished = process.waitFor(timeoutMs.coerceIn(1_000L, 120_000L), TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
        }
        outThread.join(1_500L)
        errThread.join(1_500L)
        ShellExecResult(
            exitCode = if (finished) process.exitValue() else -1,
            stdout = stdoutBuf.toString(),
            stderr = stderrBuf.toString(),
            timedOut = !finished,
        )
    }

    override suspend fun openInteractiveTerminal(cols: Int, rows: Int): InteractiveTerminalSession = withContext(Dispatchers.IO) {
        val root = workspaceRoot.canonicalFile
        if (!root.exists()) root.mkdirs()
        val process = ProcessBuilder(resolveInteractiveShell())
            .directory(root)
            .redirectErrorStream(true)
            .apply {
                environment()["HOME"] = root.canonicalPath
                environment()["TERM"] = "xterm-256color"
            }
            .start()
        ProcessInteractiveSession(
            label = "$displayName (本机 Shell)",
            process = process,
            input = process.inputStream,
            outputStream = process.outputStream,
        )
    }
}

private class ProcessInteractiveSession(
    override val label: String,
    private val process: Process,
    private val input: InputStream,
    private val outputStream: OutputStream,
) : InteractiveTerminalSession {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _output = MutableSharedFlow<String>(replay = 64, extraBufferCapacity = 256)
    override val output: SharedFlow<String> = _output.asSharedFlow()

    override val isConnected: Boolean
        get() = process.isAlive

    private val readerJob: Job = scope.launch {
        _output.emit("[已连接 $label]\n")
        val buf = ByteArray(4096)
        runCatching {
            while (isActive) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) _output.emit(String(buf, 0, n, StandardCharsets.UTF_8))
            }
        }
        _output.emit("\n[会话已结束]\n")
    }

    override suspend fun writeLine(line: String) = writeRaw("$line\n")

    override suspend fun writeRaw(text: String) = withContext(Dispatchers.IO) {
        if (!process.isAlive) return@withContext
        outputStream.write(text.toByteArray(StandardCharsets.UTF_8))
        outputStream.flush()
    }

    override fun resize(cols: Int, rows: Int) = Unit

    override fun close() {
        readerJob.cancel()
        runCatching { outputStream.close() }
        runCatching { input.close() }
        runCatching { process.destroyForcibly() }
        scope.cancel()
    }
}

/**
 * 远程 SSH / VPS 完整工作区后端（基于官方 com.github.mwiede:jsch + BouncyCastle）。
 *
 * 吸收关键稳定性经验：
 * 1. SFTP Channel 非线程安全，所有 SFTP 文件操作通过可中断 ReentrantLock 严格串行化；
 * 2. 通道被打断或异常时主动关闭并重开，避免后续请求读到错位响应；
 * 3. 命令走 ChannelExec，交互终端走独立 ChannelShell（支持 xterm-256color 与 resize）。
 */
class SshRemoteWorkspace(
    val config: SshEnvironmentConfig,
    private val connectTimeoutMs: Int = 15_000,
    private val sftpRequestTimeoutMs: Long = 30_000L,
    fileMutex: Mutex = Mutex(),
) : WorkspacePort, ShellExecutionPort, Closeable {

    init { require(sftpRequestTimeoutMs > 0L) }

    companion object {
        suspend fun hostFingerprint(host: String, port: Int): String = probeHostKey(host, port)

        init {
            // 确保 Ed25519 / 现代 OpenSSH 密钥在 Android/JVM 上均可用
            if (Security.getProvider("BC") == null) {
                runCatching { Security.addProvider(BouncyCastleProvider()) }
            }
        }
    }

    private val sessionLock = ReentrantLock()
    private val sessionState = Any()
    @Volatile private var dalappClosed = false
    private val sftpLock = ReentrantLock()
    @Volatile private var session: Session? = null
    @Volatile private var sftpChannel: ChannelSftp? = null
    @Volatile private var cachedRootDir: String = config.remoteRootDir.trim()

    override val status: EnvironmentStatus
        get() = EnvironmentStatus(
            id = config.id,
            name = config.name,
            kind = EnvironmentKind.SSH_REMOTE,
            rootPath = cachedRootDir.ifBlank { "${config.username}@${config.host}:${config.port}" },
            ready = true,
        )

    private val sftp = SftpFiles(object : SftpConnection {
        override suspend fun <T> withChannel(block: (ChannelSftp) -> T): T =
            runInterruptible(Dispatchers.IO) { withSftp(block) }
    }, ::resolveRemoteRoot)
    override val files = FileSpace(sftp, fileMutex)

    private fun ensureSession(): Session {
        sessionLock.lockInterruptibly()
        try {
            check(!dalappClosed)
            val existing = session
            if (existing != null && existing.isConnected) return existing

            if (!config.hostVerified) throw SshHostUnverified()
            val jsch = JSch()
            if (config.authType == SshAuthType.PRIVATE_KEY && config.privateKeyPem.isNotBlank()) {
                val keyBytes = config.privateKeyPem.toByteArray(StandardCharsets.UTF_8)
                val passBytes = config.passphrase.takeIf { it.isNotEmpty() }?.toByteArray(StandardCharsets.UTF_8)
                jsch.addIdentity("dalapp-${config.id}", keyBytes, null, passBytes)
            }

            val keys = AssistantHostKeys(jsch, checkNotNull(config.assistantHostKey))
            jsch.setHostKeyRepository(keys)
            val newSession = jsch.getSession(config.username.trim(), config.host.trim(), config.port)
            if (config.authType == SshAuthType.PASSWORD && config.password.isNotEmpty()) {
                newSession.setPassword(config.password)
            }
            val props = Properties().apply {
                put("StrictHostKeyChecking", "yes")
                put("PreferredAuthentications", "publickey,keyboard-interactive,password")
            }
            newSession.setConfig(props)
            newSession.serverAliveInterval = 25_000
            newSession.serverAliveCountMax = 3
            try {
                newSession.connect(connectTimeoutMs)
            } catch (error: Exception) {
                newSession.disconnect()
                if (keys.observed != null && keys.observed != config.assistantHostKey) {
                    throw SshHostChanged()
                }
                throw java.io.IOException("SSH 连接失败，请检查网络和登录凭据。")
            }
            val accepted = synchronized(sessionState) {
                if (dalappClosed) false else { session = newSession; true }
            }
            if (!accepted) {
                newSession.disconnect()
                throw java.io.IOException("Dalapp SSH connection was retired")
            }
            return newSession
        } finally {
            sessionLock.unlock()
        }
    }

    private fun <T> withSftp(block: (ChannelSftp) -> T): T {
        sftpLock.lockInterruptibly()
        try {
            val s = ensureSession()
            val open = sftpChannel?.takeIf { it.isConnected }
            val ch = open ?: s.openChannel("sftp") as ChannelSftp
            return try {
                sftpWithDeadline(ch, sftpRequestTimeoutMs) {
                    if (open == null) {
                        ch.connect(connectTimeoutMs)
                        sftpChannel = ch
                    }
                    block(ch)
                }
            } catch (e: SftpRequestTimeout) {
                // The watchdog owns closing this channel. Rollback or the next
                // operation must open a fresh one, even if the reply arrives late.
                sftpChannel = null
                throw e
            } catch (e: Exception) {
                val interrupted = Thread.currentThread().isInterrupted || generateSequence<Throwable>(e) { it.cause }
                    .any { it is InterruptedException || it is InterruptedIOException }
                val status = (e as? SftpException)?.id
                if (interrupted || !ch.isConnected || status == ChannelSftp.SSH_FX_NO_CONNECTION ||
                    status == ChannelSftp.SSH_FX_CONNECTION_LOST || status == ChannelSftp.SSH_FX_BAD_MESSAGE) {
                    runCatching { ch.disconnect() }
                    sftpChannel = null
                }
                throw e
            }
        } finally {
            sftpLock.unlock()
        }
    }

    private fun resolveRemoteRoot(sftp: ChannelSftp): String {
        val current = cachedRootDir.trim()
        if (current.isNotEmpty()) return current.trimEnd('/').ifEmpty { "/" }
        val home = sftp.home.trimEnd('/').ifEmpty { "/" }
        cachedRootDir = home
        return home
    }

    suspend fun testConnection(): String = withContext(Dispatchers.IO) {
        // An explicitly requested manual login test also works on a server without the SFTP subsystem.
        val cd = config.remoteRootDir.trim().takeIf { it.isNotEmpty() }?.let { "cd ${shellSingleQuote(it)} || exit 1\n" }.orEmpty()
        val res = exec(cd + "uname -sr && pwd", timeoutMs = 15_000L)
        if (res.exitCode != 0 && res.stdout.isBlank()) {
            throw IllegalStateException(res.stderr.ifBlank { "SSH 连接测试返回退出码 ${res.exitCode}" })
        }
        res.stdout.trim()
    }

    data class RemoteEntry(
        val path: String,
        val isDirectory: Boolean,
        val sizeBytes: Long,
    )

    suspend fun listDir(path: String = ""): List<RemoteEntry> = files.exclusive {
        files.view.list(relativePath(path, allowRoot = true))
            .map { RemoteEntry(it.path, it.directory && !it.blocked, it.size) }
            .sortedWith(compareBy<RemoteEntry> { !it.isDirectory }.thenBy { it.path })
    }

    override suspend fun prepareCommand(
        command: String,
        relativeWorkingDir: String,
        timeoutMs: Long,
    ): PreparedCommand {
        val relative = relativePath(relativeWorkingDir, allowRoot = true)
        val directory = sftp.commandDirectory(relative)
        val quoted = shellSingleQuote(directory)
        return PreparedCommand(directory) {
            // Revalidate the pinned root and every component, then use only the approved absolute path.
            if (sftp.commandDirectory(relative) != directory) throw SecurityException("Working directory changed")
            // A failed cd or a redirected directory must stop the whole script, including later lines.
            exec("cd -P $quoted || exit 1\n[ \"\$(pwd -P)\" = $quoted ] || exit 1\n$command", timeoutMs)
        }
    }

    private suspend fun exec(command: String, timeoutMs: Long): ShellExecResult = runInterruptible(Dispatchers.IO) {
        val channel = ensureSession().openChannel("exec") as ChannelExec
        try {
            channel.setCommand(command)
            val stdoutBaos = ByteArrayOutputStream()
            val stderrBaos = ByteArrayOutputStream()
            channel.outputStream = stdoutBaos
            channel.setErrStream(stderrBaos)
            try {
                channel.connect(connectTimeoutMs)
            } catch (e: com.jcraft.jsch.JSchException) {
                // The exec request may have reached the server even if its acknowledgement did not.
                throw SshCommandUnconfirmed(e)
            }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(1_000L, 120_000L))
            while (!channel.isClosed && System.nanoTime() - deadline < 0L) Thread.sleep(50L)
            val timedOut = !channel.isClosed
            ShellExecResult(
                exitCode = if (timedOut) -1 else channel.exitStatus,
                stdout = stdoutBaos.toString(StandardCharsets.UTF_8.name()).take(40_000),
                stderr = stderrBaos.toString(StandardCharsets.UTF_8.name()).take(20_000),
                timedOut = timedOut,
            )
        } finally {
            channel.disconnect()
        }
    }

    // Separate management channels share the SSH handshake, never the workspace's shell or logs.
    internal suspend fun dalappUpload(archive: File, path: String) = runInterruptible(Dispatchers.IO) {
        withSftp { channel -> archive.inputStream().use { channel.put(it, path) } }
    }

    internal suspend fun dalappExec(command: String, input: ByteArray?, timeoutMs: Long): String =
        runInterruptible(Dispatchers.IO) {
            val channel = ensureSession().openChannel("exec") as ChannelExec
            val stdout = DalappOutput()
            try {
                channel.setCommand(command)
                channel.setInputStream(input?.inputStream())
                channel.setOutputStream(stdout)
                channel.setErrStream(DalappOutput(discard = true))
                try {
                    channel.connect(connectTimeoutMs)
                } catch (_: com.jcraft.jsch.JSchException) {
                    throw DalappHostOperationUnconfirmed()
                }
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                while (!channel.isClosed && System.nanoTime() - deadline < 0L) Thread.sleep(25L)
                if (!channel.isClosed || channel.exitStatus == -1) throw DalappHostOperationUnconfirmed()
                if (channel.exitStatus != 0) throw DalappHostCommandFailed(channel.exitStatus)
                stdout.text()
            } finally {
                channel.disconnect()
            }
        }

    /** The fleet owns this channel until its SSH lease is retired. Never reconnect it implicitly. */
    internal fun openDalappBridge(): DalappBridge {
        val channel = ensureSession().openChannel("exec") as ChannelExec
        try {
            channel.setCommand(DalappHostScripts.rpc)
            channel.setErrStream(DalappOutput(discard = true))
            val bridge = DalappBridge(channel.inputStream, channel.outputStream, channel::disconnect)
            channel.connect(connectTimeoutMs)
            return bridge
        } catch (failure: Throwable) {
            channel.disconnect()
            throw failure
        }
    }

    /** An invalidated RPC lease must not reconnect, even if its handshake was already in progress. */
    internal fun retireDalappConnection() {
        val previous = synchronized(sessionState) {
            dalappClosed = true
            session.also { session = null }
        }
        previous?.disconnect()
    }

    override suspend fun openInteractiveTerminal(cols: Int, rows: Int): InteractiveTerminalSession = withContext(Dispatchers.IO) {
        val s = ensureSession()
        val channel = s.openChannel("shell") as ChannelShell
        channel.setPtyType("xterm-256color")
        channel.setPtySize(cols.coerceAtLeast(20), rows.coerceAtLeast(10), 0, 0)
        val ins = channel.inputStream
        val outs = channel.outputStream
        channel.connect(connectTimeoutMs)
        val sessionWrapper = SshInteractiveSession(
            label = "${config.name} (${config.username}@${config.host})",
            channel = channel,
            input = ins,
            outputStream = outs,
        )
        if (cachedRootDir.isNotBlank()) {
            sessionWrapper.writeLine("cd ${shellSingleQuote(cachedRootDir)}")
        }
        sessionWrapper
    }

    override fun close() {
        runCatching { sftpChannel?.disconnect() }
        sftpChannel = null
        runCatching { session?.disconnect() }
        session = null
    }

    private fun shellSingleQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"

}

private class SshInteractiveSession(
    override val label: String,
    private val channel: ChannelShell,
    private val input: InputStream,
    private val outputStream: OutputStream,
) : InteractiveTerminalSession {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _output = MutableSharedFlow<String>(replay = 64, extraBufferCapacity = 256)
    override val output: SharedFlow<String> = _output.asSharedFlow()

    override val isConnected: Boolean
        get() = channel.isConnected && !channel.isClosed

    private val readerJob: Job = scope.launch {
        _output.emit("[已通过 SSH 连接到 $label]\n")
        val buf = ByteArray(4096)
        runCatching {
            while (isActive && !channel.isClosed) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) _output.emit(String(buf, 0, n, StandardCharsets.UTF_8))
            }
        }
        _output.emit("\n[SSH 终端已断开]\n")
    }

    override suspend fun writeLine(line: String) = writeRaw("$line\n")

    override suspend fun writeRaw(text: String) = withContext(Dispatchers.IO) {
        if (!isConnected) return@withContext
        outputStream.write(text.toByteArray(StandardCharsets.UTF_8))
        outputStream.flush()
    }

    override fun resize(cols: Int, rows: Int) {
        runCatching { channel.setPtySize(cols.coerceAtLeast(20), rows.coerceAtLeast(10), 0, 0) }
    }

    override fun close() {
        readerJob.cancel()
        runCatching { outputStream.close() }
        runCatching { input.close() }
        runCatching { channel.disconnect() }
        scope.cancel()
    }
}

/** The same command contract is used by authorized SSH targets and isolated server commands. */
internal val shellDefinition = ToolDefinition(
    name = ToolNames.SHELL,
    description = "Run a command on the selected device. Returns ok, exitCode, timedOut, stdout and any stderr.",
    parametersSchema = buildJsonObject {
        put("type", JsonPrimitive("object"))
        put(
            "properties",
            buildJsonObject {
                put("command", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Shell command to execute")) })
                put("working_dir", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Optional relative working directory")) })
                put("timeout_ms", buildJsonObject { put("type", JsonPrimitive("integer")); put("description", JsonPrimitive("Timeout in milliseconds (default 30000)")) })
            },
        )
        put("required", buildJsonArray { add(JsonPrimitive("command")) })
        put("additionalProperties", JsonPrimitive(false))
    },
    readOnly = false,
)

fun createShellAgentTool(shellPort: ShellExecutionPort): AgentTool = object : AgentTool {
    override val definition = shellDefinition
    override suspend fun execute(arguments: JsonObject): ToolExecutionResult = prepare(arguments).invoke()

    override suspend fun prepare(arguments: JsonObject): PreparedTool {
        fun invalid(message: String) = PreparedTool(ToolExecutionResult(ToolOutcomeStatus.FAILED, buildJsonObject {
            put("ok", JsonPrimitive(false))
            put("error", JsonPrimitive(message))
        }.toString()))
        val fields = definition.parametersSchema.getValue("properties").jsonObject
        if (arguments.keys.any { it !in fields }) return invalid("Unexpected shell arguments: ${arguments.keys - fields.keys}")
        val command = arguments["command"].patchString()?.trim().orEmpty()
        if (command.isEmpty()) return invalid("command must be a non-empty string")
        val workingDir = if ("working_dir" !in arguments) "" else arguments["working_dir"].patchString()
            ?: return invalid("working_dir must be a string")
        val timeout = if ("timeout_ms" !in arguments) 30_000L else (arguments["timeout_ms"] as? JsonPrimitive)
            ?.takeUnless { it.isString }?.longOrNull ?: return invalid("timeout_ms must be an integer")
        val timeoutMs = timeout.coerceIn(1_000L, 120_000L)
        val relative = try {
            relativePath(workingDir, allowRoot = true)
        } catch (_: SecurityException) {
            return invalid("working_dir must be relative to the workspace")
        }
        val prepared = shellPort.prepareCommand(command, relative, timeoutMs)
        val preview = buildJsonObject {
            put("command", JsonPrimitive(command))
            put("working_dir", JsonPrimitive(prepared.directory))
            put("timeout_ms", JsonPrimitive(timeoutMs))
        }
        return PreparedTool(preview) { runCommand(prepared) }
    }

    private suspend fun runCommand(prepared: PreparedCommand): ToolExecutionResult {
        val res = try {
            prepared.execute()
        } catch (_: SshCommandUnconfirmed) {
            currentCoroutineContext().ensureActive()
            return ToolExecutionResult(ToolOutcomeStatus.UNCONFIRMED, buildJsonObject {
                put("ok", JsonPrimitive(false))
                put("error", JsonPrimitive("command_outcome_unconfirmed"))
            }.toString())
        }
        val ok = !res.timedOut && res.exitCode == 0
        val unknown = res.timedOut || res.exitCode < 0
        return ToolExecutionResult(
            status = when {
                ok -> ToolOutcomeStatus.SUCCEEDED
                unknown -> ToolOutcomeStatus.UNCONFIRMED
                else -> ToolOutcomeStatus.FAILED
            },
            contentJson = buildJsonObject {
                put("ok", JsonPrimitive(ok))
                if (unknown) put("error", JsonPrimitive("command_outcome_unconfirmed"))
                put("exitCode", JsonPrimitive(res.exitCode))
                put("timedOut", JsonPrimitive(res.timedOut))
                put("stdout", JsonPrimitive(res.stdout))
                if (res.stderr.isNotBlank()) put("stderr", JsonPrimitive(res.stderr))
            }.toString(),
            summary = if (res.timedOut) "命令超时" else "退出码 ${res.exitCode}",
        )
    }
}
