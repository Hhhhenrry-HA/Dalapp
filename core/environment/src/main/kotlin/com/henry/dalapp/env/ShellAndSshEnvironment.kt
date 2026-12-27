package com.henry.dalapp.env

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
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
import org.bouncycastle.jce.provider.BouncyCastleProvider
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

internal class SshCommandUnconfirmed(cause: Exception) : java.io.IOException("SSH 命令结果未确认，请先核对服务器上的执行情况。", cause)

@Serializable
data class ShellExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
)

/** The approval directory and the action that rechecks it must come from the same endpoint. */
class PreparedCommand private constructor(val directory: String, internal val run: suspend (CommandCapture) -> ShellExecResult) {
    constructor(directory: String, execute: suspend () -> ShellExecResult) : this(directory, { capture ->
        execute().also { result ->
            capture.stdout.write(result.stdout.encodeToByteArray())
            capture.stderr.write(result.stderr.encodeToByteArray())
        }
    })

    suspend fun execute(): ShellExecResult = CommandCapture().use { run(it) }

    companion object {
        fun capturing(directory: String, run: suspend (CommandCapture) -> ShellExecResult) = PreparedCommand(directory, run)
    }
}

interface ShellExecutionPort {
    suspend fun prepareCommand(
        command: String,
        relativeWorkingDir: String = "",
        timeoutMs: Long = COMMAND_TIMEOUT_MS,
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
fun isSshHostFingerprint(value: String) = assistantHostKeyPattern.matches(value)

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
    val hostVerified: Boolean get() = assistantHostKey?.let(::isSshHostFingerprint) == true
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
        val used = java.util.concurrent.atomic.AtomicBoolean()
        PreparedCommand.capturing(relative.ifEmpty { "." }) { capture ->
            check(used.compareAndSet(false, true)) { "Prepared command was already used" }
            exec(command, root, workDir, timeoutMs, capture)
        }
    }

    private suspend fun exec(command: String, root: File, workDir: File, timeoutMs: Long, capture: CommandCapture): ShellExecResult = withContext(Dispatchers.IO) {
        if (workspaceRoot.canonicalFile != root || workDir.canonicalFile != workDir) {
            throw SecurityException("Working directory changed")
        }
        if (!workDir.isDirectory && !workDir.mkdirs()) throw java.io.IOException("Cannot create working directory")
        currentCoroutineContext().ensureActive()
        val process = ProcessBuilder(resolveShellCommand(command))
            .directory(workDir)
            .apply {
                environment()["HOME"] = root.path
                environment()["PWD"] = workDir.path
            }
            .start()
        collectShellProcess(process, timeoutMs, capture) {
            if (it.isAlive) {
                it.destroyForcibly()
                // Android's Process API can stop this shell, but cannot confirm its descendants.
                capture.markStopUnconfirmed()
            }
            if (!it.waitFor(2, TimeUnit.SECONDS)) capture.markStopUnconfirmed()
        }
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
    private val activeExecs = mutableSetOf<ChannelExec>()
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

    private var sessionRoute: java.net.InetSocketAddress? = null
    private fun ensureSession(): Session {
        sessionLock.lockInterruptibly()
        try {
            check(!dalappClosed)
            val existing = session
            if (existing != null && existing.isConnected) {
                if (sessionRoute == com.henry.dalapp.network.NetworkRoute.overrideFor(config.host.trim())) return existing
                existing.disconnect()
            }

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
            sessionRoute = newSession.useNetworkRoute(config.host.trim())
            if (config.authType == SshAuthType.PASSWORD && config.password.isNotEmpty()) {
                newSession.setPassword(config.password)
            }
            val props = Properties().apply {
                put("StrictHostKeyChecking", "yes")
                put("PreferredAuthentications", "publickey,keyboard-interactive,password")
            }
            newSession.setConfig(props)
            // Do not keep an otherwise idle local proxy alive with SSH keepalives.
            if (sessionRoute == null) {
                newSession.serverAliveInterval = 25_000
                newSession.serverAliveCountMax = 3
            }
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
                if (dalappClosed || !com.henry.dalapp.network.NetworkRoute.trackSession(
                        newSession, config.host.trim(), sessionRoute, Session::disconnect,
                    )) false else { session = newSession; true }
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
        val res = CommandCapture().use { exec(cd + "uname -sr && pwd", 15_000L, it) }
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
        val used = java.util.concurrent.atomic.AtomicBoolean()
        return PreparedCommand.capturing(directory) { capture ->
            check(used.compareAndSet(false, true)) { "Prepared command was already used" }
            // Revalidate the pinned root and every component, then use only the approved absolute path.
            if (sftp.commandDirectory(relative) != directory) throw SecurityException("Working directory changed")
            // A failed cd or a redirected directory must stop the whole script, including later lines.
            exec("cd -P $quoted || exit 1\n[ \"\$(pwd -P)\" = $quoted ] || exit 1\n$command", timeoutMs, capture)
        }
    }

    private suspend fun exec(command: String, timeoutMs: Long, capture: CommandCapture): ShellExecResult = withContext(Dispatchers.IO) {
        val channel = runInterruptible { ensureSession().openChannel("exec") as ChannelExec }
        capture.stopConfirmed = false
        try {
            synchronized(sessionState) {
                check(!dalappClosed)
                activeExecs.add(channel)
            }
            channel.setCommand(command)
            channel.outputStream = capture.stdout
            channel.setErrStream(capture.stderr)
            try {
                runInterruptible { channel.connect(connectTimeoutMs) }
            } catch (e: com.jcraft.jsch.JSchException) {
                // The exec request may have reached the server even if its acknowledgement did not.
                throw SshCommandUnconfirmed(e)
            }
            capture.started()
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(1_000L, COMMAND_MAX_TIMEOUT_MS))
            while (!channel.isClosed && System.nanoTime() - deadline < 0L) delay(25)
            val timedOut = !channel.isClosed
            capture.result(if (timedOut) -1 else channel.exitStatus, timedOut)
        } finally {
            try {
                withContext(NonCancellable) {
                    if (!channel.isClosed && channel.isConnected) {
                        // SSH signals are optional. A disconnect alone is not proof of termination.
                        if (requestRemoteStop(channel)) {
                            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
                            while (!channel.isClosed && System.nanoTime() - deadline < 0L) delay(25)
                        }
                    }
                    capture.stopConfirmed = channel.isClosed && channel.exitStatus >= 0
                }
            } finally {
                synchronized(sessionState) { activeExecs.remove(channel) }
                channel.disconnect()
            }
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
                synchronized(sessionState) { activeExecs.remove(channel) }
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
        val running = synchronized(sessionState) {
            dalappClosed = true
            activeExecs.toList()
        }
        // The owner is ending the turn. Try to stop the remote command before closing its transport.
        for (channel in running) {
            if (!channel.isClosed && channel.isConnected) {
                requestRemoteStop(channel)
            }
        }
        try { sftpChannel?.disconnect() } finally {
            sftpChannel = null
            retireDalappConnection()
        }
    }

    private fun requestRemoteStop(channel: ChannelExec): Boolean = try {
        channel.sendSignal("KILL")
        true
    } catch (_: Exception) {
        // Transport loss or an unsupported signal leaves the remote outcome unconfirmed.
        false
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
