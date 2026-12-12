package com.henry.dalapp.feature.environment

import com.henry.dalapp.ui.components.*import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.storage.MemoryDocEntity
import java.io.File

private enum class WorkspaceTab(val label: String) {
    FILES("文件"),
    MEMORIES("记忆"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceScreen(
    status: EnvironmentStatus,
    memories: List<MemoryDocEntity>,
    listEntries: (String) -> List<File>,
    searchFiles: (String) -> List<File>,
    readFile: (String) -> String,
    saveFile: (String, String) -> Boolean,
    createDirectory: (String) -> Boolean,
    renameEntry: (String, String) -> Boolean,
    deleteEntry: (String) -> Boolean,
    saveMemory: (String, String) -> Unit,
    deleteMemory: (String) -> Unit,
    onQuoteToChat: (String) -> Unit,
    onBack: () -> Unit,
) {
    var activeTab by remember { mutableStateOf(WorkspaceTab.FILES) }
    var currentDir by remember { mutableStateOf("") }
    var searchQuery by remember { mutableStateOf("") }
    var refreshTick by remember { mutableIntStateOf(0) }

    // 打开的文件查看/编辑状态
    var openedFilePath by remember { mutableStateOf<String?>(null) }
    var openedFileIsMemory by remember { mutableStateOf(false) }
    var fileOriginalContent by remember { mutableStateOf("") }
    var fileDraftContent by remember { mutableStateOf("") }
    var isEditingFile by remember { mutableStateOf(false) }

    // 弹窗状态
    var showNewFileDialog by remember { mutableStateOf(false) }
    var showNewDirDialog by remember { mutableStateOf(false) }
    var renamingPath by remember { mutableStateOf<String?>(null) }
    var deletingTarget by remember { mutableStateOf<Pair<String, Boolean>?>(null) } // path to isMemory

    val clipboard = LocalClipboardManager.current
    val rootCanonical = remember(status.rootPath) { File(status.rootPath).canonicalFile }

    fun relativeOf(file: File): String =
        runCatching { rootCanonical.toPath().relativize(file.canonicalFile.toPath()).toString().replace('\\', '/') }
            .getOrElse { file.name }

    // 若已点开某个文件，进入内置查看/编辑视图（带行号、可编辑保存、一键引用到聊天）
    val openedPath = openedFilePath
    if (openedPath != null) {
        val hasUnsaved = isEditingFile && fileDraftContent != fileOriginalContent
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = openedPath.substringAfterLast('/'),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = (if (openedFileIsMemory) "记忆 · " else "工作区 · ") + openedPath + if (hasUnsaved) " · 未保存" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (hasUnsaved) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = {
                                openedFilePath = null
                                isEditingFile = false
                            },
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回列表")
                        }
                    },
                    actions = {
                        if (!openedFileIsMemory) {
                            IconButton(
                                onClick = {
                                    onQuoteToChat("请查看工作区文件 `$openedPath` ")
                                },
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.Chat, contentDescription = "引用到对话")
                            }
                        }
                        IconButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(if (isEditingFile) fileDraftContent else fileOriginalContent))
                            },
                        ) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = "复制内容")
                        }
                        if (isEditingFile) {
                            IconButton(
                                onClick = {
                                    if (openedFileIsMemory) {
                                        saveMemory(openedPath, fileDraftContent)
                                    } else {
                                        saveFile(openedPath, fileDraftContent)
                                    }
                                    fileOriginalContent = fileDraftContent
                                    isEditingFile = false
                                    refreshTick++
                                },
                            ) {
                                Icon(Icons.Rounded.Save, contentDescription = "保存")
                            }
                        } else {
                            IconButton(onClick = { isEditingFile = true }) {
                                Icon(Icons.Rounded.Edit, contentDescription = "编辑")
                            }
                        }
                    },
                )
            },
        ) { padding ->
            if (isEditingFile) {
                OutlinedTextField(
                    value = fileDraftContent,
                    onValueChange = { fileDraftContent = it },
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
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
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
    val entries = remember(activeTab, currentDir, searchQuery, refreshTick) {
        if (activeTab == WorkspaceTab.FILES) {
            if (searchQuery.isNotBlank()) searchFiles(searchQuery) else listEntries(currentDir)
        } else {
            emptyList()
        }
    }
    val filteredMemories = remember(memories, searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) memories else memories.filter {
            it.path.contains(q, ignoreCase = true) || it.title.contains(q, ignoreCase = true) || it.body.contains(q, ignoreCase = true)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("工作区") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (activeTab == WorkspaceTab.FILES) {
                        IconButton(onClick = { showNewDirDialog = true }) {
                            Icon(Icons.Rounded.CreateNewFolder, contentDescription = "新建文件夹")
                        }
                    }
                    IconButton(onClick = { showNewFileDialog = true }) {
                        Icon(Icons.Rounded.Add, contentDescription = "新建文件")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            // 文件 / 记忆 双模式切换（对齐小白助手工作区体验）
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WorkspaceTab.entries.forEach { tab ->
                    FilterChip(
                        selected = activeTab == tab,
                        onClick = {
                            activeTab = tab
                            searchQuery = ""
                        },
                        label = { Text(tab.label) },
                    )
                }
                Spacer(Modifier.weight(1f))
                Text(
                    text = status.kind.labelZh,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(8.dp))

            // 搜索框
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text(if (activeTab == WorkspaceTab.FILES) "搜索工作区文件…" else "搜索记忆文件…") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            )

            // 目录面包屑（仅文件模式且非搜索态展示）
            if (activeTab == WorkspaceTab.FILES && searchQuery.isBlank()) {
                Spacer(Modifier.height(8.dp))
                val segments = remember(currentDir) { currentDir.split('/').filter { it.isNotBlank() } }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        onClick = { currentDir = "" },
                        shape = RoundedCornerShape(10.dp),
                        color = if (currentDir.isEmpty()) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("根目录", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    segments.forEachIndexed { idx, seg ->
                        Icon(
                            Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val targetPath = segments.subList(0, idx + 1).joinToString("/")
                        val isCurrent = idx == segments.lastIndex
                        Surface(
                            onClick = { currentDir = targetPath },
                            shape = RoundedCornerShape(10.dp),
                            color = if (isCurrent) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                        ) {
                            Text(
                                text = seg,
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            if (activeTab == WorkspaceTab.FILES) {
                if (entries.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = if (searchQuery.isNotBlank()) "没有匹配的文件" else "此目录为空",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "点右上角 + 新建文件，或在聊天里让 Dalapp 自动创建并读写。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(entries, key = { it.absolutePath }) { item ->
                            val rel = relativeOf(item)
                            val isDir = item.isDirectory
                            Surface(
                                onClick = {
                                    if (isDir) {
                                        currentDir = rel
                                    } else {
                                        val content = readFile(rel)
                                        openedFilePath = rel
                                        openedFileIsMemory = false
                                        fileOriginalContent = content
                                        fileDraftContent = content
                                        isEditingFile = false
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
                                    if (!isDir) {
                                        IconButton(
                                            onClick = { onQuoteToChat("请查看工作区文件 `$rel` ") },
                                            modifier = Modifier.size(34.dp),
                                        ) {
                                            Icon(Icons.AutoMirrored.Rounded.Chat, contentDescription = "引用到对话", modifier = Modifier.size(16.dp))
                                        }
                                    }
                                    IconButton(
                                        onClick = { renamingPath = rel },
                                        modifier = Modifier.size(34.dp),
                                    ) {
                                        Icon(Icons.Rounded.DriveFileRenameOutline, contentDescription = "重命名", modifier = Modifier.size(16.dp))
                                    }
                                    IconButton(
                                        onClick = { deletingTarget = rel to false },
                                        modifier = Modifier.size(34.dp),
                                    ) {
                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除", modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                // 记忆 Tab：同套清爽浏览/点开直接阅读与编辑
                if (filteredMemories.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = if (searchQuery.isNotBlank()) "没有匹配的记忆" else "还没有记忆文件",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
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
                                    IconButton(
                                        onClick = { deletingTarget = doc.path to true },
                                        modifier = Modifier.size(34.dp),
                                    ) {
                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除记忆", modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 新建文件弹窗
    if (showNewFileDialog) {
        val prefix = if (activeTab == WorkspaceTab.FILES && currentDir.isNotBlank()) "$currentDir/" else ""
        var pathDraft by remember { mutableStateOf(if (activeTab == WorkspaceTab.FILES) "${prefix}note.md" else "notes/memo.md") }
        var bodyDraft by remember { mutableStateOf("# 笔记\n") }
        AlertDialog(
            onDismissRequest = { showNewFileDialog = false },
            title = { Text(if (activeTab == WorkspaceTab.FILES) "新建工作区文件" else "新建记忆文件") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = pathDraft,
                        onValueChange = { pathDraft = it },
                        label = { Text("相对路径") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = bodyDraft,
                        onValueChange = { bodyDraft = it },
                        label = { Text("初始内容") },
                        minLines = 5,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = pathDraft.isNotBlank(),
                    onClick = {
                        if (activeTab == WorkspaceTab.FILES) {
                            saveFile(pathDraft, bodyDraft)
                        } else {
                            saveMemory(pathDraft, bodyDraft)
                        }
                        showNewFileDialog = false
                        refreshTick++
                    },
                ) { Text("创建") }
            },
            dismissButton = {
                TextButton(onClick = { showNewFileDialog = false }) { Text("取消") }
            },
        )
    }

    // 新建目录弹窗
    if (showNewDirDialog) {
        val prefix = if (currentDir.isNotBlank()) "$currentDir/" else ""
        var dirDraft by remember { mutableStateOf("${prefix}folder") }
        AlertDialog(
            onDismissRequest = { showNewDirDialog = false },
            title = { Text("新建文件夹") },
            text = {
                OutlinedTextField(
                    value = dirDraft,
                    onValueChange = { dirDraft = it },
                    label = { Text("文件夹路径") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    enabled = dirDraft.isNotBlank(),
                    onClick = {
                        createDirectory(dirDraft)
                        showNewDirDialog = false
                        refreshTick++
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
        var newPath by remember(oldPath) { mutableStateOf(oldPath) }
        AlertDialog(
            onDismissRequest = { renamingPath = null },
            title = { Text("重命名") },
            text = {
                OutlinedTextField(
                    value = newPath,
                    onValueChange = { newPath = it },
                    label = { Text("新路径") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    enabled = newPath.isNotBlank() && newPath != oldPath,
                    onClick = {
                        renameEntry(oldPath, newPath)
                        renamingPath = null
                        refreshTick++
                    },
                ) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { renamingPath = null }) { Text("取消") }
            },
        )
    }

    // 删除确认弹窗
    deletingTarget?.let { (targetPath, isMem) ->
        AlertDialog(
            onDismissRequest = { deletingTarget = null },
            title = { Text("确认删除") },
            text = { Text("确定删除 $targetPath 吗？此操作不可撤销。") },
            confirmButton = {
                Button(
                    onClick = {
                        if (isMem) deleteMemory(targetPath) else deleteEntry(targetPath)
                        deletingTarget = null
                        refreshTick++
                    },
                ) { Text("删除") }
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
