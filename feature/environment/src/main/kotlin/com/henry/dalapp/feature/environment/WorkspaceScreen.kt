package com.henry.dalapp.feature.environment

import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.designsystem.R as DesignR
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.env.SshRemoteWorkspace
import kotlinx.coroutines.CancellationException
import com.henry.dalapp.env.EnvironmentStatus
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

    data class Entry(override val path: String, val version: BasicFileAttributes) : WorkspaceRemoval
    data class Memory(val doc: MemoryDocEntity) : WorkspaceRemoval {
        override val path get() = doc.path
    }
}

private enum class EditorExit { LIST, QUOTE }

@Composable
fun WorkspaceScreen(
    vm: WorkspaceViewModel,
    assistantId: String?,
    sshId: String?,
    onQuoteToChat: (String) -> Unit,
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
        WorkspaceContent(
            status = files.status,
            activeTab = activeTab,
            onTabChange = { activeTab = it },
            currentDir = currentDir,
            onDirectoryChange = { currentDir = it },
            memoryAssistantName = owner.title,
            memories = memories,
            memoryReadFailed = failed,
            retryMemories = { retry++ },
            listEntries = files::listEntries,
            searchFiles = files::searchFiles,
            readFile = files::readFile,
            saveFile = files::saveFile,
            createDirectory = files::createDirectory,
            renameEntry = files::renameEntry,
            importFile = files::importFile,
            deleteEntry = files::deleteEntry,
            saveMemory = files::saveMemory,
            deleteMemory = files::deleteMemory,
            onQuoteToChat = onQuoteToChat,
            onBack = onBack,
        )
    }
}

