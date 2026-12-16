package com.henry.dalapp.feature.environment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.InteractiveTerminalSession
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.env.SshRemoteWorkspace
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.session.ExecutionEnvironments
import com.henry.dalapp.session.SettingsState
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.MemoryDocEntity
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes

data class TerminalUiState(
    val sessionLabel: String = "",
    val outputText: String = "",
    val isConnected: Boolean = false,
    val isConnecting: Boolean = false,
)

/** 执行环境列表：本机与 SSH 服务器的切换、增删、测试。 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class EnvironmentsViewModel(
    private val repo: DalappRepository,
    private val environments: ExecutionEnvironments,
    private val workspace: LocalDirectoryWorkspace,
    settingsState: SettingsState,
    private val messages: UiMessages,
) : ViewModel() {
    private val settings = settingsState.settings
    val activeEnvironmentId: StateFlow<String?> = settings.map { it.activeEnvironmentId }
        .stateIn(viewModelScope, SharingStarted.Eagerly, settings.value.activeEnvironmentId)
    val sshEnvironments: StateFlow<List<SshEnvironmentConfig>> = environments.sshEnvironments

    fun select(environmentId: String?) {
        viewModelScope.launch {
            repo.preferences.update { it.copy(activeEnvironmentId = environmentId) }
            val label = if (environmentId == null) {
                workspace.status.name
            } else {
                sshEnvironments.value.firstOrNull { it.id == environmentId }?.name ?: "SSH 环境"
            }
            messages.toast("已切换执行环境为：$label")
        }
    }

    fun saveSsh(config: SshEnvironmentConfig) {
        viewModelScope.launch {
            repo.saveSshEnvironment(config)
            environments.invalidate(config.id)
            messages.toast("已保存 SSH 环境「${config.name}」")
        }
    }

    fun deleteSsh(id: String) {
        viewModelScope.launch {
            if (settings.value.activeEnvironmentId == id) {
                repo.preferences.update { it.copy(activeEnvironmentId = null) }
            }
            environments.invalidate(id)
            repo.deleteSshEnvironment(id)
            messages.toast("已删除 SSH 环境")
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

/** 交互式终端，连接当前执行环境。与 Activity 同生命周期：离开终端页不断开，切换执行环境时断开。 */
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

    init {
        // 切换执行环境时断开旧终端
        viewModelScope.launch {
            var first = true
            environments.activeStatus.collect {
                if (!first) close()
                first = false
            }
        }
    }

    fun connect() {
        viewModelScope.launch {
            close()
            val shellPort = environments.resolveActive().shell
            val envName = environments.activeStatus.value.name
            _state.value = TerminalUiState(
                sessionLabel = envName,
                outputText = "正在连接到 $envName …\n",
                isConnected = false,
                isConnecting = true,
            )
            runCatching { shellPort.openInteractiveTerminal() }
                .onSuccess { opened ->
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
        collectJob?.cancel()
        collectJob = null
        runCatching { session?.close() }
        session = null
        _state.value = _state.value.copy(isConnected = false, isConnecting = false)
    }

    override fun onCleared() {
        super.onCleared()
        close()
    }
}

/** 本机工作区文件浏览与编辑。路径都限制在工作区根目录内。 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class WorkspaceViewModel(
    private val repo: DalappRepository,
    private val workspace: LocalDirectoryWorkspace,
    private val environments: ExecutionEnvironments,
    private val session: ChatSession,
    private val messages: UiMessages,
) : ViewModel() {
    val status: StateFlow<EnvironmentStatus> = environments.activeStatus
    val memories: StateFlow<List<MemoryDocEntity>> =
        repo.observeMemories().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    suspend fun listRemoteEntries(expected: EnvironmentStatus, dir: String): List<SshRemoteWorkspace.RemoteEntry> {
        val remote = environments.resolveActive().workspace
        check(remote is SshRemoteWorkspace && remote.status.id == expected.id)
        return remote.listDir(dir)
    }

    private val root: File get() = File(workspace.status.rootPath).canonicalFile

    /** 把一段文字放进聊天输入框；调用方负责回到聊天页。 */
    fun quoteToChat(snippet: String) {
        session.draftInsertion.value = ChatSession.DraftInsertion(session.activeConversationId.value, snippet)
    }

    fun listEntries(relativeDir: String = ""): List<File> {
        val r = root
        if (!r.exists()) r.mkdirs()
        val target = resolve(relativeDir) ?: r
        if (!target.exists() || !target.isDirectory) return emptyList()
        return target.listFiles().orEmpty()
            .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
    }

    fun searchFiles(query: String): List<File> {
        val r = root
        if (!r.exists()) r.mkdirs()
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return r.walkTopDown()
            .filter { it.isFile }
            .filter { f ->
                val rel = r.toPath().relativize(f.canonicalFile.toPath()).toString().replace('\\', '/')
                rel.contains(q, ignoreCase = true)
            }
            .take(100)
            .toList()
    }

    fun readFile(relativePath: String): String? = workspaceResult(null) {
        val file = resolve(relativePath, exact = true) ?: return@workspaceResult null
        if (file.isFile) file.readText(Charsets.UTF_8) else null
    }

    suspend fun saveFile(relativePath: String, content: String, original: String?): Boolean =
        withContext(Dispatchers.IO) {
            workspaceResult(false) {
                val file = resolve(relativePath, exact = original != null) ?: return@workspaceResult false
                if (file == root) return@workspaceResult false
                if (original != null && (!file.isFile || file.readText(Charsets.UTF_8) != original)) {
                    return@workspaceResult false
                }
                val target = file.toPath()
                val parent = Files.createDirectories(target.parent)
                val staged = Files.createTempFile(parent, ".dalapp-", ".tmp")
                try {
                    if (file.isFile) Files.setPosixFilePermissions(staged, Files.getPosixFilePermissions(target))
                    Files.write(staged, content.toByteArray(Charsets.UTF_8))
                    // A new file may never replace a file created while the dialog was open.
                    if (original == null) Files.move(staged, target)
                    else Files.move(staged, target, ATOMIC_MOVE, REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(staged)
                }
                messages.toast("已保存 $relativePath")
                true
            }
        }

    fun createDirectory(relativePath: String): Boolean {
        val cleaned = relativePath.trim().removePrefix("/").removePrefix("\\")
        if (cleaned.isEmpty()) return false
        val dir = resolve(cleaned) ?: return false
        val ok = dir.mkdirs() || dir.isDirectory
        if (ok) messages.toast("已创建目录 $cleaned")
        return ok
    }

    fun renameEntry(oldRelativePath: String, newRelativePath: String): Boolean {
        val src = resolve(oldRelativePath) ?: return false
        val dst = resolve(newRelativePath) ?: return false
        if (!src.exists() || dst.exists()) return false
        dst.parentFile?.mkdirs()
        val ok = src.renameTo(dst)
        if (ok) messages.toast("已重命名为 ${newRelativePath.trim()}")
        return ok
    }

    suspend fun deleteEntry(relativePath: String, expected: BasicFileAttributes): Boolean =
        withContext(Dispatchers.IO) {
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

    suspend fun saveMemory(path: String, content: String, original: String?): Boolean = workspaceResult(false) {
        if (path.isBlank() || repo.memoryRepo.readMemory(path) != original) return@workspaceResult false
        repo.memoryRepo.writeMemory(path, content)
        messages.toast("已保存记忆文件")
        true
    }

    suspend fun deleteMemory(expected: MemoryDocEntity): Boolean = withContext(NonCancellable) {
        workspaceResult(false) {
            if (repo.observeMemories().first().none { it == expected } ||
                repo.memoryRepo.readMemory(expected.path) != expected.body
            ) return@workspaceResult false
            repo.memoryRepo.deleteMemory(expected.path)
            if (repo.memoryRepo.readMemory(expected.path) != null) return@workspaceResult false
            messages.toast("已删除记忆文件")
            true
        }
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
        val target = if (cleaned.isEmpty() || cleaned == ".") r else File(r, cleaned)
        val canonical = target.canonicalFile
        val within = canonical.path == r.path || canonical.path.startsWith(r.path + File.separator)
        return if (within) canonical else null
    }
}
