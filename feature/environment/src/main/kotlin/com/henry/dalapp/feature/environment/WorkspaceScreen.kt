package com.henry.dalapp.feature.environment

import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.produceState
import androidx.compose.material3.CircularProgressIndicator
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.designsystem.R as DesignR
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.env.SshRemoteWorkspace
import kotlinx.coroutines.CancellationException
import com.henry.dalapp.model.WorkspacePath
import com.henry.dalapp.ui.components.DeliveredFile
import com.henry.dalapp.storage.MemoryDocEntity
import com.henry.dalapp.ui.components.*
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.io.File

internal enum class WorkspaceTab(val label: String) {
    FILES("文件"),
    MEMORIES("助手记忆"),
}

private sealed interface WorkspaceRemoval {
    val path: String

    data class Entry(val item: WorkspaceEntry) : WorkspaceRemoval { override val path get() = item.path }
    data class Memory(val doc: MemoryDocEntity) : WorkspaceRemoval {
        override val path get() = doc.path
    }
}

internal data class WorkspaceEntry(
    val path: String,
    val directory: Boolean,
    val size: Long,
    val canDelete: Boolean,
    val childCount: Int? = null,
    val localVersion: BasicFileAttributes? = null,
    val remoteVersion: String = "",
) {
    val name get() = path.substringAfterLast('/')
}

internal data class WorkspaceListing(val entries: List<WorkspaceEntry>, val truncated: Boolean = false)

