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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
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
import com.henry.dalapp.ui.components.*

// -----------------------------------------------------------------------------
// 1. 设备管理与 SSH 授权
// -----------------------------------------------------------------------------

private data class SshTestFeedback(val id: String, val success: Boolean, val message: String)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun EnvironmentsScreen(
    localAssistants: Map<String, String>,
    sshEnvironments: List<SshEnvironmentConfig>,
    dsh: DshWebEntry,
    onSaveSsh: (SshEnvironmentConfig, SshEnvironmentConfig?, (Boolean) -> Unit) -> Unit,
    onDeleteSsh: (String) -> Unit,
    onTestSsh: (SshEnvironmentConfig, (Result<String>) -> Unit) -> Unit,
    onOpenTerminal: (assistantId: String?, sshId: String?) -> Unit,
    onOpenFiles: (assistantId: String?, sshId: String?) -> Unit,
    onBack: () -> Unit,
    fleet: HostFleet,
    onCreateHosted: (String) -> Unit,
    onOpenProviders: () -> Unit,
    phoneHome: PhoneHomeViewModel,
    assistance: HostSetupAssistance? = null,
    selectingBackendForCreation: Boolean = false,
) {
    val hostDevices by fleet.devices.collectAsStateWithLifecycle()
    val hostStorageFailed by fleet.storageFailed.collectAsStateWithLifecycle()
    val hostStorageReady by fleet.storageReady.collectAsStateWithLifecycle()
    var managingHostId by rememberSaveable { mutableStateOf<String?>(null) }
    var managingPhoneHome by remember { mutableStateOf(false) }
    var addingDevice by remember { mutableStateOf(false) }
    var scanningComputer by remember { mutableStateOf(false) }
    val computers = hostDevices.values.filter { it.isLan }.sortedWith(compareBy({ it.name }, { it.sshId }))
    var editingSsh by remember { mutableStateOf<SshEnvironmentConfig?>(null) }
    // Keep the baseline at dialog open: a deleted row must not be mistaken for a new server.
    var editingExisting by remember { mutableStateOf(false) }
    var reopenSetupAfterEdit by remember { mutableStateOf(false) }
    val defaultServerName = stringResource(R.string.devices_default_server_name)
    fun addServer() {
        editingExisting = false
        reopenSetupAfterEdit = selectingBackendForCreation
        editingSsh = SshEnvironmentConfig(name = defaultServerName, host = "", port = 22, username = "root")
    }
    var pendingSsh by remember { mutableStateOf<Pair<SshEnvironmentConfig, (SshEnvironmentConfig) -> Unit>?>(null) }
    fun withIdentity(ssh: SshEnvironmentConfig, action: (SshEnvironmentConfig) -> Unit) {
        pendingSsh = ssh to action
    }
    pendingSsh?.let { (before, action) ->
        val current = sshEnvironments.firstOrNull { it.id == before.id }
        val justVerified = current != null && current.hostVerified &&
            current.copy(assistantHostKey = null, updatedAt = before.updatedAt) == before
        if (current == null || (current != before && !justVerified)) {
            LaunchedEffect(current) { pendingSsh = null }
        } else if (deviceNetworkReady(current.host) { pendingSsh = null }) {
            if (current.hostVerified) {
                LaunchedEffect(current, action) {
                    pendingSsh = null
                    action(current)
                }
            } else if (hostStorageReady) VerifySavedHost(fleet, current) { pendingSsh = null }
        }
    }
    var testingId by remember { mutableStateOf<String?>(null) }
    var testFeedback by remember { mutableStateOf<SshTestFeedback?>(null) }
    var deletingSsh by remember { mutableStateOf<SshEnvironmentConfig?>(null) }
    val testSuccess = stringResource(R.string.devices_ssh_test_success)
    val testFailure = stringResource(R.string.devices_ssh_test_failure)
    val unknownError = stringResource(R.string.devices_ssh_unknown_error)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.devices_title), style = MaterialTheme.typography.titleMedium) },
                navigationIcon = {
                    DalappIconButton(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.devices_back), onBack)
                },
            )
        },
    ) { padding ->
        EnvironmentChoices(
            localAssistants = localAssistants,
            dsh = dsh,
            onAddDevice = { addingDevice = true },
            onOpenPhoneHome = { managingPhoneHome = true },
            onOpenLocalTerminal = { onOpenTerminal(it, null) },
            onOpenLocalFiles = { onOpenFiles(it, null) },
            modifier = Modifier.dalappPageWidth().fillMaxSize().padding(padding),
        ) {
            if (hostStorageFailed) item("pairing_error") {
                Text(stringResource(R.string.host_storage_failed), color = MaterialTheme.colorScheme.error)
            }
            if (selectingBackendForCreation) item("choose_backend_server") {
                Text(stringResource(R.string.devices_choose_backend), style = MaterialTheme.typography.bodyMedium)
            }
            if (computers.isNotEmpty()) item("lan_devices") { DeviceSectionTitle(stringResource(R.string.devices_pc_section)) }
            items(computers, key = { "lan:${it.sshId}" }) { computer ->
                Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(computer.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        HostMessage(when {
                            !computer.paired -> R.string.devices_qr_receipt
                            computer.outdated -> R.string.devices_pc_version
                            computer.online -> R.string.host_connected
                            else -> R.string.host_not_connected
                        })
                        HostDialogButton(if (computer.paired) R.string.host_manage else R.string.devices_qr_resume,
                            onClick = { managingHostId = computer.sshId })
                    }
                }
            }
            item("ssh_devices") { DeviceSectionTitle(stringResource(R.string.devices_ssh)) }
            if (sshEnvironments.isEmpty()) item("no_ssh_devices") {
                Text(stringResource(R.string.devices_ssh_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(sshEnvironments, key = { "ssh:${it.id}" }) { ssh ->
                val isTesting = testingId == ssh.id
                val authorized = ssh.assistantIds.filter { it in localAssistants && ssh.allowsAssistant(it) }
                val device = hostDevices[ssh.id]
                val pairingKnown = hostStorageReady && !hostStorageFailed
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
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
                        }
                        Text(
                            if (authorized.isEmpty()) stringResource(R.string.workspace_ssh_manual_only)
                            else stringResource(R.string.devices_ssh_authorized, authorized.sortedBy { localAssistants.getValue(it) }
                                .map { assistantDeviceName(it, localAssistants) }.joinToString("、")),
                            style = MaterialTheme.typography.labelMedium,
                        )
                        if (authorized.isNotEmpty() && sshEnvironments.any { other ->
                                other.id != ssh.id && other.name == ssh.name && authorized.any(other::allowsAssistant)
                            }) {
                            SelectionContainer {
                                Text(stringResource(R.string.workspace_ssh_same_name, ssh.id), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        DeviceFileTerminalActions(
                            onOpenFiles = { withIdentity(ssh) { onOpenFiles(null, it.id) } },
                            onOpenTerminal = { withIdentity(ssh) { onOpenTerminal(null, it.id) } },
                        )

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
                                enabled = testingId == null,
                                onClick = {
                                    withIdentity(ssh) { trusted ->
                                        testingId = trusted.id
                                        onTestSsh(trusted) { res ->
                                            testingId = null
                                            testFeedback = res.fold(
                                                onSuccess = { SshTestFeedback(ssh.id, true, testSuccess.format(it)) },
                                                onFailure = { SshTestFeedback(ssh.id, false, testFailure.format(it.message ?: unknownError)) },
                                            )
                                        }
                                    }
                                },
                            ) {
                                if (isTesting) {
                                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Rounded.NetworkCheck, contentDescription = null, modifier = Modifier.size(15.dp))
                                }
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.devices_ssh_test))
                            }
                            IconButton(onClick = { editingExisting = true; reopenSetupAfterEdit = false; editingSsh = ssh }) {
                                Icon(Icons.Rounded.Edit, contentDescription = stringResource(R.string.devices_ssh_edit), modifier = Modifier.size(18.dp))
                            }
                            IconButton(onClick = { deletingSsh = ssh }, enabled = pairingKnown) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = stringResource(R.string.devices_ssh_delete), modifier = Modifier.size(18.dp))
                            }
                        }
                        TextButton(onClick = { managingHostId = ssh.id }) {
                            Text(stringResource(when {
                                device?.paired == true -> R.string.host_manage
                                device != null -> R.string.host_continue_setup
                                else -> R.string.host_setup
                            }))
                        }

                    }
                }
            }
        }
    }

    if (managingPhoneHome) PhoneHomeDialog(phoneHome) { managingPhoneHome = false }

    if (addingDevice) {
        AlertDialog(
            onDismissRequest = { addingDevice = false },
            title = { Text(stringResource(R.string.devices_add_device)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { addingDevice = false; scanningComputer = true },
                        enabled = hostStorageReady && !hostStorageFailed, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.devices_scan_pc))
                    }
                    OutlinedButton(onClick = { addingDevice = false; addServer() }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.devices_add_ssh))
                    }
                    if (!hostStorageReady) HostProgress(R.string.host_storage_loading)
                    else if (hostStorageFailed) HostMessage(R.string.host_storage_failed, error = true)
                }
            },
            confirmButton = { HostDialogButton(R.string.devices_cancel, { addingDevice = false }) },
        )
    }

    if (scanningComputer) {
        LanPairingDialog(fleet, onDismiss = { scanningComputer = false }, onPaired = { id ->
            scanningComputer = false
            managingHostId = id
        }, onOpenProviders = { scanningComputer = false; onOpenProviders() })
    }

    hostDevices[managingHostId]?.takeIf { it.isLan }?.let { device ->
        key(device.sshId) {
            val close = { managingHostId = null }
            if (device.paired) {
                val address = device.lanAddress
                if (address != null && deviceNetworkReady(address, lanDevice = true, onCancel = close)) {
                    val profiles by fleet.profiles.collectAsStateWithLifecycle()
                    HostManagementDialog(fleet, device, profiles, onDismiss = close,
                        onCreateHosted = { id -> close(); onCreateHosted(id) }, onOpenProviders = onOpenProviders,
                        phoneAssistants = assistance?.phoneAssistants.orEmpty())
                }
            } else {
                LanPairingDialog(fleet, initialPending = device, onDismiss = close, onPaired = { managingHostId = it },
                    onOpenProviders = { close(); onOpenProviders() })
            }
        }
    }

    sshEnvironments.firstOrNull { it.id == managingHostId }?.let { target ->
        HostSetupDialog(
            fleet = fleet,
            config = target,
            onDismiss = { managingHostId = null },
            onCreateHosted = { id -> managingHostId = null; onCreateHosted(id) },
            onOpenProviders = onOpenProviders,
            assistance = assistance,
            onEditConnection = {
                managingHostId = null
                editingExisting = true
                reopenSetupAfterEdit = true
                editingSsh = target
            },
            onChooseAnotherServer = { managingHostId = null },
        )
    }

    deletingSsh?.let { target ->
        if (hostDevices[target.id]?.paired == true) {
            AlertDialog(
                onDismissRequest = { deletingSsh = null },
                title = { Text(stringResource(R.string.host_before_delete_title)) },
                text = { Text(stringResource(R.string.host_uninstall_before_ssh_delete, target.name)) },
                confirmButton = {
                    TextButton(onClick = { deletingSsh = null; managingHostId = target.id }) {
                        Text(stringResource(R.string.host_manage))
                    }
                },
                dismissButton = { TextButton(onClick = { deletingSsh = null }) { Text(stringResource(R.string.devices_cancel)) } },
            )
        } else AlertDialog(
            onDismissRequest = { deletingSsh = null },
            title = { Text(stringResource(R.string.devices_ssh_delete_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.devices_ssh_delete_body, target.name))
                    Text(stringResource(R.string.host_ssh_delete_note))
                }
            },
            confirmButton = {
                TextButton(enabled = hostStorageReady && !hostStorageFailed && hostDevices[target.id]?.paired != true, onClick = {
                    if (!fleet.storageReady.value || fleet.storageFailed.value || fleet.devices.value[target.id]?.paired == true) return@TextButton
                    onDeleteSsh(target.id)
                    if (testFeedback?.id == target.id) testFeedback = null
                    deletingSsh = null
                }) { Text(stringResource(R.string.devices_ssh_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deletingSsh = null }) { Text(stringResource(R.string.devices_cancel)) }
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
        var keyPending by remember(initial) { mutableStateOf(false) }
        val credentialReady = authType == SshAuthType.PASSWORD || (!keyPending && privateKey.isNotBlank())
        var rootDir by remember(initial) { mutableStateOf(initial.remoteRootDir) }
        var assistantKey by remember(initial) { mutableStateOf(initial.assistantHostKey) }
        var selectedAssistants by remember(initial) {
            mutableStateOf(initial.assistantIds.takeIf { initial.assistantAllowed }.orEmpty())
        }
        var afterVerification by remember(initial) { mutableStateOf<((String) -> Unit)?>(null) }
        val authorizedAssistants = selectedAssistants.intersect(localAssistants.keys)
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 }
        val validServer = host.isNotBlank() && port != null && username.isNotBlank()
        var reconnectAuthorization by remember(initial) { mutableStateOf(false) }
        var saving by remember(initial) { mutableStateOf(false) }
        var confirmDiscard by remember(initial) { mutableStateOf(false) }
        val isDirty = keyPending || name != initial.name || host != initial.host || portText != initial.port.toString() ||
            username != initial.username || authType != initial.authType || password != initial.password ||
            privateKey != initial.privateKeyPem || passphrase != initial.passphrase || rootDir != initial.remoteRootDir ||
            assistantKey != initial.assistantHostKey || selectedAssistants != initial.assistantIds

        // 试连只针对弹窗里当前填写的内容；连接字段一变，旧结果即失效。
        var draftTest by remember(initial) { mutableStateOf<Result<String>?>(null) }
        var draftTesting by remember(initial) { mutableStateOf(false) }
        var testRun by remember(initial) { mutableStateOf(0) }

        fun updateConnection(changed: Boolean, update: () -> Unit) {
            if (!changed || saving) return
            testRun++
            draftTesting = false
            draftTest = null
            afterVerification = null
            val previousHost = host.trim()
            val previousPort = portText.toIntOrNull()
            update()
            if (!host.trim().equals(previousHost, true) || portText.toIntOrNull() != previousPort) {
                assistantKey = initial.assistantHostKey.takeIf {
                    initial.host.trim().equals(host.trim(), true) && initial.port == portText.toIntOrNull()
                }
            }
            reconnectAuthorization = reconnectAuthorization || selectedAssistants.isNotEmpty()
            selectedAssistants = emptySet()
        }

        fun verified(action: (String) -> Unit) {
            val key = assistantKey
            if (key != null) action(key) else afterVerification = action
        }

        val dismissEditor = {
            if (!saving && afterVerification == null) {
                if (isDirty) confirmDiscard = true else editingSsh = null
            }
        }
        AlertDialog(
            onDismissRequest = dismissEditor,
            properties = DialogProperties(dismissOnBackPress = !saving, dismissOnClickOutside = !saving && !isDirty),
            title = { Text(stringResource(R.string.devices_ssh_edit_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, enabled = !saving, label = { Text(stringResource(R.string.devices_ssh_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = host, onValueChange = { next -> updateConnection(host != next) { host = next } },
                            enabled = !saving, label = { Text(stringResource(R.string.devices_ssh_host)) }, singleLine = true, modifier = Modifier.weight(2f),
                        )
                        OutlinedTextField(
                            value = portText, onValueChange = { next ->
                                val digits = next.filter(Char::isDigit)
                                updateConnection(portText != digits) { portText = digits }
                            }, enabled = !saving, label = { Text(stringResource(R.string.devices_ssh_port)) }, singleLine = true, modifier = Modifier.weight(1f),
                        )
                    }
                    OutlinedTextField(
                        value = username, onValueChange = { next -> updateConnection(username != next) { username = next } },
                        enabled = !saving, label = { Text(stringResource(R.string.devices_ssh_username)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = rootDir, onValueChange = { next -> updateConnection(rootDir != next) { rootDir = next } },
                        enabled = !saving, label = { Text(stringResource(R.string.devices_ssh_root)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = authType == SshAuthType.PASSWORD,
                            onClick = { updateConnection(authType != SshAuthType.PASSWORD) { keyPending = false; authType = SshAuthType.PASSWORD } },
                            enabled = !saving,
                            label = { Text(stringResource(R.string.devices_ssh_password)) },
                        )
                        FilterChip(
                            selected = authType == SshAuthType.PRIVATE_KEY,
                            onClick = { updateConnection(authType != SshAuthType.PRIVATE_KEY) { authType = SshAuthType.PRIVATE_KEY } },
                            enabled = !saving,
                            label = { Text(stringResource(R.string.devices_ssh_private_key)) },
                        )
                    }
                    if (authType == SshAuthType.PASSWORD) {
                        OutlinedTextField(
                            value = password,
                            onValueChange = { next -> updateConnection(password != next) { password = next } },
                            enabled = !saving,
                            label = { Text(stringResource(R.string.devices_ssh_password_saved)) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        key(initial.id) {
                            SshPrivateKeyField(
                                currentKey = privateKey, enabled = !saving,
                                onPending = { keyPending = it },
                                onReady = { next, phrase ->
                                    updateConnection(privateKey != next || passphrase != phrase) {
                                        privateKey = next
                                        passphrase = phrase
                                    }
                                },
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !saving && !draftTesting && validServer && credentialReady,
                            onClick = {
                                afterVerification = { pin ->
                                    val run = ++testRun
                                    draftTesting = true
                                    draftTest = null
                                    onTestSsh(
                                        initial.copy(
                                            host = host.trim(), port = port ?: initial.port, username = username.trim(),
                                            authType = authType, password = password, privateKeyPem = privateKey,
                                            passphrase = passphrase, remoteRootDir = rootDir.trim(),
                                            assistantHostKey = pin, assistantIds = emptySet(),
                                        ),
                                    ) { res ->
                                        if (run == testRun) {
                                            draftTesting = false
                                            draftTest = res
                                        }
                                    }
                                }
                            },
                        ) { Text(stringResource(R.string.devices_ssh_test)) }
                        if (draftTesting) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                    draftTest?.let { res ->
                        Text(
                            res.fold(
                                onSuccess = { testSuccess.format(it) },
                                onFailure = { testFailure.format(it.message ?: unknownError) },
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (res.isSuccess) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                    }
                    Text(stringResource(R.string.devices_ssh_assistants), style = MaterialTheme.typography.titleSmall)
                    if (localAssistants.isEmpty()) {
                        Text(stringResource(R.string.devices_ssh_no_assistants), style = MaterialTheme.typography.bodySmall)
                    }
                    for ((id, _) in localAssistants.orderedEntries()) {
                        val checked = id in authorizedAssistants
                        val canChange = !saving && afterVerification == null && (checked || (validServer && credentialReady))
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .toggleable(checked, enabled = canChange, role = Role.Checkbox) { grant ->
                                    when {
                                        !grant -> {
                                            selectedAssistants = authorizedAssistants - id
                                        }
                                        else -> verified {
                                            selectedAssistants = authorizedAssistants + id
                                            reconnectAuthorization = false
                                        }
                                    }
                                }
                                .heightIn(min = DalappSpacing.TouchTarget),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null, enabled = canChange)
                            Text(assistantDeviceName(id, localAssistants), Modifier.weight(1f))
                        }
                    }
                    if (port == null) Text(stringResource(R.string.workspace_ssh_invalid_port), color = MaterialTheme.colorScheme.error)
                    assistantKey?.let { key ->
                        SelectionContainer { Text(key, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
                    }
                    Text(stringResource(R.string.devices_ssh_assistant_note), style = MaterialTheme.typography.bodySmall)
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
                    enabled = !saving && afterVerification == null && name.isNotBlank() && validServer && credentialReady,
                    onClick = {
                        if (!saving && afterVerification == null && port != null && credentialReady) {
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
                                    assistantIds = if (assistantKey.isNullOrBlank()) emptySet() else authorizedAssistants,
                                ),
                                initial.takeIf { editingExisting },
                            ) { saved ->
                                saving = false
                                if (saved) {
                                    editingSsh = null
                                    if (reopenSetupAfterEdit) managingHostId = initial.id
                                    reopenSetupAfterEdit = false
                                }
                            }
                        }
                    },
                ) { Text(if (saving) stringResource(R.string.workspace_ssh_saving) else stringResource(R.string.devices_save)) }
            },
            dismissButton = {
                TextButton(enabled = !saving, onClick = dismissEditor) { Text(stringResource(R.string.devices_cancel)) }
            },
        )

        val pending = afterVerification
        if (pending != null && port != null && deviceNetworkReady(host.trim()) { afterVerification = null }) {
            val verifiedHost = host.trim()
            val knownKey = assistantKey
            if (knownKey != null) {
                LaunchedEffect(pending) {
                    if (afterVerification === pending) {
                        afterVerification = null
                        pending(knownKey)
                    }
                }
            } else VerifySshHost(verifiedHost, port, dismiss = { afterVerification = null }) { key ->
                if (afterVerification === pending && host.trim() == verifiedHost && portText.toIntOrNull() == port) {
                    assistantKey = key
                    pending(key)
                }
                afterVerification = null
            }
        }
        // 放在表单之后，确保确认框叠在表单上方。
        if (confirmDiscard) {
            AlertDialog(
                onDismissRequest = { confirmDiscard = false },
                title = { Text(stringResource(R.string.devices_discard_title)) },
                text = { Text(stringResource(R.string.devices_discard_body)) },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDiscard = false
                        editingSsh = null
                    }) { Text(stringResource(R.string.devices_discard), color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(R.string.devices_continue_editing)) }
                },
            )
        }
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