@Composable
private fun UnavailableWorkspace(onBack: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        TextButton(onClick = onBack) { Text(stringResource(R.string.workspace_missing_back)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun WorkspaceContent(
    status: EnvironmentStatus,
    activeTab: WorkspaceTab,
    onTabChange: (WorkspaceTab) -> Unit,
    currentDir: String,
    onDirectoryChange: (String) -> Unit,
    memoryAssistantName: String,
    memories: List<MemoryDocEntity>?,
    memoryReadFailed: Boolean,
    retryMemories: () -> Unit,
    listEntries: (String) -> List<File>,
    searchFiles: (String) -> List<File>,
    readFile: suspend (String) -> String?,
    saveFile: suspend (String, String, String?) -> Boolean,
    createDirectory: suspend (String) -> Boolean,
    renameEntry: suspend (String, String) -> Boolean,
    importFile: suspend (String, String, () -> java.io.InputStream?) -> String?,
    deleteEntry: suspend (String, BasicFileAttributes) -> Boolean,
    saveMemory: suspend (String, String, String?) -> Boolean,
    deleteMemory: suspend (MemoryDocEntity) -> Boolean,
    onQuoteToChat: (String) -> Unit,
    onBack: () -> Unit,
) {
    var searchQuery by remember { mutableStateOf("") }
    var refreshTick by remember { mutableIntStateOf(0) }

    // 打开的文件查看/编辑状态
    var openedFilePath by remember { mutableStateOf<String?>(null) }
    var deliveryPath by remember(status) { mutableStateOf<String?>(null) }
    val deliveryContext = androidx.compose.ui.platform.LocalContext.current
    deliveryPath?.let { path ->
        FileDeliveryDialog(path, { stageWorkspaceFile(deliveryContext, File(status.rootPath), path) }) {
            deliveryPath = null
        }
    }
    var openedFileIsMemory by remember { mutableStateOf(false) }
    var fileOriginalContent by remember { mutableStateOf("") }
    var fileDraftContent by remember { mutableStateOf("") }
    var isEditingFile by remember { mutableStateOf(false) }

    // 弹窗状态
    var showNewFileDialog by remember { mutableStateOf(false) }
    var showNewDirDialog by remember { mutableStateOf(false) }
    var renamingPath by remember { mutableStateOf<String?>(null) }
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
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val dir = currentDir
        scope.launch {
            val resolver = importContext.contentResolver
            val name = withContext(Dispatchers.IO) {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "imported"
            if (importFile(dir, name) { resolver.openInputStream(uri) } != null) refreshTick++
        }
    }
    val modalIsOpen = showNewFileDialog || showNewDirDialog || renamingPath != null ||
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
                        is WorkspaceRemoval.Entry -> deleteEntry(target.path, target.version)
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
    val rootCanonical by remember(status.rootPath) { lazy { File(status.rootPath).canonicalFile } }

    fun relativeOf(file: File): String =
        runCatching { rootCanonical.toPath().relativize(file.canonicalFile.toPath()).toString().replace('\\', '/') }
            .getOrElse { file.name }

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
    var requestedRead by remember(status, activeTab, currentDir, searchQuery) { mutableStateOf<String?>(null) }
    val deliveryAction = stringResource(DesignR.string.delivery_workspace_action)
    LaunchedEffect(requestedRead) {
        val path = requestedRead ?: return@LaunchedEffect
        val content = readFile(path)
        if (requestedRead != path) return@LaunchedEffect
        requestedRead = null
        if (content == null) {
            errorMessage = "无法以文本打开 $path。可在文件菜单中选择“$deliveryAction”。"
        } else {
            openedFilePath = path
            openedFileIsMemory = false
            fileOriginalContent = content
            fileDraftContent = content
            isEditingFile = false
        }
    }
    val entries = remember(activeTab, currentDir, searchQuery, refreshTick, pendingDeletion) {
        if (activeTab == WorkspaceTab.FILES) {
            val pendingEntry = pendingDeletion as? WorkspaceRemoval.Entry
            val files = if (searchQuery.isNotBlank()) searchFiles(searchQuery) else listEntries(currentDir)
            files.filterNot { pendingEntry?.path == rootCanonical.toPath().relativize(it.toPath()).toString() }
        } else {
            emptyList()
        }
    }
    val filteredMemories = remember(activeTab, memories, searchQuery, pendingDeletion) {
        if (activeTab != WorkspaceTab.MEMORIES) emptyList() else {
            val q = searchQuery.trim()
            val pendingMemory = pendingDeletion as? WorkspaceRemoval.Memory
            memories.orEmpty().filter {
                it.path != pendingMemory?.path && (q.isEmpty() || it.path.contains(q, ignoreCase = true) ||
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
                    if (activeTab == WorkspaceTab.FILES) {
                        DalappIconButton(Icons.Rounded.FileUpload, "从手机导入文件", { importLauncher.launch(arrayOf("*/*")) })
                        DalappIconButton(Icons.Rounded.CreateNewFolder, "新建文件夹", { showNewDirDialog = true })
                    }
                    if (activeTab == WorkspaceTab.FILES || memories != null) {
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
            if (activeTab == WorkspaceTab.MEMORIES) {
                item {
                    Text("$memoryAssistantName 的记忆", style = MaterialTheme.typography.titleMedium)
                    if (memoryReadFailed) {
                        Text("无法读取这位助手的记忆。", color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = retryMemories) { Text("重试") }
                    } else if (memories == null) {
                        Text("正在读取记忆…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (activeTab == WorkspaceTab.FILES || memories != null) item {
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
            if (activeTab == WorkspaceTab.FILES) {
                if (entries.isEmpty()) {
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
                    items(entries, key = { it.absolutePath }) { item ->
                        val rel = relativeOf(item)
                        val isDir = item.isDirectory
                        Surface(
                            onClick = {
                                if (isDir) {
                                    onDirectoryChange(rel)
                                } else {
                                    requestedRead = rel
                                }
                            },
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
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
                                        text = if (isDir) "${item.listFiles()?.size ?: 0} 项" else formatBytes(item.length()),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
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
                                                    val path = item.absoluteFile.toPath()
                                                    val root = rootCanonical.toPath()
                                                    if (path.startsWith(root)) {
                                                        deliveryPath = root.relativize(path).toString().replace('\\', '/')
                                                    }
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text("引用到对话") },
                                                onClick = { showActions = false; quoteAndLeave(rel) },
                                            )
                                        }
                                        DropdownMenuItem(
                                            text = { Text("重命名") },
                                            onClick = { showActions = false; renamingPath = rel },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(if (isDir && item.list()?.isEmpty() != true) "清空后可删除" else "删除") },
                                            enabled = pendingDeletion == null && (!isDir || item.list()?.isEmpty() == true),
                                            onClick = {
                                                showActions = false
                                                val path = rootCanonical.toPath().relativize(item.toPath()).toString()
                                                val version = runCatching {
                                                    Files.readAttributes(item.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                                                }.getOrNull()
                                                if (version != null && (version.isRegularFile || version.isDirectory)) {
                                                    deletingTarget = WorkspaceRemoval.Entry(path, version)
                                                } else {
                                                    errorMessage = "无法安全删除 $path。"
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (memories != null) {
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
                                    { deletingTarget = WorkspaceRemoval.Memory(doc) }, enabled = pendingDeletion == null,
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
        val dirName = safeFileName(dirDraft)
        AlertDialog(
            onDismissRequest = { showNewDirDialog = false },
            title = { Text("新建文件夹") },
            text = {
                OutlinedTextField(
                    value = dirDraft,
                    onValueChange = { dirDraft = it },
                    label = { Text("文件夹名") },
                    supportingText = {
                        Text(
                            if (dirDraft.isNotEmpty() && dirName == null) "名字不能包含 / 或 \\"
                            else "将建在 ${currentDir.ifBlank { "工作区根目录" }}",
                        )
                    },
                    isError = dirDraft.isNotEmpty() && dirName == null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    enabled = dirName != null,
                    onClick = {
                        val path = childPath(currentDir, dirName.orEmpty())
                        scope.launch {
                            if (createDirectory(path)) {
                                showNewDirDialog = false
                                refreshTick++
                            }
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
    renamingPath?.let { oldPath ->
        val parent = oldPath.substringBeforeLast('/', "")
        val oldName = oldPath.substringAfterLast('/')
        var newName by remember(oldPath) { mutableStateOf(oldName) }
        val validName = safeFileName(newName)
        AlertDialog(
            onDismissRequest = { renamingPath = null },
            title = { Text("重命名") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("新名字") },
                    supportingText = { if (validName == null) Text("名字不能为空，也不能包含 / 或 \\") },
                    isError = validName == null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    enabled = validName != null && validName != oldName,
                    onClick = {
                        val target = childPath(parent, validName.orEmpty())
                        scope.launch {
                            if (renameEntry(oldPath, target)) {
                                renamingPath = null
                                refreshTick++
                            }
                        }
                    },
                ) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { renamingPath = null }) { Text("取消") }
            },
        )
    }

    // 删除确认弹窗
    deletingTarget?.let { target ->
        val isDirectory = target is WorkspaceRemoval.Entry && target.version.isDirectory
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
