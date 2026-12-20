package com.henry.dalapp.feature.environment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.env.InteractiveTerminalSession
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.env.SshRemoteWorkspace
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.session.ExecutionEnvironments
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.MemoryDocEntity
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.henry.dalapp.env.isFileStagingPath
import kotlinx.coroutines.launch
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes

data class TerminalUiState(
    val sessionLabel: String = "",
    val outputText: String = "",
    val isConnected: Boolean = false,
    val isConnecting: Boolean = false,
)

/** 设备管理：保存连接信息与授权，不改变助手的运行设备。 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class EnvironmentsViewModel(
    private val repo: DalappRepository,
    private val environments: ExecutionEnvironments,
    private val messages: UiMessages,
) : ViewModel() {
    val sshEnvironments: StateFlow<List<SshEnvironmentConfig>> = environments.sshEnvironments

    private suspend fun changeSsh(change: suspend () -> Boolean): Boolean {
        try {
            if (!change()) {
                messages.toast("助手正在使用这台服务器，请先停止相关任务或等待任务结束。")
                return false
            }
            return true
        } catch (e: CancellationException) { throw e }
        catch (_: DalappRepository.SshEditConflict) {
            messages.toast("这台服务器的设置已变化，请重新打开配置并核对授权。")
            return false
        }
        catch (_: Exception) {
            messages.toast("无法更新 SSH 设置，请核对服务器列表后重试。")
            return false
        }
    }

    fun saveSsh(config: SshEnvironmentConfig, original: SshEnvironmentConfig?, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val saved = changeSsh { repo.saveSshEnvironment(config, original) }
            if (saved) messages.toast("已保存 SSH 连接「${config.name}」")
            onResult(saved)
        }
    }

    fun deleteSsh(id: String) {
        viewModelScope.launch {
            if (changeSsh { repo.deleteSshEnvironment(id) }) messages.toast("已删除 SSH 连接")
        }
    }

    fun testSsh(config: SshEnvironmentConfig, onResult: (Result<String>) -> Unit) {
        viewModelScope.launch {
            val res = runCatching {
                SshRemoteWorkspace(config).use { temp -> temp.testConnection() }
            }
            onResult(res)
        }
    }
}

/** 终端只连接打开页面时指定的设备；退出时一起关闭 SSH 会话。 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class TerminalViewModel(
    private val environments: ExecutionEnvironments,
) : ViewModel() {
    private val _state = MutableStateFlow(TerminalUiState())
    val state: StateFlow<TerminalUiState> = _state.asStateFlow()

    private var collectJob: Job? = null
    private var session: InteractiveTerminalSession? = null
    private var connecting: Any? = null

    private var remote: SshRemoteWorkspace? = null

    fun connect(assistantId: String?, sshId: String?) {
        require((assistantId == null) != (sshId == null))
        viewModelScope.launch {
            close()
            val attempt = Any()
            connecting = attempt
            val config = sshId?.let { id -> environments.sshEnvironments.value.singleOrNull { it.id == id } }
            val envName = config?.name ?: if (sshId == null) "本机" else "SSH"
            _state.value = TerminalUiState(
                sessionLabel = envName,
                outputText = "正在连接到 $envName …\n",
                isConnected = false,
                isConnecting = true,
            )
            runCatching {
                val shell = if (assistantId != null) environments.phone(assistantId).shell else {
                    SshRemoteWorkspace(checkNotNull(config) { "找不到这台服务器，请返回设备管理。" }).also { remote = it }
                }
                shell.openInteractiveTerminal()
            }
                .onSuccess { opened ->
                    if (connecting !== attempt) {
                        opened.close()
                        return@launch
                    }
                    connecting = null
                    session = opened
                    _state.value = TerminalUiState(
                        sessionLabel = opened.label,
                        outputText = "",
                        isConnected = true,
                        isConnecting = false,
                    )
                    collectJob = viewModelScope.launch {
                        opened.output.collect { chunk ->
                            val next = (_state.value.outputText + chunk).let { combined ->
                                if (combined.length > 60_000) combined.takeLast(50_000) else combined
                            }
                            _state.value = _state.value.copy(outputText = next, isConnected = opened.isConnected)
                        }
                    }
                }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    if (connecting !== attempt) return@launch
                    close()
                    _state.value = TerminalUiState(
                        sessionLabel = envName,
                        outputText = "终端连接失败：${err.message ?: "未知错误"}\n",
                        isConnected = false,
                        isConnecting = false,
                    )
                }
        }
    }

    fun sendCommand(command: String) {
        val s = session ?: return
        viewModelScope.launch {
            runCatching { s.writeLine(command) }
                .onFailure { err ->
                    _state.value = _state.value.copy(
                        outputText = _state.value.outputText + "\n[发送失败: ${err.message}]\n",
                        isConnected = s.isConnected,
                    )
                }
        }
    }

    fun sendRaw(raw: String) {
        val s = session ?: return
        viewModelScope.launch { runCatching { s.writeRaw(raw) } }
    }

    fun clearOutput() {
        _state.value = _state.value.copy(outputText = "")
    }

    fun close() {
        connecting = null
        collectJob?.cancel()
        collectJob = null
        runCatching { session?.close() }
        session = null
        remote?.close()
        remote = null
        _state.value = _state.value.copy(isConnected = false, isConnecting = false)
    }

    override fun onCleared() {
        super.onCleared()
        close()
    }
}

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class WorkspaceViewModel(
    private val repo: DalappRepository,
    environments: ExecutionEnvironments,
    private val session: ChatSession,
    private val messages: UiMessages,
) : ViewModel() {
    internal val servers = environments.sshEnvironments
    internal val assistants = session.conversations
    internal fun open(owner: String) = AssistantFiles(repo, messages, owner, repo.workspaceFor(owner))

    fun quoteToChat(owner: String, snippet: String) = session.prepareDraftInsertion(snippet, owner)
}

/** One visit captures a specific assistant's files. No operation consults the active chat. */
internal class AssistantFiles(
    private val repo: DalappRepository,
    private val messages: UiMessages,
    private val owner: String,
    private val workspace: LocalDirectoryWorkspace,
) {
    val status = workspace.status
    fun memories() = repo.observeMemories(owner)

    private val root: File get() = File(workspace.status.rootPath).canonicalFile

    fun listEntries(relativeDir: String = ""): List<File> {
        val r = root
        val target = resolve(relativeDir, exact = true) ?: return emptyList()
        if (!target.exists() || !target.isDirectory) return emptyList()
        return target.listFiles().orEmpty().filterNot { isFileStagingPath(it.name) || Files.isSymbolicLink(it.toPath()) }
            .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
    }

    fun searchFiles(query: String): List<File> {
        val r = root
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return r.walkTopDown()
            .onEnter { !isFileStagingPath(it.name) && !Files.isSymbolicLink(it.toPath()) }
            .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) && !isFileStagingPath(it.name) }
            .filter { f ->
                val rel = r.toPath().relativize(f.canonicalFile.toPath()).toString().replace('\\', '/')
                rel.contains(q, ignoreCase = true)
            }
            .take(100)
            .toList()
    }

    suspend fun readFile(relativePath: String): String? = workspaceResult(null) {
        workspace.files.readDocument(relativePath)
    }

    suspend fun saveFile(relativePath: String, content: String, original: String?): Boolean = workspaceResult(false) {
        if (!workspace.files.editDocument(relativePath, content) { it == original }) return@workspaceResult false
        messages.toast("已保存 $relativePath")
        true
    }

    suspend fun createDirectory(relativePath: String): Boolean = workspace.files.exclusive {
        workspaceResult(false) {
            val dir = resolve(relativePath) ?: return@workspaceResult false
            if (dir == root) return@workspaceResult false
            (dir.mkdirs() || dir.isDirectory).also { if (it) messages.toast("已创建目录 ${relativePath.trim()}") }
        }.also { if (!it) messages.toast("无法创建文件夹，请检查路径") }
    }

    /**
     * 从手机导入一个文件到 [relativeDir]；同名时自动加序号，不覆盖已有文件。
     * 返回最终相对路径，失败返回 null。
     */
    suspend fun importFile(relativeDir: String, displayName: String, open: () -> java.io.InputStream?): String? =
        workspace.files.exclusive {
            workspaceResult<String?>(null) {
                val dir = resolve(relativeDir, exact = true)?.takeIf { it.isDirectory } ?: return@workspaceResult null
                val base = safeFileName(displayName) ?: return@workspaceResult null
                val stem = base.substringBeforeLast('.', base)
                val ext = base.substringAfterLast('.', "").let { if (it.isEmpty() || it == base) "" else ".$it" }
                val target = generateSequence(1) { it + 1 }.take(100)
                    .map { n -> File(dir, if (n == 1) base else "$stem ($n)$ext") }
                    .firstOrNull { !it.exists() } ?: return@workspaceResult null
                val input = open() ?: return@workspaceResult null
                try {
                    input.use { src ->
                        Files.newOutputStream(target.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW).use { out ->
                            val buffer = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val n = src.read(buffer)
                                if (n < 0) break
                                total += n
                                check(total <= MessageAttachment.MAX_BYTES)
                                out.write(buffer, 0, n)
                            }
                        }
                    }
                } catch (e: Exception) {
                    target.delete()
                    throw e
                }
                target.relativeTo(root).invariantSeparatorsPath.also { messages.toast("已导入 $it") }
            }.also { if (it == null) messages.toast("导入失败。文件需小于 ${MessageAttachment.MAX_BYTES / (1024 * 1024)} MB，并且可以读取。") }
        }

    suspend fun renameEntry(oldRelativePath: String, newRelativePath: String): Boolean = workspace.files.exclusive {
        workspaceResult(false) {
            val src = resolve(oldRelativePath, exact = true) ?: return@workspaceResult false
            val dst = resolve(newRelativePath) ?: return@workspaceResult false
            if (src == root || !src.exists() || dst.exists()) return@workspaceResult false
            dst.parentFile?.mkdirs()
            src.renameTo(dst).also { if (it) messages.toast("已重命名为 ${newRelativePath.trim()}") }
        }.also { if (!it) messages.toast("无法重命名，请核对路径和目标名称") }
    }

    suspend fun deleteEntry(relativePath: String, expected: BasicFileAttributes): Boolean =
        workspace.files.exclusive {
            workspaceResult(false) {
                val r = root
                val raw = File(r, relativePath)
                val target = raw.canonicalFile
                if (target == r || !target.path.startsWith(r.path + File.separator) || target != raw) {
                    return@workspaceResult false
                }
                val current = Files.readAttributes(target.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if ((!current.isRegularFile && !current.isDirectory) ||
                    current.isDirectory != expected.isDirectory || current.fileKey() != expected.fileKey() ||
                    current.size() != expected.size() || current.creationTime() != expected.creationTime() ||
                    current.lastModifiedTime() != expected.lastModifiedTime()
                ) return@workspaceResult false
                // Files.delete refuses non-empty directories, including ones populated during the undo window.
                Files.delete(target.toPath())
                messages.toast("已删除 $relativePath")
                true
            }
        }

    internal suspend fun saveMemory(path: String, content: String, original: String?): Boolean = workspaceResult(false) {
        if (repo.workspaceFor(owner) !== workspace || path.isBlank() || !repo.memoryFor(owner).saveIfCurrent(path, content, original)) {
            return@workspaceResult false
        }
        messages.toast("已保存记忆文件")
        true
    }

    internal suspend fun deleteMemory(expected: MemoryDocEntity): Boolean = workspaceResult(false) {
        if (repo.workspaceFor(owner) !== workspace || !repo.memoryFor(owner).deleteIfCurrent(expected)) return@workspaceResult false
        messages.toast("已删除记忆文件")
        true
    }

    private inline fun <T> workspaceResult(fallback: T, operation: () -> T): T = try {
        operation()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        fallback
    }

    private fun resolve(relativePath: String, exact: Boolean = false): File? {
        val r = root
        val cleaned = if (exact) relativePath else relativePath.trim().removePrefix("/").removePrefix("\\")
        if (isFileStagingPath(cleaned)) return null
        val target = if (cleaned.isEmpty() || cleaned == ".") r else File(r, cleaned)
        val canonical = target.canonicalFile
        val within = canonical.path == r.path || canonical.path.startsWith(r.path + File.separator)
        return if (within && target == canonical && !isFileStagingPath(canonical.relativeTo(r).invariantSeparatorsPath)) canonical else null
    }
}
