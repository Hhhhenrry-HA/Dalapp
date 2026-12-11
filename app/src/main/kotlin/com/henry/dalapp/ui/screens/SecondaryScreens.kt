package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.RequestLogEntry
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.MemoryDocEntity
import com.henry.dalapp.storage.StaticPalette
import com.henry.dalapp.storage.ThemeMode
import com.henry.dalapp.storage.UsageOverview
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

// -----------------------------------------------------------------------------
// 1. 记忆与人设页（纯文本 Markdown + SQLite 全文索引）
// -----------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryAndPersonaScreen(
    settings: AppSettings,
    memories: List<MemoryDocEntity>,
    onSearchMemories: suspend (String) -> List<MemoryDocEntity>,
    onSavePersona: (String, String) -> Unit,
    onSaveMemory: (String, String) -> Unit,
    onDeleteMemory: (String) -> Unit,
    onBack: () -> Unit,
) {
    var nameDraft by remember(settings.assistantName) { mutableStateOf(settings.assistantName) }
    var personaDraft by remember(settings.personaPrompt) { mutableStateOf(settings.personaPrompt) }
    var searchQuery by remember { mutableStateOf("") }
    var displayedMemories by remember(memories) { mutableStateOf(memories) }
    var editingDoc by remember { mutableStateOf<Pair<String, String>?>(null) }

    LaunchedEffect(searchQuery, memories) {
        displayedMemories = onSearchMemories(searchQuery)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("记忆与人设") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { editingDoc = "notes/preference.md" to "# 我的偏好\n" }) {
                        Icon(Icons.Rounded.Add, contentDescription = "新建记忆")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("身份与交流风格", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(
                            value = nameDraft,
                            onValueChange = { nameDraft = it },
                            label = { Text("助手名称") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = personaDraft,
                            onValueChange = { personaDraft = it },
                            label = { Text("长期人设与回复风格（留空则采用默认风格）") },
                            minLines = 3,
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(onClick = { onSavePersona(nameDraft, personaDraft) }) {
                            Text("保存身份设置")
                        }
                    }
                }
            }

            item {
                Text("长期记忆文件（Markdown + SQLite 全文索引）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("全文检索记忆…") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (displayedMemories.isEmpty()) {
                item {
                    Text(
                        text = "暂无记忆文件。你可以点右上角 + 手动新建，或在对话中直接让 Dalapp 帮你记住。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(displayedMemories, key = { it.path }) { doc ->
                    Surface(
                        onClick = { editingDoc = doc.path to doc.body },
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(doc.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                                Text(
                                    doc.path,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    doc.body.take(120).replace('\n', ' '),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(onClick = { onDeleteMemory(doc.path) }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除记忆")
                            }
                        }
                    }
                }
            }
        }
    }

    editingDoc?.let { (initPath, initBody) ->
        var pathDraft by remember(initPath) { mutableStateOf(initPath) }
        var bodyDraft by remember(initPath) { mutableStateOf(initBody) }
        AlertDialog(
            onDismissRequest = { editingDoc = null },
            title = { Text("编辑 Markdown 记忆") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = pathDraft,
                        onValueChange = { pathDraft = it },
                        label = { Text("相对路径 (.md)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = bodyDraft,
                        onValueChange = { bodyDraft = it },
                        label = { Text("Markdown 内容") },
                        minLines = 6,
                        maxLines = 12,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = pathDraft.isNotBlank(),
                    onClick = {
                        onSaveMemory(pathDraft, bodyDraft)
                        editingDoc = null
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { editingDoc = null }) { Text("取消") }
            },
        )
    }
}

// -----------------------------------------------------------------------------
// 2. 工作环境页（本机工作区文件浏览 + Milestone 2 Linux/SSH 接入位）
// -----------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceScreen(
    status: EnvironmentStatus,
    listFiles: () -> List<File>,
    onCreateSampleFile: (String, String) -> Unit,
    onBack: () -> Unit,
) {
    var refreshKey by remember { mutableStateOf(0) }
    val files = remember(refreshKey) { listFiles() }
    var showCreateDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("工作环境") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { showCreateDialog = true }) {
                        Icon(Icons.Rounded.Add, contentDescription = "新建文件")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(status.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        }
                        Text(
                            text = "类型：${status.kind.labelZh} · 已就绪",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            text = "可用工具：read / write / edit / list_dir / glob / grep",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }

            item {
                Text("工作区文件 (${files.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            }

            if (files.isEmpty()) {
                item {
                    Text(
                        "目录还是空的。点击右上角 + 创建文件，或在聊天里让 Dalapp 帮你写一份笔记。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(files, key = { it.absolutePath }) { file ->
                    val rel = file.absolutePath.removePrefix(status.rootPath).trimStart('/', '\\')
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.Description, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(rel, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                                Text(
                                    "${file.length()} bytes",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        var fileName by remember { mutableStateOf("hello.md") }
        var fileContent by remember { mutableStateOf("# Dalapp 工作区笔记\n") }
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            title = { Text("新建工作区文件") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = fileName,
                        onValueChange = { fileName = it },
                        label = { Text("文件名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = fileContent,
                        onValueChange = { fileContent = it },
                        label = { Text("内容") },
                        minLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onCreateSampleFile(fileName, fileContent)
                        showCreateDialog = false
                        refreshKey++
                    },
                ) { Text("创建") }
            },
            dismissButton = {
                TextButton(onClick = { showCreateDialog = false }) { Text("取消") }
            },
        )
    }
}

// -----------------------------------------------------------------------------
// 3. 诊断与用量统计页（脱敏请求日志 + 缓存命中率）
// -----------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(
    usage: UsageOverview,
    logs: List<RequestLogEntry>,
    onClearLogs: () -> Unit,
    onBack: () -> Unit,
) {
    var selectedLog by remember { mutableStateOf<RequestLogEntry?>(null) }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("诊断与用量") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (logs.isNotEmpty()) {
                        TextButton(onClick = onClearLogs) { Text("清空日志") }
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("用量总览（最近 200 次请求）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            StatCell("请求数", usage.totalRequests.toString())
                            StatCell("输入 Tok", usage.totalPromptTokens.toString())
                            StatCell("输出 Tok", usage.totalCompletionTokens.toString())
                            StatCell("缓存命中", "${(usage.cacheHitRatio * 100f).roundToInt()}%")
                        }
                        LinearProgressIndicator(
                            progress = { usage.cacheHitRatio },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            item {
                Text("脱敏请求日志（所有密钥均已自动隐藏）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            }

            if (logs.isEmpty()) {
                item {
                    Text(
                        "尚无请求记录。发送消息后会在这里记录每次接口状态、耗时、Token 与脱敏快照。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(logs, key = { it.id }) { log ->
                    Surface(
                        onClick = { selectedLog = log },
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "${log.provider.label} · ${log.model}",
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "HTTP ${log.statusCode ?: "-"} · ${log.durationMs}ms",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (log.errorMessage != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                )
                            }
                            Text(
                                text = "${fmt.format(Date(log.createdAt))} · ${log.url}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            log.errorMessage?.let { err ->
                                Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 2)
                            }
                        }
                    }
                }
            }
        }
    }

    selectedLog?.let { log ->
        AlertDialog(
            onDismissRequest = { selectedLog = null },
            title = { Text("${log.model} 请求详情") },
            text = {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        Text("URL: ${log.url}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        Text("状态: HTTP ${log.statusCode ?: "-"} | 耗时: ${log.durationMs} ms", style = MaterialTheme.typography.bodySmall)
                        log.usage?.let { u ->
                            Text(
                                "Tokens: in=${u.promptTokens}, out=${u.completionTokens}, cached=${u.cachedPromptTokens}, reasoning=${u.reasoningTokens}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        Text("脱敏请求体预览：", style = MaterialTheme.typography.labelMedium)
                        Text(log.requestBodyPreview.take(1500), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        Text("响应预览：", style = MaterialTheme.typography.labelMedium)
                        Text(log.responsePreview.take(1500), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { selectedLog = null }) { Text("关闭") }
            },
        )
    }
}

@Composable
private fun StatCell(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// -----------------------------------------------------------------------------
// 4. 精简外观与交互设置页（好默认值替代开关墙）
// -----------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    onUpdate: ((AppSettings) -> AppSettings) -> Unit,
    onBack: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("外观与交互") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("外观", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)

                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(ThemeMode.entries) { mode ->
                                FilterChip(
                                    selected = settings.themeMode == mode,
                                    onClick = { onUpdate { it.copy(themeMode = mode) } },
                                    label = { Text(mode.labelZh) },
                                )
                            }
                        }

                        SettingSwitchRow(
                            title = "壁纸动态取色",
                            subtitle = "Android 12+ 自动跟随系统壁纸柔和配色",
                            checked = settings.dynamicColor,
                            onCheckedChange = { v -> onUpdate { it.copy(dynamicColor = v) } },
                        )

                        SettingSwitchRow(
                            title = "AMOLED 纯黑背景",
                            subtitle = "深色模式下采用纯黑底色",
                            checked = settings.amoledDark,
                            onCheckedChange = { v -> onUpdate { it.copy(amoledDark = v) } },
                        )

                        if (!settings.dynamicColor) {
                            Text("静态色板", style = MaterialTheme.typography.labelMedium)
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(StaticPalette.entries) { pal ->
                                    FilterChip(
                                        selected = settings.staticPalette == pal,
                                        onClick = { onUpdate { it.copy(staticPalette = pal) } },
                                        label = { Text(pal.labelZh) },
                                    )
                                }
                            }
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("文字缩放", modifier = Modifier.weight(1f))
                            Text("${(settings.fontScale * 100).roundToInt()}%", style = MaterialTheme.typography.labelLarge)
                        }
                        Slider(
                            value = settings.fontScale,
                            onValueChange = { v -> onUpdate { it.copy(fontScale = v) } },
                            valueRange = 0.85f..1.25f,
                        )
                    }
                }
            }

            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("对话交互", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        SettingSwitchRow(
                            title = "流式生成时自动跟随底部",
                            subtitle = "新内容输出时自动滚动可见",
                            checked = settings.autoScroll,
                            onCheckedChange = { v -> onUpdate { it.copy(autoScroll = v) } },
                        )
                        SettingSwitchRow(
                            title = "触感反馈",
                            subtitle = "关键操作提供轻触反馈",
                            checked = settings.hapticFeedback,
                            onCheckedChange = { v -> onUpdate { it.copy(hapticFeedback = v) } },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