private fun localListing(root: File, files: List<File>): WorkspaceListing = WorkspaceListing(files.mapNotNull { file ->
    val info = runCatching { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull()
        ?: return@mapNotNull null
    if ((!info.isDirectory && !info.isRegularFile) || !file.toPath().startsWith(root.toPath())) return@mapNotNull null
    val count = if (info.isDirectory) file.list()?.size else null
    WorkspaceEntry(root.toPath().relativize(file.toPath()).toString().replace('\\', '/'), info.isDirectory, info.size(),
        !info.isDirectory || count == 0, count, localVersion = info)
})

internal enum class WorkspacePickerImportResult { COMPLETE, FAILED, PENDING }

private enum class EditorExit { LIST, QUOTE }

@Composable
fun WorkspaceScreen(
    vm: WorkspaceViewModel,
    assistantId: String?,
    sshId: String?,
    onQuoteToChat: (String) -> Unit,
    onAttachToChat: ((Uri) -> Unit)? = null,
    onBack: () -> Unit,
) {
    require((assistantId == null) != (sshId == null))
    if (sshId != null) {
        val servers by vm.servers.collectAsStateWithLifecycle()
        val config = servers.singleOrNull { it.id == sshId } ?: return UnavailableWorkspace(onBack)
        key(config) {
            val ssh = remember { SshRemoteWorkspace(config) }
            androidx.compose.runtime.DisposableEffect(ssh) { onDispose { ssh.close() } }
            var dir by remember { mutableStateOf("") }
            SshWorkspaceScreen(ssh.status, ssh::listDir, dir, { dir = it }, onBack)
        }
        return
    }
    val assistants by vm.assistants.collectAsStateWithLifecycle()
    val owner = assistants.singleOrNull { it.id == assistantId && it.isAssistant }
        ?: return UnavailableWorkspace(onBack)
    val files = remember(owner.id) { vm.open(owner.id) }
    key(files) {
        var activeTab by remember { mutableStateOf(WorkspaceTab.FILES) }
        var currentDir by remember { mutableStateOf("") }
        var retry by remember { mutableIntStateOf(0) }
        var memories by remember { mutableStateOf<List<MemoryDocEntity>?>(null) }
        var failed by remember { mutableStateOf(false) }
        LaunchedEffect(retry) {
            failed = false
            try { files.memories().collect { memories = it } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { memories = null; failed = true }
        }
        val context = androidx.compose.ui.platform.LocalContext.current
        val root = remember(files) { File(files.status.rootPath).canonicalFile }
        WorkspaceContent(
            activeTab = activeTab,
            onTabChange = { activeTab = it },
            currentDir = currentDir,
            onDirectoryChange = { currentDir = it },
            memoryAssistantName = owner.title,
            memories = memories,
            memoryReadFailed = failed,
            retryMemories = { retry++ },
            listEntries = { dir -> withContext(Dispatchers.IO) { localListing(root, files.listEntries(dir)) } },
            searchFiles = { query -> withContext(Dispatchers.IO) { localListing(root, files.searchFiles(query)) } },
            readFile = files::readFile,
            saveFile = files::saveFile,
            createDirectory = files::createDirectory,
            renameEntry = { entry, target -> entry.localVersion?.let { files.renameEntry(entry.path, target, it) } ?: false },
            importFile = { dir, name, uri ->
                if (files.importFile(dir, name) { context.contentResolver.openInputStream(uri) } == null) WorkspacePickerImportResult.FAILED
                else WorkspacePickerImportResult.COMPLETE
            },
            stageFile = { stageWorkspaceFile(context, root, it.path) },
            deleteEntry = { entry -> entry.localVersion?.let { files.deleteEntry(entry.path, it) } ?: false },
            saveMemory = files::saveMemory,
            deleteMemory = files::deleteMemory,
            onQuoteToChat = onQuoteToChat,
            onAttachToChat = onAttachToChat,
            onBack = onBack,
        )
    }
}

@Composable
internal fun UnavailableWorkspace(onBack: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        TextButton(onClick = onBack) { Text(stringResource(R.string.workspace_missing_back)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun WorkspaceContent(
    activeTab: WorkspaceTab,
    onTabChange: (WorkspaceTab) -> Unit,
    currentDir: String,
    onDirectoryChange: (String) -> Unit,
    memoryAssistantName: String,
    memories: List<MemoryDocEntity>?,
    memoryReadFailed: Boolean,
    retryMemories: () -> Unit,
    listEntries: suspend (String) -> WorkspaceListing,
    searchFiles: suspend (String) -> WorkspaceListing,
    readFile: suspend (String) -> String?,
    saveFile: suspend (String, String, String?) -> Boolean,
    createDirectory: suspend (String) -> Boolean,
    renameEntry: suspend (WorkspaceEntry, String) -> Boolean,
    importFile: suspend (String, String, Uri) -> WorkspacePickerImportResult,
    stageFile: suspend (WorkspaceEntry) -> DeliveredFile,
    deleteEntry: suspend (WorkspaceEntry) -> Boolean,
    saveMemory: suspend (String, String, String?) -> Boolean,
    deleteMemory: suspend (MemoryDocEntity) -> Boolean,
    onQuoteToChat: (String) -> Unit,
    onBack: () -> Unit,
    onAttachToChat: ((Uri) -> Unit)? = null,
    connectionNotice: String? = null,
    transferNotice: String? = null,
    openMemory: (suspend (String) -> String?)? = null,
    onMemorySearch: ((String) -> Unit)? = null,
    retryConnection: (() -> Unit)? = null,
    importBlocked: Boolean = false,
    importStatusContent: (@Composable () -> Unit)? = null,
    externalRefresh: Int = 0,
) {
    var searchQuery by remember { mutableStateOf("") }
    var refreshTick by remember { mutableIntStateOf(0) }

    // 打开的文件查看/编辑状态
    var openedFilePath by remember { mutableStateOf<String?>(null) }
    var delivering by remember { mutableStateOf<WorkspaceEntry?>(null) }
    delivering?.let { entry ->
        FileDeliveryDialog(entry.name, { stageFile(entry) }, onAttach = onAttachToChat) { delivering = null }
    }
    var requestedRead by remember(activeTab, currentDir, searchQuery) { mutableStateOf<WorkspaceEntry?>(null) }
    var openRequest by remember(activeTab, currentDir, searchQuery) { mutableStateOf<Pair<WorkspaceEntry, Int>?>(null) }
    var openSequence by remember { mutableIntStateOf(0) }
    var openingEntryPath by remember(activeTab, currentDir, searchQuery) { mutableStateOf<String?>(null) }
    LaunchedEffect(openedFilePath, delivering) {
        if (openedFilePath != null || delivering != null) {
            requestedRead = null
            openRequest = null
            openingEntryPath = null
        }
    }
    if (openedFilePath == null && delivering == null) {
        openRequest?.let { (entry, sequence) -> key(sequence) {
            val actions = rememberFileDeliveryActions(
                name = entry.name,
                load = { stageFile(entry) },
                onAttach = onAttachToChat,
                onFinished = {
                    if (openingEntryPath == entry.path) openingEntryPath = null
                    if (openRequest?.second == sequence) openRequest = null
                },
            )
            LaunchedEffect(actions.opening) {
                openingEntryPath = if (actions.opening) entry.path else null
            }
            androidx.compose.runtime.DisposableEffect(sequence) {
                onDispose {
                    if (openingEntryPath == entry.path) openingEntryPath = null
                }
            }
            LaunchedEffect(sequence) { actions.open() }
        } }
    }
    var openedFileIsMemory by remember { mutableStateOf(false) }
    var fileOriginalContent by remember { mutableStateOf("") }
    var fileDraftContent by remember { mutableStateOf("") }
    var isEditingFile by remember { mutableStateOf(false) }

    // 弹窗状态
    var showNewFileDialog by remember { mutableStateOf(false) }
    var showNewDirDialog by remember { mutableStateOf(false) }
    var renamingEntry by remember { mutableStateOf<WorkspaceEntry?>(null) }
    var movingEntry by remember { mutableStateOf(false) }
    var deletingTarget by remember { mutableStateOf<WorkspaceRemoval?>(null) }
    var pendingDeletion by remember { mutableStateOf<WorkspaceRemoval?>(null) }
    var isDeleting by remember { mutableStateOf(false) }
    var requestedExit by remember { mutableStateOf<EditorExit?>(null) }
    var isSaving by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val importContext = androidx.compose.ui.platform.LocalContext.current
    var importing by remember { mutableStateOf(false) }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || importing || importBlocked) return@rememberLauncherForActivityResult
        importing = true
        val dir = currentDir
        scope.launch {
            try {
                val resolver = importContext.contentResolver
                val name = withContext(Dispatchers.IO) {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "imported"
                when (importFile(dir, name, uri)) {
                    WorkspacePickerImportResult.COMPLETE -> refreshTick++
                    WorkspacePickerImportResult.FAILED -> errorMessage = importContext.getString(R.string.workspace_import_failed)
                    WorkspacePickerImportResult.PENDING -> Unit // The workspace owns the persistent recovery action.
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { errorMessage = importContext.getString(R.string.workspace_import_failed) }
            finally { importing = false }
        }
    }
    val modalIsOpen = showNewFileDialog || showNewDirDialog || renamingEntry != null ||
        deletingTarget != null || requestedExit != null || errorMessage != null

    LaunchedEffect(pendingDeletion, isDeleting, modalIsOpen, lifecycle) {
        val target = pendingDeletion ?: return@LaunchedEffect
        if (modalIsOpen || isDeleting) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val result = snackbar.showSnackbar(
                message = "即将删除 ${target.path}",
                actionLabel = "撤销",
                duration = SnackbarDuration.Long,
            )
            if (pendingDeletion != target) return@repeatOnLifecycle
            if (result == SnackbarResult.ActionPerformed) {
                pendingDeletion = null
            } else {
                isDeleting = true
                scope.launch {
                    val deleted = when (target) {
                        is WorkspaceRemoval.Entry -> deleteEntry(target.item)
                        is WorkspaceRemoval.Memory -> deleteMemory(target.doc)
                    }
                    pendingDeletion = null
                    isDeleting = false
                    refreshTick++
                    if (!deleted) errorMessage = "无法删除 ${target.path}。内容可能已更改，请刷新后重试。"
                }
            }
        }
    }

    errorMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { errorMessage = null },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { errorMessage = null }) { Text("知道了") } },
        )
    }

    val clipboard = LocalClipboardManager.current
    fun leaveWorkspace() {
        if (!isDeleting) pendingDeletion = null
        onBack()
    }
    fun quoteAndLeave(path: String) {
        if (!isDeleting) pendingDeletion = null
        onQuoteToChat("请查看工作区文件 `$path` ")
    }
    // 若已点开某个文件，进入内置查看/编辑视图（带行号、可编辑保存、一键引用到聊天）
    val openedPath = openedFilePath
    val hasUnsaved = isEditingFile && fileDraftContent != fileOriginalContent
    fun finishFileExit(exit: EditorExit) {
        requestedExit = null
        if (exit == EditorExit.QUOTE && openedPath != null) {
            quoteAndLeave(openedPath)
        }
        openedFilePath = null
        isEditingFile = false
        fileOriginalContent = ""
        fileDraftContent = ""
    }
    fun requestFileExit(exit: EditorExit) {
        if (isSaving) return
        if (hasUnsaved) requestedExit = exit else finishFileExit(exit)
    }
    requestedExit?.let { exit ->
        AlertDialog(
            onDismissRequest = { requestedExit = null },
            title = { Text("放弃未保存的修改？") },
            text = {
                Text(if (exit == EditorExit.QUOTE) "放弃后，对话只会引用已保存的文件。" else "离开后，这次编辑的内容将丢失。")
            },
            confirmButton = {
                Button(onClick = { finishFileExit(exit) }) { Text("放弃修改") }
            },
            dismissButton = {
                TextButton(onClick = { requestedExit = null }) { Text("继续编辑") }
            },
        )
    }
    val canGoUp = activeTab == WorkspaceTab.FILES && currentDir.isNotEmpty()
    val goUp: () -> Unit = { onDirectoryChange(currentDir.substringBeforeLast('/', "")) }
    BackHandler(enabled = openedPath != null || canGoUp || pendingDeletion != null) {
        when {
            openedPath != null -> requestFileExit(EditorExit.LIST)
            canGoUp -> goUp()
            else -> leaveWorkspace()
        }
    }
    if (openedPath != null) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbar, Modifier.imePadding()) },
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = openedPath.substringAfterLast('/'),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            // “未保存”单独放最前，路径只显示所在目录，截断时不会被挤掉。
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (hasUnsaved) {
                                    Text(
                                        text = "未保存",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.error,
                                        maxLines = 1,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                }
                                Text(
                                    text = (if (openedFileIsMemory) "$memoryAssistantName 的记忆 · " else "工作区 · ") +
                                        openedPath.substringBeforeLast('/', "").ifEmpty { "根目录" },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                            }
                        }
                    },
                    navigationIcon = {
                        DalappIconButton(
                            Icons.AutoMirrored.Rounded.ArrowBack, "返回列表",
                            { requestFileExit(EditorExit.LIST) }, enabled = !isSaving,
                        )
                    },
                    actions = {
                        if (!openedFileIsMemory) {
                            DalappIconButton(
                                icon = Icons.AutoMirrored.Rounded.Chat,
                                label = "引用到对话",
                                onClick = { requestFileExit(EditorExit.QUOTE) },
                                enabled = !isSaving,
                            )
                        }
                        DalappIconButton(
                                icon = Icons.Rounded.ContentCopy,
                                label = "复制内容",
                                onClick = {
                                clipboard.setText(AnnotatedString(if (isEditingFile) fileDraftContent else fileOriginalContent))
                                },
                                )
                        if (isEditingFile) {
                            DalappIconButton(
                                icon = Icons.Rounded.Save,
                                label = "保存",
                                enabled = !isSaving,
                                onClick = {
                                    if (!isSaving) {
                                        isSaving = true
                                        scope.launch {
                                            val saved = if (openedFileIsMemory) {
                                                saveMemory(openedPath, fileDraftContent, fileOriginalContent)
                                            } else {
                                                saveFile(openedPath, fileDraftContent, fileOriginalContent)
                                            }
                                            isSaving = false
                                            if (saved) {
                                                fileOriginalContent = fileDraftContent
                                                isEditingFile = false
                                                refreshTick++
                                            } else {
                                                errorMessage = "保存失败。原文件可能已更改，请复制你的修改后再核对原文。"
                                            }
                                        }
                                    }
                                },
                            )
                        } else {
                            DalappIconButton(Icons.Rounded.Edit, "编辑", { isEditingFile = true })
                        }
                    },
                )
            },
        ) { padding ->
            if (isEditingFile) {
                OutlinedTextField(
                    value = fileDraftContent,
                    onValueChange = { if (!isSaving) fileDraftContent = it },
                    readOnly = isSaving,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .padding(12.dp),
                )
            } else {
                val lines = remember(fileOriginalContent) { fileOriginalContent.split('\n') }
                SelectionContainer {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(padding)
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        lines.forEachIndexed { idx, line ->
                            Row(modifier = Modifier.padding(vertical = 1.dp)) {
                                Text(
                                    text = (idx + 1).toString().padStart(4, ' '),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = line,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                }
            }
        }
        return
    }

    // 主工作区浏览页（文件 / 记忆双模式 + 目录层级 + 搜索 + 操作菜单）
    LaunchedEffect(requestedRead, activeTab, currentDir, searchQuery) {
        val entry = requestedRead ?: return@LaunchedEffect
        val content = readFile(entry.path)
        if (requestedRead != entry || openedFilePath != null || delivering != null) return@LaunchedEffect
        requestedRead = null
        if (content == null) {
            openSequence++
            openRequest = entry to openSequence
        } else {
            openRequest = null
            openedFilePath = entry.path
            openedFileIsMemory = false
            fileOriginalContent = content
            fileDraftContent = content
            isEditingFile = false
        }
    }
    val listing by produceState<Result<WorkspaceListing>?>(null, activeTab, currentDir, searchQuery, refreshTick, connectionNotice, externalRefresh) {
        value = null
        if (activeTab == WorkspaceTab.FILES && connectionNotice == null) {
            try {
                val query = searchQuery.trim()
                if (query.isNotEmpty()) kotlinx.coroutines.delay(250)
                value = Result.success(if (query.isNotEmpty()) searchFiles(query) else listEntries(currentDir))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { value = Result.failure(e) }
        }
    }
    val pendingEntry = pendingDeletion as? WorkspaceRemoval.Entry
    val entries = listing?.getOrNull()?.entries.orEmpty().filterNot { it.path == pendingEntry?.path }
    LaunchedEffect(activeTab, searchQuery) {
        onMemorySearch?.invoke(if (activeTab == WorkspaceTab.MEMORIES) searchQuery.trim() else "")
    }
    var memoryIntent by remember(activeTab, connectionNotice) { mutableStateOf<Pair<MemoryDocEntity, Boolean>?>(null) }
    LaunchedEffect(memoryIntent) {
        val (doc, delete) = memoryIntent ?: return@LaunchedEffect
        val body = if (openMemory == null) doc.body else openMemory(doc.path)
        memoryIntent = null
        if (body == null) errorMessage = importContext.getString(R.string.workspace_memory_open_failed)
        else if (delete) deletingTarget = WorkspaceRemoval.Memory(doc.copy(body = body))
        else {
            openedFilePath = doc.path
            openedFileIsMemory = true
            fileOriginalContent = body
            fileDraftContent = body
            isEditingFile = false
        }
    }
    val filteredMemories = remember(activeTab, memories, searchQuery, pendingDeletion) {
        if (activeTab != WorkspaceTab.MEMORIES) emptyList() else {
            val q = searchQuery.trim()
            val pendingMemory = pendingDeletion as? WorkspaceRemoval.Memory
            memories.orEmpty().filter {
                it.path != pendingMemory?.path && (onMemorySearch != null || q.isEmpty() || it.path.contains(q, ignoreCase = true) ||
                    it.title.contains(q, ignoreCase = true) || it.body.contains(q, ignoreCase = true))
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar, Modifier.imePadding()) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.workspace_title_for_assistant, memoryAssistantName), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    DalappIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "返回", if (canGoUp) goUp else ::leaveWorkspace)
                },
                actions = {
                    if (connectionNotice == null && activeTab == WorkspaceTab.FILES) {
                        DalappIconButton(Icons.Rounded.FileUpload, "从手机导入文件", { importLauncher.launch(arrayOf("*/*")) }, enabled = !importing && !importBlocked)
                        DalappIconButton(Icons.Rounded.CreateNewFolder, "新建文件夹", { showNewDirDialog = true })
                    }
                    if (connectionNotice == null && (activeTab == WorkspaceTab.FILES || memories != null)) {
                        val label = if (activeTab == WorkspaceTab.FILES) "新建文件" else "新建记忆"
                        DalappIconButton(Icons.Rounded.Add, label, { showNewFileDialog = true })
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.dalappPageWidth().fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = DalappSpacing.Page, end = DalappSpacing.Page, bottom = DalappSpacing.Section),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            if (connectionNotice != null) item {
                Text(connectionNotice, color = MaterialTheme.colorScheme.error)
                if (retryConnection != null) TextButton(onClick = retryConnection) { Text(stringResource(R.string.workspace_retry)) }
            }
            if (transferNotice != null) item { Text(transferNotice) }
            if (importStatusContent != null) item { importStatusContent() }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                    WorkspaceTab.entries.forEach { tab ->
                        FilterChip(
                            selected = activeTab == tab,
                            onClick = { onTabChange(tab); searchQuery = "" },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }
            if (connectionNotice == null && activeTab == WorkspaceTab.MEMORIES) {
                item {
                    Text("$memoryAssistantName 的记忆", style = MaterialTheme.typography.titleMedium)
                    if (memoryReadFailed) {
                        Text("无法读取这位助手的记忆。", color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = retryMemories) { Text(stringResource(R.string.workspace_retry)) }
                    }
                }
            }
            if (connectionNotice == null && (activeTab == WorkspaceTab.FILES || memories != null || onMemorySearch != null)) item {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    label = { Text(if (activeTab == WorkspaceTab.FILES) "搜索工作区文件" else "搜索记忆文件") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    singleLine = true,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (activeTab == WorkspaceTab.FILES && searchQuery.isBlank()) {
                item {
                    val dirs = currentDir.split('/').filter { it.isNotBlank() }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Small),
                    ) {
                        FilterChip(selected = dirs.isEmpty(), onClick = { onDirectoryChange("") }, label = { Text("根目录") })
                        dirs.forEachIndexed { index, segment ->
                            FilterChip(
                                selected = index == dirs.lastIndex,
                                onClick = { onDirectoryChange(dirs.take(index + 1).joinToString("/")) },
                                label = { Text(segment) },
                            )
                        }
                    }
                }
            }
            if (connectionNotice != null) Unit
            else if (activeTab == WorkspaceTab.FILES) {
                if (listing == null) {
                    item { CircularProgressIndicator() }
                } else if (listing?.isFailure == true) {
                    item {
                        Text(stringResource(R.string.workspace_load_failed), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { refreshTick++ }) { Text(stringResource(R.string.workspace_retry)) }
                    }
                } else if (entries.isEmpty()) {
                    item {
                        Box(Modifier.fillMaxWidth().padding(DalappSpacing.Page), contentAlignment = Alignment.Center) {
                            Text(
                                text = if (searchQuery.isNotBlank()) "没有匹配的文件" else "此目录为空",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    if (listing?.getOrNull()?.truncated == true) item { Text(stringResource(R.string.workspace_listing_truncated)) }
                    items(entries, key = { it.path }) { item ->
                        val rel = item.path
                        val isDir = item.directory
                        val rowShape = RoundedCornerShape(16.dp)
                        val busyEntryPath = requestedRead?.path ?: openingEntryPath
                        Surface(
                            shape = rowShape,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(rowShape)
                                .combinedClickable(
                                    enabled = busyEntryPath != rel,
                                    role = Role.Button,
                                    onClickLabel = if (isDir) null else stringResource(DesignR.string.delivery_open_file),
                                    onLongClickLabel = if (isDir) null else stringResource(DesignR.string.delivery_workspace_action),
                                    onClick = {
                                        openRequest = null
                                        if (isDir) {
                                            requestedRead = null
                                            onDirectoryChange(rel)
                                        } else {
                                            requestedRead = item
                                        }
                                    },
                                    onLongClick = if (isDir) null else {
                                        {
                                            requestedRead = null
                                            openRequest = null
                                            delivering = item
                                        }
                                    },
                                ),
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 11.dp, bottom = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = if (isDir) Icons.Rounded.Folder else Icons.Rounded.Description,
                                    contentDescription = null,
                                    tint = if (isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (searchQuery.isNotBlank()) rel else item.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = if (isDir) FontWeight.Medium else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = if (isDir) item.childCount?.let { "$it 项" }.orEmpty() else formatBytes(item.size),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (busyEntryPath == rel) {
                                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                }
                                var showActions by remember { mutableStateOf(false) }
                                Box {
                                    DalappIconButton(Icons.Rounded.MoreVert, "${item.name} 的操作", { showActions = true })
                                    DropdownMenu(expanded = showActions, onDismissRequest = { showActions = false }) {
                                        if (!isDir) {
                                            DropdownMenuItem(
                                                text = { Text(stringResource(DesignR.string.delivery_workspace_action)) },
                                                onClick = {
                                                    showActions = false
                                                    requestedRead = null
                                                    openRequest = null
                                                    delivering = item
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text("引用到对话") },
                                                onClick = { showActions = false; quoteAndLeave(rel) },
                                            )
                                        }
                                        DropdownMenuItem(
                                            text = { Text("重命名") },
                                            onClick = { showActions = false; movingEntry = false; renamingEntry = item },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.workspace_move)) },
                                            onClick = { showActions = false; movingEntry = true; renamingEntry = item },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(if (isDir && !item.canDelete) "清空后可删除" else "删除") },
                                            enabled = pendingDeletion == null && item.canDelete,
                                            onClick = {
                                                showActions = false
                                                deletingTarget = WorkspaceRemoval.Entry(item)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (memories == null && !memoryReadFailed) {
                item { CircularProgressIndicator() }
            } else if (memories != null) {
                if (memoryIntent != null) item { CircularProgressIndicator() }
                // 记忆 Tab：同套清爽浏览/点开直接阅读与编辑
                if (filteredMemories.isEmpty()) {
                    item {
                        Box(Modifier.fillMaxWidth().padding(DalappSpacing.Page), contentAlignment = Alignment.Center) {
                            Text(
                                text = if (searchQuery.isNotBlank()) "没有匹配的记忆" else "还没有记忆文件",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    items(filteredMemories, key = { it.path }) { doc ->
                        Surface(
                            onClick = {
                                openedFilePath = doc.path
                                openedFileIsMemory = true
                                fileOriginalContent = doc.body
                                fileDraftContent = doc.body
                                isEditingFile = false
                            },
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Rounded.Visibility, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(doc.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                                    Text(
                                        doc.path,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                DalappIconButton(
                                    Icons.Rounded.DeleteOutline, "删除记忆 ${doc.title}",
                                    { memoryIntent = doc to true }, enabled = pendingDeletion == null && memoryIntent == null,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // 新建文件弹窗
    if (showNewFileDialog) {
        val inFiles = activeTab == WorkspaceTab.FILES
        // 文件页只填名字，位置就是当前文件夹；记忆页没有当前文件夹，仍可写子目录。
        var pathDraft by remember { mutableStateOf(if (inFiles) "note.md" else "notes/memo.md") }
        val nameOk = if (inFiles) safeFileName(pathDraft) != null else pathDraft.isNotBlank()
        var bodyDraft by remember { mutableStateOf("# 笔记\n") }
        var isCreating by remember { mutableStateOf(false) }
        var creationFailed by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!isCreating) showNewFileDialog = false },
            title = { Text(if (activeTab == WorkspaceTab.FILES) "新建工作区文件" else "新建记忆文件") },
            text = {
                DalappDialogBody {
                    OutlinedTextField(
                        value = pathDraft,
                        onValueChange = { pathDraft = it; creationFailed = false },
                        label = { Text(if (inFiles) "文件名" else "路径") },
                        supportingText = {
                            Text(
                                when {
                                    inFiles && !nameOk -> "名字不能为空，也不能包含 / 或 \\"
                                    inFiles -> "将建在 ${currentDir.ifBlank { "工作区根目录" }}"
                                    else -> "可以包含子文件夹，例如 notes/memo.md"
                                },
                            )
                        },
                        isError = inFiles && !nameOk,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = bodyDraft,
                        onValueChange = { bodyDraft = it },
                        label = { Text("初始内容") },
                        minLines = 3,
                        maxLines = 6,
                        enabled = !isCreating,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (creationFailed) Text("创建失败。可能已有同名文件，请换一个名字。", color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                Button(
                    enabled = nameOk && !isCreating,
                    onClick = {
                        if (!isCreating) {
                            isCreating = true
                            val path = if (inFiles) childPath(currentDir, pathDraft.trim()) else pathDraft
                            val body = bodyDraft
                            scope.launch {
                                val created = if (activeTab == WorkspaceTab.FILES) {
                                    saveFile(path, body, null)
                                } else {
                                    saveMemory(path, body, null)
                                }
                                isCreating = false
                                creationFailed = !created
                                if (created) {
                                    showNewFileDialog = false
                                    refreshTick++
                                }
                            }
                        }
                    },
                ) { Text("创建") }
            },
            dismissButton = {
                TextButton(onClick = { showNewFileDialog = false }, enabled = !isCreating) { Text("取消") }
            },
        )
    }

    // 新建目录弹窗
    if (showNewDirDialog) {
        var dirDraft by remember { mutableStateOf("") }
        var creating by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        val dirName = safeFileName(dirDraft)
        AlertDialog(
            onDismissRequest = { if (!creating) showNewDirDialog = false },
            title = { Text("新建文件夹") },
            text = {
                OutlinedTextField(
                    value = dirDraft,
                    onValueChange = { dirDraft = it; failed = false },
                    enabled = !creating,
                    label = { Text("文件夹名") },
                    supportingText = {
                        Text(
                            if (failed) stringResource(R.string.workspace_create_directory_failed)
                            else if (dirDraft.isNotEmpty() && dirName == null) "名字不能包含 / 或 \\"
                            else "将建在 ${currentDir.ifBlank { "工作区根目录" }}",
                        )
                    },
                    isError = failed || dirDraft.isNotEmpty() && dirName == null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    enabled = dirName != null && !creating,
                    onClick = {
                        val path = childPath(currentDir, dirName.orEmpty())
                        creating = true
                        scope.launch {
                            try {
                                if (createDirectory(path)) {
                                    showNewDirDialog = false
                                    refreshTick++
                                } else failed = true
                            } finally { creating = false }
                        }
                    },
                ) { Text("创建") }
            },
            dismissButton = {
                TextButton(onClick = { showNewDirDialog = false }) { Text("取消") }
            },
        )
    }

    // 重命名弹窗
    renamingEntry?.let { entry ->
        val oldPath = entry.path
        val parent = oldPath.substringBeforeLast('/', "")
        val oldName = oldPath.substringAfterLast('/')
        var newName by remember(oldPath, movingEntry) { mutableStateOf(if (movingEntry) oldPath else oldName) }
        var relocating by remember(oldPath, movingEntry) { mutableStateOf(false) }
        var failed by remember(oldPath, movingEntry) { mutableStateOf(false) }
        val targetPath = if (movingEntry) newName.trim().takeIf { WorkspacePath.segments(it) != null }
                         else safeFileName(newName)?.let { childPath(parent, it) }
        AlertDialog(
            onDismissRequest = { if (!relocating) renamingEntry = null },
            title = { Text(if (movingEntry) stringResource(R.string.workspace_move) else "重命名") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it; failed = false },
                    enabled = !relocating,
                    label = { Text(if (movingEntry) stringResource(R.string.workspace_move_path) else "新名字") },
                    supportingText = { if (targetPath == null || failed) Text(stringResource(R.string.workspace_move_failed)) },
                    isError = targetPath == null || failed,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    enabled = targetPath != null && targetPath != oldPath && !relocating,
                    onClick = {
                        val target = targetPath ?: return@Button
                        relocating = true
                        scope.launch {
                            try {
                                if (renameEntry(entry, target)) {
                                    renamingEntry = null
                                    refreshTick++
                                } else failed = true
                            } finally { relocating = false }
                        }
                    },
                ) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { renamingEntry = null }, enabled = !relocating) { Text("取消") }
            },
        )
    }

    // 删除确认弹窗
    deletingTarget?.let { target ->
        val isDirectory = target is WorkspaceRemoval.Entry && target.item.directory
        AlertDialog(
            onDismissRequest = { deletingTarget = null },
            title = { Text("确认删除") },
            text = {
                Text(when {
                    target is WorkspaceRemoval.Memory -> "删除 $memoryAssistantName 的记忆 ${target.path}？稍后可点「撤销」。"
                    isDirectory -> "删除空文件夹 ${target.path}？稍后可点「撤销」。"
                    else -> "删除 ${target.path}？稍后可点「撤销」。"
                })
            },
            confirmButton = {
                Button(onClick = {
                    if (pendingDeletion == null) pendingDeletion = target
                    deletingTarget = null
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { deletingTarget = null }) { Text("取消") }
            },
        )
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "${bytes / 1024L} KB"
    else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
}
