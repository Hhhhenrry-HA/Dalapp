package com.henry.dalapp.feature.environment

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.env.SshAuthType
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.feature.environment.TerminalUiState
import com.henry.dalapp.ui.components.*

// -----------------------------------------------------------------------------
// 1. 执行环境管理页（本机工作区 + 远程 SSH/VPS 切换与测试）
// -----------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun EnvironmentsScreen(
    activeEnvironmentId: String?,
    sshEnvironments: List<SshEnvironmentConfig>,
    onSelectEnvironment: (String?) -> Unit,
    onSaveSsh: (SshEnvironmentConfig) -> Unit,
    onDeleteSsh: (String) -> Unit,
    onTestSsh: (SshEnvironmentConfig, (Result<String>) -> Unit) -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenFiles: () -> Unit,
    onBack: () -> Unit,
) {
    var editingSsh by remember { mutableStateOf<SshEnvironmentConfig?>(null) }
    var testingId by remember { mutableStateOf<String?>(null) }
    var testFeedback by remember { mutableStateOf<Pair<String, String>?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("执行环境", style = MaterialTheme.typography.titleMedium) },
                navigationIcon = {
                    DalappIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "返回", onBack)
                },
                actions = {
                    IconButton(
                        onClick = {
                            editingSsh = SshEnvironmentConfig(
                                name = "我的 VPS",
                                host = "",
                                port = 22,
                                username = "root",
                                authType = SshAuthType.PASSWORD,
                            )
                        },
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = "添加 SSH 服务器")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .dalappPageWidth()
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            // 本机工作区卡片
            item {
                val selected = activeEnvironmentId == null
                Surface(
                    onClick = { onSelectEnvironment(null) },
                    shape = RoundedCornerShape(20.dp),
                    color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().semantics { this.selected = selected },
                ) {
                    Column(modifier = Modifier.padding(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text("本机工作区", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "应用私有目录 · 支持本机 Shell 命令与全部文件工具",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (selected) {
                                Icon(Icons.Rounded.CheckCircle, contentDescription = "当前环境", tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                        if (selected) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                                FilledTonalButton(onClick = onOpenTerminal) {
                                    Icon(Icons.Rounded.Terminal, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("打开终端")
                                }
                                FilledTonalButton(onClick = onOpenFiles) {
                                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("浏览文件")
                                }
                            }
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "远程 SSH / VPS (${sshEnvironments.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    TextButton(
                        onClick = {
                            editingSsh = SshEnvironmentConfig(
                                name = "我的 VPS",
                                host = "",
                                port = 22,
                                username = "root",
                            )
                        },
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("添加服务器")
                    }
                }
            }

            if (sshEnvironments.isEmpty()) {
                item {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "尚未添加远程 SSH 服务器。添加后，Dalapp 可直接在该服务器上执行命令、读写文件并打开实时交互终端。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            } else {
                items(sshEnvironments, key = { it.id }) { ssh ->
                    val selected = activeEnvironmentId == ssh.id
                    val isTesting = testingId == ssh.id
                    Surface(
                        onClick = { onSelectEnvironment(ssh.id) },
                        shape = RoundedCornerShape(20.dp),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Cloud, contentDescription = null, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(ssh.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "${ssh.username}@${ssh.host}:${ssh.port}" +
                                            if (ssh.remoteRootDir.isNotBlank()) " · ${ssh.remoteRootDir}" else "",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (selected) {
                                    Icon(Icons.Rounded.CheckCircle, contentDescription = "当前环境", tint = MaterialTheme.colorScheme.primary)
                                }
                            }

                            val feedback = testFeedback?.takeIf { it.first == ssh.id }?.second
                            if (!feedback.isNullOrBlank()) {
                                Text(
                                    text = feedback,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (selected) {
                                    FilledTonalButton(onClick = onOpenTerminal) {
                                        Icon(Icons.Rounded.Terminal, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("终端")
                                    }
                                }
                                TextButton(
                                    enabled = !isTesting,
                                    onClick = {
                                        testingId = ssh.id
                                        onTestSsh(ssh) { res ->
                                            testingId = null
                                            testFeedback = ssh.id to res.fold(
                                                onSuccess = { "连接成功：$it" },
                                                onFailure = { "连接失败：${it.message ?: "未知错误"}" },
                                            )
                                        }
                                    },
                                ) {
                                    if (isTesting) {
                                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                    } else {
                                        Icon(Icons.Rounded.NetworkCheck, contentDescription = null, modifier = Modifier.size(15.dp))
                                    }
                                    Spacer(Modifier.width(4.dp))
                                    Text("测速")
                                }
                                Spacer(Modifier.weight(1f))
                                IconButton(onClick = { editingSsh = ssh }) {
                                    Icon(Icons.Rounded.Edit, contentDescription = "编辑", modifier = Modifier.size(18.dp))
                                }
                                IconButton(onClick = { onDeleteSsh(ssh.id) }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除", modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    editingSsh?.let { initial ->
        var name by remember(initial) { mutableStateOf(initial.name) }
        var host by remember(initial) { mutableStateOf(initial.host) }
        var portText by remember(initial) { mutableStateOf(initial.port.toString()) }
        var username by remember(initial) { mutableStateOf(initial.username) }
        var authType by remember(initial) { mutableStateOf(initial.authType) }
        var password by remember(initial) { mutableStateOf(initial.password) }
        var privateKey by remember(initial) { mutableStateOf(initial.privateKeyPem) }
        var passphrase by remember(initial) { mutableStateOf(initial.passphrase) }
        var rootDir by remember(initial) { mutableStateOf(initial.remoteRootDir) }

        AlertDialog(
            onDismissRequest = { editingSsh = null },
            title = { Text("配置 SSH 服务器") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = host, onValueChange = { host = it }, label = { Text("主机 / IP") }, singleLine = true, modifier = Modifier.weight(2f))
                        OutlinedTextField(value = portText, onValueChange = { portText = it.filter(Char::isDigit) }, label = { Text("端口") }, singleLine = true, modifier = Modifier.weight(1f))
                    }
                    OutlinedTextField(value = username, onValueChange = { username = it }, label = { Text("用户名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = rootDir, onValueChange = { rootDir = it }, label = { Text("默认工作目录（留空则主目录）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = authType == SshAuthType.PASSWORD,
                            onClick = { authType = SshAuthType.PASSWORD },
                            label = { Text("密码") },
                        )
                        FilterChip(
                            selected = authType == SshAuthType.PRIVATE_KEY,
                            onClick = { authType = SshAuthType.PRIVATE_KEY },
                            label = { Text("私钥 PEM") },
                        )
                    }
                    if (authType == SshAuthType.PASSWORD) {
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text("密码（Keystore 加密保存）") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        OutlinedTextField(
                            value = privateKey,
                            onValueChange = { privateKey = it },
                            label = { Text("私钥内容（OpenSSH / PEM）") },
                            minLines = 4,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = passphrase,
                            onValueChange = { passphrase = it },
                            label = { Text("私钥口令（可选）") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = name.isNotBlank() && host.isNotBlank() && username.isNotBlank(),
                    onClick = {
                        onSaveSsh(
                            initial.copy(
                                name = name.trim(),
                                host = host.trim(),
                                port = portText.toIntOrNull()?.coerceIn(1, 65535) ?: 22,
                                username = username.trim(),
                                authType = authType,
                                password = password,
                                privateKeyPem = privateKey,
                                passphrase = passphrase,
                                remoteRootDir = rootDir.trim(),
                            ),
                        )
                        editingSsh = null
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { editingSsh = null }) { Text("取消") }
            },
        )
    }
}

// -----------------------------------------------------------------------------
// 2. 交互式终端页（支持本机 Shell 与远程 SSH 实时 PTY）
// -----------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TerminalScreen(
    state: TerminalUiState,
    onConnect: () -> Unit,
    onSendCommand: (String) -> Unit,
    onSendRaw: (String) -> Unit,
    onClear: () -> Unit,
    onCloseSession: () -> Unit,
    onBack: () -> Unit,
) {
    var commandDraft by remember { mutableStateOf("") }
    val scrollState = rememberScrollState()

    LaunchedEffect(Unit) {
        if (!state.isConnected && !state.isConnecting) {
            onConnect()
        }
    }

    LaunchedEffect(state.outputText.length) {
        scrollState.scrollTo(scrollState.maxValue)
    }

    DisposableEffect(Unit) {
        onDispose { onCloseSession() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("终端", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = state.sessionLabel.ifBlank { "未连接" } +
                                when {
                                    state.isConnecting -> " · 连接中…"
                                    state.isConnected -> " · 已连接"
                                    else -> " · 已断开"
                                },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (state.isConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigationIcon = {
                    DalappIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "返回", onBack)
                },
                actions = {
                    DalappIconButton(Icons.Rounded.Refresh, "重新连接", onConnect)
                },
            )
        },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainer)
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // 快捷按键条
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TerminalShortcutChip("Ctrl+C") { onSendRaw("\u0003") }
                    TerminalShortcutChip("Tab") { onSendRaw("\t") }
                    TerminalShortcutChip("pwd") { onSendCommand("pwd") }
                    TerminalShortcutChip("ls -la") { onSendCommand("ls -la") }
                    TerminalShortcutChip("清屏") { onClear() }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = commandDraft,
                        onValueChange = { commandDraft = it },
                        placeholder = { Text("输入 Shell 命令…") },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(
                            onSend = {
                                if (commandDraft.isNotBlank()) {
                                    onSendCommand(commandDraft)
                                    commandDraft = ""
                                }
                            },
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f),
                    )
                    DalappIconButton(
                        icon = Icons.AutoMirrored.Rounded.Send,
                        label = "执行",
                        enabled = state.isConnected && commandDraft.isNotBlank(),
                        onClick = {
                            onSendCommand(commandDraft)
                            commandDraft = ""
                        },
                    )
                }
            }
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(MaterialTheme.colorScheme.surface)
                .verticalScroll(scrollState)
                .padding(14.dp),
        ) {
            SelectionContainer {
                Text(
                    text = state.outputText.ifEmpty { "等待终端输出…" },
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun TerminalShortcutChip(label: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.heightIn(min = DalappSpacing.TouchTarget),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}
