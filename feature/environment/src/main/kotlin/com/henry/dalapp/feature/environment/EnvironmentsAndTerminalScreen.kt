package com.henry.dalapp.feature.environment

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.env.SshAuthType
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.feature.environment.TerminalUiState
import com.henry.dalapp.ui.components.*

// -----------------------------------------------------------------------------
// 1. 执行环境选择与 SSH 服务器管理
// -----------------------------------------------------------------------------

private data class SshTestFeedback(val id: String, val success: Boolean, val message: String)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun EnvironmentsScreen(
    activeEnvironmentId: String?,
    sshEnvironments: List<SshEnvironmentConfig>,
    remoteAssistants: List<RemoteAssistantEntry>,
    onSelectEnvironment: (String?) -> Unit,
    onSaveSsh: (SshEnvironmentConfig, SshEnvironmentConfig?, (Boolean) -> Unit) -> Unit,
    onDeleteSsh: (String) -> Unit,
    onTestSsh: (SshEnvironmentConfig, (Result<String>) -> Unit) -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenFiles: () -> Unit,
    onBack: () -> Unit,
    fleet: HostFleet,
    onCreateHosted: (String) -> Unit,
    onOpenProviders: () -> Unit,
) {
    val hostDevices by fleet.devices.collectAsStateWithLifecycle()
    val hostStorageFailed by fleet.storageFailed.collectAsStateWithLifecycle()
    val hostStorageReady by fleet.storageReady.collectAsStateWithLifecycle()
    var managingHostId by rememberSaveable { mutableStateOf<String?>(null) }
    var editingSsh by remember { mutableStateOf<SshEnvironmentConfig?>(null) }
    var showServers by rememberSaveable { mutableStateOf(false) }
    // Keep the baseline at dialog open: a deleted row must not be mistaken for a new server.
    var editingExisting by remember { mutableStateOf(false) }
    fun addServer() {
        editingExisting = false
        editingSsh = SshEnvironmentConfig(name = "我的 VPS", host = "", port = 22, username = "root")
    }
    var testingId by remember { mutableStateOf<String?>(null) }
    var testFeedback by remember { mutableStateOf<SshTestFeedback?>(null) }
    var deletingSsh by remember { mutableStateOf<SshEnvironmentConfig?>(null) }
    val selectedSsh = sshEnvironments.firstOrNull { it.id == activeEnvironmentId }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.workspace_settings_title), style = MaterialTheme.typography.titleMedium) },
                navigationIcon = {
                    DalappIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "返回", onBack)
                },
            )
        },
    ) { padding ->
        EnvironmentChoices(
            phoneSelected = activeEnvironmentId == null,
            selectedServer = selectedSsh?.let {
                stringResource(R.string.workspace_ssh_selected_summary, it.name, sshAuthorizationLabel(it.assistantAllowed))
            },
            serverCount = sshEnvironments.size,
            remoteAssistants = remoteAssistants,
            onPhone = { if (activeEnvironmentId != null) onSelectEnvironment(null) },
            onSsh = { if (sshEnvironments.isEmpty()) addServer() else showServers = true },
            onOpenTerminal = onOpenTerminal,
            onOpenFiles = onOpenFiles,
            modifier = Modifier.dalappPageWidth().fillMaxSize().padding(padding),
        )
    }

    // 服务器单独列出，多台 SSH 主机也不会把远程助手挤到首屏外。
    if (showServers) {
        ModalBottomSheet(
            onDismissRequest = { showServers = false },
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
        ) {
            LazyColumn(
                modifier = Modifier.dalappPageWidth().fillMaxWidth(),
                contentPadding = PaddingValues(DalappSpacing.Page),
                verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
            ) {
                item {
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        itemVerticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.workspace_ssh_choose_default), style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = ::addServer) {
                            Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                            Text("添加服务器")
                        }
                    }
                }
                items(sshEnvironments, key = { it.id }) { ssh ->
                    val selected = activeEnvironmentId == ssh.id
                    val isTesting = testingId == ssh.id
                    val device = hostDevices[ssh.id]
                    val canDeleteSsh = hostStorageReady && !hostStorageFailed && device?.paired != true
                    Surface(
                        onClick = {
                            if (!selected) onSelectEnvironment(ssh.id)
                            showServers = false
                        },
                        shape = RoundedCornerShape(20.dp),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth().semantics { this.selected = selected },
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
                                    Icon(Icons.Rounded.CheckCircle, contentDescription = stringResource(R.string.workspace_default_title), tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                            Text(sshAuthorizationLabel(ssh.assistantAllowed), style = MaterialTheme.typography.labelMedium)
                            if (ssh.assistantAllowed && sshEnvironments.any { it.id != ssh.id && it.assistantAllowed && it.name == ssh.name }) {
                                SelectionContainer {
                                    Text(stringResource(R.string.workspace_ssh_same_name, ssh.id), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            if (selected && !ssh.assistantAllowed) {
                                Text(
                                    stringResource(R.string.workspace_ssh_no_assistant_default),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            val feedback = testFeedback?.takeIf { it.id == ssh.id }
                            if (feedback != null && feedback.message.isNotBlank()) {
                                val feedbackColor = if (feedback.success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                                Row(verticalAlignment = Alignment.Top) {
                                    Icon(
                                        imageVector = if (feedback.success) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        tint = feedbackColor,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = feedback.message,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = feedbackColor,
                                    )
                                }
                            }

                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                itemVerticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(
                                    enabled = !isTesting,
                                    onClick = {
                                        testingId = ssh.id
                                        onTestSsh(ssh) { res ->
                                            testingId = null
                                            testFeedback = res.fold(
                                                onSuccess = { SshTestFeedback(ssh.id, true, "连接成功：$it") },
                                                onFailure = { SshTestFeedback(ssh.id, false, "连接失败：${it.message ?: "未知错误"}") },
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
                                    Text("测试连接")
                                }
                                Spacer(Modifier.weight(1f))
                                IconButton(onClick = { editingExisting = true; editingSsh = ssh }) {
                                    Icon(Icons.Rounded.Edit, contentDescription = "编辑", modifier = Modifier.size(18.dp))
                                }
                                IconButton(onClick = { deletingSsh = ssh }, enabled = canDeleteSsh) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除", modifier = Modifier.size(18.dp))
                                }
                            }
                            TextButton(onClick = { managingHostId = ssh.id }) {
                                Text(stringResource(when {
                                    device?.paired == true -> R.string.host_manage
                                    device != null -> R.string.host_continue_setup
                                    else -> R.string.host_setup
                                }))
                            }
                            if (!hostStorageReady || hostStorageFailed || !canDeleteSsh) {
                                Text(stringResource(when {
                                    !hostStorageReady -> R.string.host_storage_loading
                                    hostStorageFailed -> R.string.host_storage_failed
                                    else -> R.string.host_uninstall_before_ssh_delete
                                }), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showServers) sshEnvironments.firstOrNull { it.id == managingHostId }?.let { target ->
        HostSetupDialog(
            fleet = fleet,
            config = target,
            onDismiss = { managingHostId = null },
            onCreateHosted = { id -> managingHostId = null; showServers = false; onCreateHosted(id) },
            onOpenProviders = onOpenProviders,
        )
    }

    deletingSsh?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingSsh = null },
            title = { Text("删除 SSH 服务器？") },
            text = {
                val change = if (target.id == activeEnvironmentId) "\n" + stringResource(R.string.workspace_ssh_delete_default) else ""
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("将删除「${target.name}」保存的主机、密码和私钥，无法恢复。$change")
                    Text(stringResource(R.string.host_ssh_delete_note))
                }
            },
            confirmButton = {
                TextButton(enabled = hostStorageReady && !hostStorageFailed && hostDevices[target.id]?.paired != true, onClick = {
                    if (!fleet.storageReady.value || fleet.storageFailed.value || fleet.devices.value[target.id]?.paired == true) return@TextButton
                    onDeleteSsh(target.id)
                    if (testFeedback?.id == target.id) testFeedback = null
                    deletingSsh = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deletingSsh = null }) { Text("取消") }
            },
        )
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
        var assistantKey by remember(initial) { mutableStateOf(initial.assistantHostKey) }
        var verifying by remember(initial) { mutableStateOf(false) }
        val assistantAllowed = assistantKey != null
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 }
        val validServer = host.isNotBlank() && port != null && username.isNotBlank()
        var reconnectAuthorization by remember(initial) { mutableStateOf(false) }
        var saving by remember(initial) { mutableStateOf(false) }
        var confirmDiscard by remember(initial) { mutableStateOf(false) }
        val isDirty = name != initial.name || host != initial.host || portText != initial.port.toString() ||
            username != initial.username || authType != initial.authType || password != initial.password ||
            privateKey != initial.privateKeyPem || passphrase != initial.passphrase || rootDir != initial.remoteRootDir ||
            assistantKey != initial.assistantHostKey

        fun updateConnection(changed: Boolean, update: () -> Unit) {
            if (!changed || saving) return
            verifying = false
            update()
            if (assistantKey != null) {
                assistantKey = null
                reconnectAuthorization = true
            }
        }

        AlertDialog(
            // 有改动时点外部不关闭；按返回先确认，避免误丢私钥和口令。
            onDismissRequest = {
                if (!saving) {
                    if (isDirty) confirmDiscard = true else editingSsh = null
                }
            },
            properties = DialogProperties(dismissOnBackPress = !saving, dismissOnClickOutside = !saving && !isDirty),
            title = { Text("配置 SSH 服务器") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, enabled = !saving, label = { Text("名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = host, onValueChange = { next -> updateConnection(host != next) { host = next } },
                            enabled = !saving, label = { Text("主机 / IP") }, singleLine = true, modifier = Modifier.weight(2f),
                        )
                        OutlinedTextField(
                            value = portText, onValueChange = { next ->
                                val digits = next.filter(Char::isDigit)
                                updateConnection(portText != digits) { portText = digits }
                            }, enabled = !saving, label = { Text("端口") }, singleLine = true, modifier = Modifier.weight(1f),
                        )
                    }
                    OutlinedTextField(
                        value = username, onValueChange = { next -> updateConnection(username != next) { username = next } },
                        enabled = !saving, label = { Text("用户名") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = rootDir, onValueChange = { next -> updateConnection(rootDir != next) { rootDir = next } },
                        enabled = !saving, label = { Text("默认工作目录（留空则主目录）") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = authType == SshAuthType.PASSWORD,
                            onClick = { updateConnection(authType != SshAuthType.PASSWORD) { authType = SshAuthType.PASSWORD } },
                            enabled = !saving,
                            label = { Text("密码") },
                        )
                        FilterChip(
                            selected = authType == SshAuthType.PRIVATE_KEY,
                            onClick = { updateConnection(authType != SshAuthType.PRIVATE_KEY) { authType = SshAuthType.PRIVATE_KEY } },
                            enabled = !saving,
                            label = { Text("私钥 PEM") },
                        )
                    }
                    if (authType == SshAuthType.PASSWORD) {
                        OutlinedTextField(
                            value = password,
                            onValueChange = { next -> updateConnection(password != next) { password = next } },
                            enabled = !saving,
                            label = { Text("密码（Keystore 加密保存）") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        OutlinedTextField(
                            value = privateKey,
                            onValueChange = { next -> updateConnection(privateKey != next) { privateKey = next } },
                            enabled = !saving,
                            label = { Text("私钥内容（OpenSSH / PEM）") },
                            minLines = 4,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = passphrase,
                            onValueChange = { next -> updateConnection(passphrase != next) { passphrase = next } },
                            enabled = !saving,
                            label = { Text("私钥口令（可选）") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .toggleable(
                                value = assistantAllowed,
                                enabled = !saving && (assistantAllowed || validServer),
                                role = Role.Switch,
                                onValueChange = { enable ->
                                    if (enable) verifying = true else assistantKey = null
                                },
                            )
                            .heightIn(min = DalappSpacing.TouchTarget),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.workspace_ssh_allow_assistant), Modifier.weight(1f))
                        Switch(checked = assistantAllowed, onCheckedChange = null, enabled = !saving && (assistantAllowed || validServer))
                    }
                    if (port == null) Text(stringResource(R.string.workspace_ssh_invalid_port), color = MaterialTheme.colorScheme.error)
                    assistantKey?.let { key ->
                        SelectionContainer { Text(key, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
                    }
                    Text(stringResource(R.string.workspace_ssh_allow_assistant_note), style = MaterialTheme.typography.bodySmall)
                    if (reconnectAuthorization) {
                        Text(
                            stringResource(R.string.workspace_ssh_reconfirm_authorization),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !saving && !verifying && name.isNotBlank() && validServer,
                    onClick = {
                        if (!saving && port != null) {
                            saving = true
                            onSaveSsh(
                                initial.copy(
                                    name = name.trim(),
                                    host = host.trim(),
                                    port = port,
                                    username = username.trim(),
                                    authType = authType,
                                    password = password,
                                    privateKeyPem = privateKey,
                                    passphrase = passphrase,
                                    remoteRootDir = rootDir.trim(),
                                    assistantHostKey = assistantKey,
                                ),
                                initial.takeIf { editingExisting },
                            ) { saved ->
                                saving = false
                                if (saved) {
                                    editingSsh = null
                                    showServers = true
                                }
                            }
                        }
                    },
                ) { Text(if (saving) stringResource(R.string.workspace_ssh_saving) else "保存") }
            },
            dismissButton = {
                TextButton(enabled = !saving, onClick = { editingSsh = null }) { Text("取消") }
            },
        )

        if (verifying && port != null) {
            val verifiedHost = host.trim()
            VerifySshHost(verifiedHost, port, dismiss = { verifying = false }) { key ->
                if (verifying && host.trim() == verifiedHost && portText.toIntOrNull() == port) {
                    assistantKey = key
                    reconnectAuthorization = false
                }
                verifying = false
            }
        }

        // 放在表单之后，确保确认框叠在表单上方。
        if (confirmDiscard) {
            AlertDialog(
                onDismissRequest = { confirmDiscard = false },
                title = { Text("放弃更改？") },
                text = { Text("填写的服务器信息（含密码和私钥）不会保存。") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDiscard = false
                        editingSsh = null
                    }) { Text("放弃", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDiscard = false }) { Text("继续编辑") }
                },
            )
        }
    }
}

@Composable
private fun sshAuthorizationLabel(allowed: Boolean) = stringResource(
    if (allowed) R.string.workspace_ssh_assistant_allowed else R.string.workspace_ssh_manual_only,
)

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

    // 离开页面会关闭会话，已连接或连接中时先确认。
    var confirmClose by remember { mutableStateOf(false) }
    val sessionActive = state.isConnected || state.isConnecting
    val requestBack: () -> Unit = { if (sessionActive) confirmClose = true else onBack() }
    BackHandler(enabled = sessionActive) { confirmClose = true }
    if (confirmClose) {
        AlertDialog(
            onDismissRequest = { confirmClose = false },
            title = { Text("关闭终端会话？") },
            text = { Text("离开后会断开连接，正在运行的命令会被终止。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClose = false
                    onBack()
                }) { Text("关闭并离开", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClose = false }) { Text("留在终端") }
            },
        )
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
                    DalappIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "返回", requestBack)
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
