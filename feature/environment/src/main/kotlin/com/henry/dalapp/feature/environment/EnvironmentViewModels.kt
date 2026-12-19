package com.henry.dalapp.feature.environment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.InteractiveTerminalSession
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.env.SshRemoteWorkspace
import com.henry.dalapp.session.AssistantEditorScope
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.session.currentAssistant
import com.henry.dalapp.session.observeAssistant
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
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
            val target = sshEnvironments.value.firstOrNull { it.id == environmentId }
            if (environmentId != null && target == null) {
                messages.toast("找不到这台服务器，请重新选择。")
                return@launch
            }
            try {
                repo.preferences.update { it.copy(activeEnvironmentId = environmentId) }
                messages.toast(if (target?.assistantAllowed == false) "${target.name} 仅供手动使用，助手没有默认工作区。"
                    else "下一轮默认使用${target?.name ?: workspace.status.name}")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { messages.toast("未能保存默认工作区，请重试。") }
        }
    }

    private suspend fun changeSsh(id: String, change: suspend () -> Boolean): Boolean {
        try {
            if (!change()) {
                messages.toast("助手正在使用这台服务器，请先停止相关任务或等待任务结束。")
                return false
            }
            environments.invalidate(id)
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
            val saved = changeSsh(config.id) { repo.saveSshEnvironment(config, original) }
            if (saved) messages.toast("已保存 SSH 工作区「${config.name}」")
            onResult(saved)
        }
    }

    fun deleteSsh(id: String) {
        viewModelScope.launch {
            if (changeSsh(id) { repo.deleteSshEnvironment(id) }) messages.toast("已删除 SSH 工作区")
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
    private var connecting: Any? = null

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
            val attempt = Any()
            connecting = attempt
            val expected = environments.activeStatus.value
            val envName = expected.name
            _state.value = TerminalUiState(
                sessionLabel = envName,
                outputText = "正在连接到 $envName …\n",
                isConnected = false,
                isConnecting = true,
            )
            runCatching {
                val manual = environments.forManualUse()
                check(manual.workspace.status.id == expected.id) { "工作区已切换，请重新连接。" }
                manual.shell.openInteractiveTerminal()
            }
                .onSuccess { opened ->
                    if (connecting !== attempt || expected != environments.activeStatus.value) {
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
                    if (connecting !== attempt || expected != environments.activeStatus.value) return@launch
                    connecting = null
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
        _state.value = _state.value.copy(isConnected = false, isConnecting = false)
    }

    override fun onCleared() {
        super.onCleared()
        close()
    }
}

internal data class WorkspaceMemories(
    val scope: AssistantEditorScope? = null,
    val docs: List<MemoryDocEntity>? = null,
    val readFailed: Boolean = false,
)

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
    internal val assistant = session.observeAssistant()
        .stateIn(viewModelScope, SharingStarted.Eagerly, session.currentAssistant())
    private val memoryRetry = MutableStateFlow(0)
    private val _memories = MutableStateFlow(WorkspaceMemories())
    internal val memories = _memories.asStateFlow()

    init {
        viewModelScope.launch {
            combine(assistant.map { it?.id }.distinctUntilChanged(), memoryRetry) { owner, _ -> owner }
                .collectLatest { owner ->
                    val scope = owner?.let(::AssistantEditorScope)
                    _memories.value = WorkspaceMemories(scope)
                    if (scope != null) {
                        try {
                            repo.observeMemories(scope.ownerId).collect { docs ->
                                if (isCurrent(scope)) _memories.value = WorkspaceMemories(scope, docs)
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) {
                            if (isCurrent(scope)) _memories.value = WorkspaceMemories(scope, readFailed = true)
                        }
                    }
                }
        }
    }

    internal fun isCurrent(scope: AssistantEditorScope): Boolean =
        scope.isCurrent(_memories.value.scope, session.currentAssistant()?.id)

    internal fun retryMemories(scope: AssistantEditorScope) {
        if (isCurrent(scope) && _memories.value.readFailed) memoryRetry.value++
    }

    suspend fun listRemoteEntries(expected: EnvironmentStatus, dir: String): List<SshRemoteWorkspace.RemoteEntry> {
        val remote = environments.forManualUse().workspace
        check(remote is SshRemoteWorkspace && remote.status.id == expected.id)
        return remote.listDir(dir)
    }

    private val root: File get() = File(workspace.status.rootPath).canonicalFile

    /** 把一段文字放进聊天输入框；调用方负责回到聊天页。 */
    fun quoteToChat(snippet: String) = session.prepareDraftInsertion(snippet)

    fun listEntries(relativeDir: String = ""): List<File> {
        val r = root
        if (!r.exists()) r.mkdirs()
        val target = resolve(relativeDir, exact = true) ?: return emptyList()
        if (!target.exists() || !target.isDirectory) return emptyList()
        return target.listFiles().orEmpty().filterNot { isFileStagingPath(it.name) || Files.isSymbolicLink(it.toPath()) }
            .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
    }

    fun searchFiles(query: String): List<File> {
        val r = root
        if (!r.exists()) r.mkdirs()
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

    internal suspend fun saveMemory(scope: AssistantEditorScope, path: String, content: String, original: String?): Boolean = workspaceResult(false) {
        if (!isCurrent(scope) || path.isBlank() || !repo.memoryFor(scope.ownerId).saveIfCurrent(path, content, original)) {
            return@workspaceResult false
        }
        if (isCurrent(scope)) messages.toast("已保存记忆文件")
        true
    }

    internal suspend fun deleteMemory(scope: AssistantEditorScope, expected: MemoryDocEntity): Boolean = workspaceResult(false) {
        if (!isCurrent(scope) || !repo.memoryFor(scope.ownerId).deleteIfCurrent(expected)) return@workspaceResult false
        if (isCurrent(scope)) messages.toast("已删除记忆文件")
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
