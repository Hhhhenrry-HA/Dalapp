package com.henry.dalapp.env

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpATTRS
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.Security
import java.util.Properties
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

@Serializable
data class ShellExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
)

interface ShellExecutionPort {
    suspend fun executeCommand(
        command: String,
        relativeWorkingDir: String = "",
        timeoutMs: Long = 30_000L,
    ): ShellExecResult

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
)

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

    private fun resolveDir(relativeWorkingDir: String): File {
        val root = workspaceRoot.canonicalFile
        if (!root.exists()) root.mkdirs()
        val cleaned = relativeWorkingDir.trim().removePrefix("/").removePrefix("\\")
        if (cleaned.isEmpty() || cleaned == ".") return root
        val candidate = File(root, cleaned).canonicalFile
        val within = candidate.path == root.path || candidate.path.startsWith(root.path + File.separator)
        if (!within) throw SecurityException("Working directory escapes workspace root: $relativeWorkingDir")
        if (!candidate.exists()) candidate.mkdirs()
        return candidate
    }

    override suspend fun executeCommand(
        command: String,
        relativeWorkingDir: String,
        timeoutMs: Long,
    ): ShellExecResult = withContext(Dispatchers.IO) {
        val workDir = resolveDir(relativeWorkingDir)
        val process = ProcessBuilder(resolveShellCommand(command))
            .directory(workDir)
            .apply {
                environment()["HOME"] = workspaceRoot.canonicalPath
                environment()["PWD"] = workDir.canonicalPath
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
) : WorkspacePort, ShellExecutionPort, Closeable {

    companion object {
        init {
            // 确保 Ed25519 / 现代 OpenSSH 密钥在 Android/JVM 上均可用
            if (Security.getProvider("BC") == null) {
                runCatching { Security.addProvider(BouncyCastleProvider()) }
            }
        }
    }

    private val sessionLock = ReentrantLock()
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

    override fun createTools(): List<AgentTool> = listOf(
        sshReadTool(),
        sshWriteTool(),
        sshEditTool(),
        sshListDirTool(),
        sshGlobTool(),
        sshGrepTool(),
    )

    private fun ensureSession(): Session {
        sessionLock.lockInterruptibly()
        try {
            val existing = session
            if (existing != null && existing.isConnected) return existing

            val jsch = JSch()
            if (config.authType == SshAuthType.PRIVATE_KEY && config.privateKeyPem.isNotBlank()) {
                val keyBytes = config.privateKeyPem.toByteArray(StandardCharsets.UTF_8)
                val passBytes = config.passphrase.takeIf { it.isNotEmpty() }?.toByteArray(StandardCharsets.UTF_8)
                jsch.addIdentity("dalapp-${config.id}", keyBytes, null, passBytes)
            }

            val newSession = jsch.getSession(config.username.trim(), config.host.trim(), config.port)
            if (config.authType == SshAuthType.PASSWORD && config.password.isNotEmpty()) {
                newSession.setPassword(config.password)
            }
            val props = Properties().apply {
                // 移动端个人直连默认接受新主机指纹，避免非交互环境直接卡死
                put("StrictHostKeyChecking", "no")
                put("PreferredAuthentications", "publickey,keyboard-interactive,password")
            }
            newSession.setConfig(props)
            newSession.serverAliveInterval = 25_000
            newSession.serverAliveCountMax = 3
            newSession.connect(connectTimeoutMs)
            session = newSession
            return newSession
        } finally {
            sessionLock.unlock()
        }
    }

    private fun <T> withSftp(block: (ChannelSftp) -> T): T {
        sftpLock.lockInterruptibly()
        try {
            val s = ensureSession()
            val ch = sftpChannel?.takeIf { it.isConnected } ?: run {
                val opened = s.openChannel("sftp") as ChannelSftp
                opened.connect(connectTimeoutMs)
                sftpChannel = opened
                opened
            }
            return try {
                block(ch)
            } catch (e: Exception) {
                if (e is InterruptedException || !ch.isConnected) {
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

    private fun resolveRemotePath(sftp: ChannelSftp, path: String): String {
        val cleaned = path.trim()
        if (cleaned.startsWith("/")) return cleaned
        val base = resolveRemoteRoot(sftp)
        if (cleaned.isEmpty() || cleaned == ".") return base
        return if (base == "/") "/$cleaned" else "$base/$cleaned"
    }

    suspend fun testConnection(): String = withContext(Dispatchers.IO) {
        val res = executeCommand("uname -sr && pwd", timeoutMs = 15_000L)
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

    data class RemoteGrepHit(
        val path: String,
        val line: Int,
        val preview: String,
    )

    suspend fun read(path: String, offsetLine: Int = 1, limitLines: Int = 400): String = withContext(Dispatchers.IO) {
        val raw = withSftp { sftp ->
            val remote = resolveRemotePath(sftp, path)
            val baos = ByteArrayOutputStream()
            sftp.get(remote, baos)
            baos.toString(StandardCharsets.UTF_8.name())
        }
        val lines = raw.split('\n')
        val start = (offsetLine - 1).coerceAtLeast(0)
        if (start >= lines.size) return@withContext "(end of file; total ${lines.size} lines)"
        val end = (start + limitLines.coerceIn(1, 2000)).coerceAtMost(lines.size)
        buildString {
            for (i in start until end) {
                append(i + 1).append(": ").append(lines[i].take(2000)).append('\n')
            }
            if (end < lines.size) append("... (${lines.size - end} more lines)")
        }
    }

    suspend fun write(path: String, content: String): String = withContext(Dispatchers.IO) {
        withSftp { sftp ->
            val remote = resolveRemotePath(sftp, path)
            ensureRemoteParentDirs(sftp, remote)
            val bytes = content.toByteArray(StandardCharsets.UTF_8)
            bytes.inputStream().use { ins -> sftp.put(ins, remote, ChannelSftp.OVERWRITE) }
            "Wrote ${bytes.size} bytes to $remote"
        }
    }

    suspend fun edit(path: String, oldText: String, newText: String, replaceAll: Boolean = false): String = withContext(Dispatchers.IO) {
        require(oldText.isNotEmpty()) { "old_text must not be empty" }
        withSftp { sftp ->
            val remote = resolveRemotePath(sftp, path)
            val baos = ByteArrayOutputStream()
            sftp.get(remote, baos)
            val current = baos.toString(StandardCharsets.UTF_8.name())
            val occurrences = countLiteralOccurrences(current, oldText)
            if (occurrences == 0) throw IllegalArgumentException("old_text not found in $remote")
            if (!replaceAll && occurrences > 1) {
                throw IllegalArgumentException("old_text matched $occurrences times in $remote; set replace_all=true or provide more context")
            }
            val updated = if (replaceAll) current.replace(oldText, newText) else current.replaceFirst(oldText, newText)
            updated.toByteArray(StandardCharsets.UTF_8).inputStream().use { ins ->
                sftp.put(ins, remote, ChannelSftp.OVERWRITE)
            }
            "Updated $remote (${if (replaceAll) occurrences else 1} replacement(s))"
        }
    }

    suspend fun listDir(path: String = ""): List<RemoteEntry> = withContext(Dispatchers.IO) {
        withSftp { sftp ->
            val remote = resolveRemotePath(sftp, path)
            @Suppress("UNCHECKED_CAST")
            val entries = sftp.ls(remote) as java.util.Vector<ChannelSftp.LsEntry>
            entries
                .filter { it.filename != "." && it.filename != ".." }
                .map { e ->
                    val attrs: SftpATTRS = e.attrs
                    val full = if (remote == "/") "/${e.filename}" else "$remote/${e.filename}"
                    RemoteEntry(
                        path = full,
                        isDirectory = attrs.isDir,
                        sizeBytes = attrs.size,
                    )
                }
                .sortedWith(compareBy<RemoteEntry> { !it.isDirectory }.thenBy { it.path })
        }
    }

    suspend fun glob(pattern: String): List<String> = withContext(Dispatchers.IO) {
        val safePattern = shellSingleQuote(pattern)
        val res = executeCommand("find . -maxdepth 5 -path $safePattern -o -name $safePattern 2>/dev/null | head -n 100")
        res.stdout.lineSequence().map { it.trim().removePrefix("./") }.filter { it.isNotBlank() }.toList()
    }

    suspend fun grep(query: String, relativeDir: String = ""): List<RemoteGrepHit> = withContext(Dispatchers.IO) {
        val safeQuery = shellSingleQuote(query)
        val target = if (relativeDir.isBlank()) "." else shellSingleQuote(relativeDir)
        val res = executeCommand("grep -rnI --color=never -E $safeQuery $target 2>/dev/null | head -n 80")
        res.stdout.lineSequence().mapNotNull { line ->
            val first = line.indexOf(':')
            if (first <= 0) return@mapNotNull null
            val second = line.indexOf(':', first + 1)
            if (second <= first) return@mapNotNull null
            val path = line.substring(0, first).removePrefix("./")
            val lineNo = line.substring(first + 1, second).toIntOrNull() ?: return@mapNotNull null
            val preview = line.substring(second + 1).trim().take(240)
            RemoteGrepHit(path = path, line = lineNo, preview = preview)
        }.toList()
    }

    private fun sshReadTool(): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = ToolNames.READ,
            description = "Read a text file from the remote SSH server with 1-based line numbers.",
            parametersSchema = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("path", buildJsonObject { put("type", JsonPrimitive("string")) })
                        put("offset", buildJsonObject { put("type", JsonPrimitive("integer")) })
                        put("limit", buildJsonObject { put("type", JsonPrimitive("integer")) })
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("path")) })
            },
            readOnly = true,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            val path = arguments["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val offset = arguments["offset"]?.jsonPrimitive?.intOrNull ?: 1
            val limit = arguments["limit"]?.jsonPrimitive?.intOrNull ?: 400
            val text = read(path, offset, limit)
            return ToolExecutionResult(
                status = ToolOutcomeStatus.SUCCEEDED,
                contentJson = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("path", JsonPrimitive(path))
                    put("content", JsonPrimitive(text))
                }.toString(),
                summary = "已读取远程 $path",
            )
        }
    }

    private fun sshWriteTool(): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = ToolNames.WRITE,
            description = "Write or overwrite a UTF-8 file on the remote SSH server.",
            parametersSchema = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("path", buildJsonObject { put("type", JsonPrimitive("string")) })
                        put("content", buildJsonObject { put("type", JsonPrimitive("string")) })
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("path")); add(JsonPrimitive("content")) })
            },
            readOnly = false,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            val path = arguments["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val content = arguments["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val msg = write(path, content)
            return ToolExecutionResult(
                status = ToolOutcomeStatus.SUCCEEDED,
                contentJson = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("message", JsonPrimitive(msg))
                }.toString(),
                summary = "已写入远程 $path",
            )
        }
    }

    private fun sshEditTool(): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = ToolNames.EDIT,
            description = "Replace literal text in a remote SSH file.",
            parametersSchema = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("path", buildJsonObject { put("type", JsonPrimitive("string")) })
                        put("old_text", buildJsonObject { put("type", JsonPrimitive("string")) })
                        put("new_text", buildJsonObject { put("type", JsonPrimitive("string")) })
                        put("replace_all", buildJsonObject { put("type", JsonPrimitive("boolean")) })
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("path")); add(JsonPrimitive("old_text")); add(JsonPrimitive("new_text")) })
            },
            readOnly = false,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            val path = arguments["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val oldText = arguments["old_text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val newText = arguments["new_text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val replaceAll = arguments["replace_all"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true) == true
            val msg = edit(path, oldText, newText, replaceAll)
            return ToolExecutionResult(
                status = ToolOutcomeStatus.SUCCEEDED,
                contentJson = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("message", JsonPrimitive(msg))
                }.toString(),
                summary = "已修改远程 $path",
            )
        }
    }

    private fun sshListDirTool(): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = ToolNames.LIST_DIR,
            description = "List files and directories on the remote SSH server.",
            parametersSchema = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("path", buildJsonObject { put("type", JsonPrimitive("string")) })
                    },
                )
            },
            readOnly = true,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            val path = arguments["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val items = listDir(path)
            return ToolExecutionResult(
                status = ToolOutcomeStatus.SUCCEEDED,
                contentJson = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put(
                        "entries",
                        buildJsonArray {
                            items.forEach { e ->
                                add(
                                    buildJsonObject {
                                        put("path", JsonPrimitive(e.path))
                                        put("isDirectory", JsonPrimitive(e.isDirectory))
                                        put("sizeBytes", JsonPrimitive(e.sizeBytes))
                                    },
                                )
                            }
                        },
                    )
                }.toString(),
                summary = "列出远程目录 (${items.size} 项)",
            )
        }
    }

    private fun sshGlobTool(): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = ToolNames.GLOB,
            description = "Find files matching a pattern on the remote SSH server.",
            parametersSchema = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("pattern", buildJsonObject { put("type", JsonPrimitive("string")) })
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("pattern")) })
            },
            readOnly = true,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            val pattern = arguments["pattern"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val hits = glob(pattern)
            return ToolExecutionResult(
                status = ToolOutcomeStatus.SUCCEEDED,
                contentJson = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("matches", buildJsonArray { hits.forEach { add(JsonPrimitive(it)) } })
                }.toString(),
                summary = "远程匹配 ${hits.size} 个文件",
            )
        }
    }

    private fun sshGrepTool(): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = ToolNames.GREP,
            description = "Search text contents on the remote SSH server.",
            parametersSchema = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("query", buildJsonObject { put("type", JsonPrimitive("string")) })
                        put("path", buildJsonObject { put("type", JsonPrimitive("string")) })
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("query")) })
            },
            readOnly = true,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            val query = arguments["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val path = arguments["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val hits = grep(query, path)
            return ToolExecutionResult(
                status = ToolOutcomeStatus.SUCCEEDED,
                contentJson = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put(
                        "matches",
                        buildJsonArray {
                            hits.forEach { h ->
                                add(
                                    buildJsonObject {
                                        put("path", JsonPrimitive(h.path))
                                        put("line", JsonPrimitive(h.line))
                                        put("preview", JsonPrimitive(h.preview))
                                    },
                                )
                            }
                        },
                    )
                }.toString(),
                summary = "远程检索命中 ${hits.size} 处",
            )
        }
    }

    override suspend fun executeCommand(
        command: String,
        relativeWorkingDir: String,
        timeoutMs: Long,
    ): ShellExecResult = withContext(Dispatchers.IO) {
        val s = ensureSession()
        val channel = s.openChannel("exec") as ChannelExec
        val baseDir = cachedRootDir.trim()
        val cdPrefix = when {
            relativeWorkingDir.isNotBlank() && relativeWorkingDir.startsWith("/") ->
                "cd ${shellSingleQuote(relativeWorkingDir)} && "
            baseDir.isNotBlank() && relativeWorkingDir.isNotBlank() ->
                "cd ${shellSingleQuote("$baseDir/$relativeWorkingDir")} && "
            baseDir.isNotBlank() ->
                "cd ${shellSingleQuote(baseDir)} && "
            relativeWorkingDir.isNotBlank() ->
                "cd ${shellSingleQuote(relativeWorkingDir)} && "
            else -> ""
        }
        channel.setCommand(cdPrefix + command)
        val stdoutBaos = ByteArrayOutputStream()
        val stderrBaos = ByteArrayOutputStream()
        channel.outputStream = stdoutBaos
        channel.setErrStream(stderrBaos)
        channel.connect(connectTimeoutMs)

        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(1_000L, 120_000L)
        var timedOut = false
        while (!channel.isClosed) {
            if (System.currentTimeMillis() > deadline) {
                timedOut = true
                break
            }
            Thread.sleep(50L)
        }
        val exitCode = if (timedOut) -1 else channel.exitStatus
        runCatching { channel.disconnect() }
        ShellExecResult(
            exitCode = exitCode,
            stdout = stdoutBaos.toString(StandardCharsets.UTF_8.name()).take(40_000),
            stderr = stderrBaos.toString(StandardCharsets.UTF_8.name()).take(20_000),
            timedOut = timedOut,
        )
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

    private fun ensureRemoteParentDirs(sftp: ChannelSftp, remotePath: String) {
        val parent = remotePath.substringBeforeLast('/', "")
        if (parent.isBlank() || parent == "/") return
        val parts = parent.split('/').filter { it.isNotBlank() }
        var acc = if (remotePath.startsWith("/")) "" else "."
        for (part in parts) {
            acc = if (acc == ".") part else "$acc/$part"
            runCatching { sftp.stat(acc) }.onFailure {
                runCatching { sftp.mkdir(acc) }
            }
        }
    }

    private fun shellSingleQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"

    private fun countLiteralOccurrences(haystack: String, needle: String): Int {
        var count = 0
        var idx = 0
        while (true) {
            val found = haystack.indexOf(needle, idx)
            if (found < 0) break
            count++
            idx = found + needle.length
        }
        return count
    }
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

/**
 * 统一的 `shell` Agent 工具：无论当前绑定的是本机工作区还是远程 SSH，都走同一套参数契约与审批机制。
 */
fun createShellAgentTool(shellPort: ShellExecutionPort): AgentTool = object : AgentTool {
    override val definition = ToolDefinition(
        name = ToolNames.SHELL,
        description = "Execute a shell command in the active workspace environment (local sandbox or connected SSH server).",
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
        },
        readOnly = false,
    )

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
        val command = arguments["command"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (command.isEmpty()) {
            return ToolExecutionResult(
                status = ToolOutcomeStatus.FAILED,
                contentJson = buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("error", JsonPrimitive("command must not be empty"))
                }.toString(),
                summary = "空命令",
            )
        }
        val workingDir = arguments["working_dir"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val timeoutMs = arguments["timeout_ms"]?.jsonPrimitive?.intOrNull?.toLong() ?: 30_000L
        val res = shellPort.executeCommand(command, workingDir, timeoutMs)
        val ok = !res.timedOut && res.exitCode == 0
        return ToolExecutionResult(
            status = if (ok) ToolOutcomeStatus.SUCCEEDED else ToolOutcomeStatus.FAILED,
            contentJson = buildJsonObject {
                put("ok", JsonPrimitive(ok))
                put("exitCode", JsonPrimitive(res.exitCode))
                put("timedOut", JsonPrimitive(res.timedOut))
                put("stdout", JsonPrimitive(res.stdout))
                if (res.stderr.isNotBlank()) put("stderr", JsonPrimitive(res.stderr))
            }.toString(),
            summary = if (res.timedOut) "命令超时" else "退出码 ${res.exitCode}",
        )
    }
}
