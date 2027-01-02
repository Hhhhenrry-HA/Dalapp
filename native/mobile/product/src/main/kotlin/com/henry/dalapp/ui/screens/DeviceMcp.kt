package com.henry.dalapp.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.WireAccountReply
import com.henry.dalapp.contract.resident.WireAccountRow
import com.henry.dalapp.contract.resident.WireDeviceCommand
import com.henry.dalapp.contract.resident.WireDeviceOverview
import com.henry.dalapp.contract.resident.WireDeviceService
import com.henry.dalapp.contract.resident.WireHostReply
import com.henry.dalapp.contract.resident.WireMcpInstallProblem
import com.henry.dalapp.contract.resident.WireMcpInstallReply
import com.henry.dalapp.contract.resident.WireMcpManageReply
import com.henry.dalapp.contract.resident.WireMcpSource
import com.henry.dalapp.contract.resident.WirePhoneReply
import com.henry.dalapp.contract.resident.WireRemoteFileReply
import com.henry.dalapp.contract.resident.WireTerminalAction
import com.henry.dalapp.contract.resident.WireTerminalOpenReply
import com.henry.dalapp.contract.resident.WireTerminalReply
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject

internal fun deviceMessage(code: String?, files: Boolean = false) = when (code) {
    "login" -> R.string.ext_ssh_login
    "changed" -> R.string.ext_ssh_changed
    "connection" -> R.string.ext_ssh_connection
    "busy" -> if (files) R.string.remote_files_busy else R.string.ext_ssh_busy
    "runtime" -> R.string.ext_ssh_runtime
    "no_sftp" -> R.string.remote_files_sftp
    "invalid_root" -> R.string.ssh_root_invalid
    "root_missing" -> R.string.ssh_root_missing
    "write_unsupported" -> R.string.remote_files_unsupported
    "registry" -> R.string.ext_ssh_registry
    "entry" -> R.string.ext_ssh_entry
    "mismatch" -> R.string.ext_ssh_mismatch
    "folder" -> R.string.ext_ssh_folder
    "key" -> R.string.ext_ssh_key
    "empty" -> R.string.ext_ssh_empty
    "install" -> R.string.ext_ssh_install_failed
    "timeout", "unconfirmed" -> if (files) R.string.remote_files_unknown else R.string.ext_ssh_unknown
    "unavailable", "denied" -> R.string.ext_ssh_offline
    "stale" -> if (files) R.string.remote_files_changed else R.string.network_edit_stale
    "invalid" -> if (files) R.string.remote_files_invalid else R.string.ext_invalid
    "not_text", "not_regular" -> R.string.remote_files_text
    "read_only", "access" -> R.string.remote_files_access
    "large" -> R.string.remote_files_large
    "exists" -> R.string.remote_files_exists
    "missing", "conflict" -> if (files) R.string.remote_files_changed else R.string.ext_ssh_failed
    else -> if (files) R.string.remote_files_unknown else R.string.ext_ssh_failed
}

private fun mcpMessage(problem: WireMcpInstallProblem) = when (problem) {
    WireMcpInstallProblem.Package -> R.string.ext_ssh_helper_package
    WireMcpInstallProblem.Platform -> R.string.vps_platform
    WireMcpInstallProblem.Upload -> R.string.ext_ssh_helper_upload
    WireMcpInstallProblem.Exec -> R.string.ext_ssh_helper_exec
    else -> deviceMessage(problem.key)
}

private fun accountMessage(reply: WireAccountReply) = when (reply) {
    WireAccountReply.Ok, is WireAccountReply.Saved, is WireAccountReply.Probe -> 0
    WireAccountReply.Login -> R.string.ext_ssh_login
    WireAccountReply.Changed -> R.string.ext_ssh_changed
    WireAccountReply.Connection -> R.string.ext_ssh_connection
    WireAccountReply.Key -> R.string.ext_ssh_key
    WireAccountReply.InvalidRoot -> R.string.ssh_root_invalid
    WireAccountReply.Unavailable -> R.string.ext_ssh_offline
    WireAccountReply.Stale -> R.string.network_edit_stale
    is WireAccountReply.Permission -> R.string.ext_ssh_failed
}

/** What the install dialog checks: a pasted package, or an update of an installed one. */
internal data class McpInstall(val source: WireMcpSource.Package, val account: String? = null, val installed: InstalledMcp? = null)

internal data class InstalledMcp(val id: String, val version: String)

internal fun Context.localDevicesAllowed() = android.os.Build.VERSION.SDK_INT < 37 ||
    checkSelfPermission(android.Manifest.permission.ACCESS_LOCAL_NETWORK) == android.content.pm.PackageManager.PERMISSION_GRANTED

internal class DeviceList(private val resident: AndroidResident, private val scope: CoroutineScope, private val context: Context) {
    val workspaceNames = WorkspaceNames(resident)
    var permission by mutableStateOf<Pair<String, CompletableDeferred<Boolean>>?>(null)
        private set
    var accounts by mutableStateOf(emptyList<WireAccountRow>())
        private set
    var services by mutableStateOf(emptyList<WireDeviceService>())
        private set
    var issue by mutableIntStateOf(0)
    var busy by mutableStateOf(false)
        private set

    // Only retry the initial permission challenge. No bytes have been sent to the device.
    private suspend fun <T> connect(input: WireDeviceCommand, interactive: Boolean = true,
        read: (JsonObject) -> T, denied: (T) -> T? = { null }, permissionHost: (T) -> String?): T? {
        suspend fun send() = read(resident.device(input, context.localDevicesAllowed()))
        val reply = send()
        val host = permissionHost(reply) ?: return reply
        if (!interactive) return denied(reply)
        val answer = CompletableDeferred<Boolean>()
        permission = host to answer
        val allowed = try { answer.await() } finally { permission = null }
        return if (allowed) send() else denied(reply)
    }

    // Do not decode a successful packet again in the caller. Only the initial
    // local permission challenge can ask Android to continue the same action.
    suspend fun host(input: WireDeviceCommand, interactive: Boolean): WireHostReply =
        checkNotNull(connect(input, interactive, WireHostReply::read, denied = { it }) {
            (it as? WireHostReply.Permission)?.host
        })

    suspend fun phone(input: WireDeviceCommand.PhoneLink, interactive: Boolean): WirePhoneReply =
        checkNotNull(connect(input, interactive, WirePhoneReply::read, denied = { it }) {
            (it as? WirePhoneReply.Permission)?.host
        })

    suspend fun openTerminal(input: WireDeviceCommand): WireTerminalOpenReply? =
        connect(input, read = { WireTerminalOpenReply.read(it) }) {
            (it as? WireTerminalOpenReply.Permission)?.host
        }

    suspend fun terminal(visit: String, action: WireTerminalAction): WireTerminalReply =
        WireTerminalReply.read(resident.device(WireDeviceCommand.Terminal(visit, action)))

    fun refresh() = dispatch(WireDeviceCommand.Overview) {
        updateOverview(WireDeviceOverview.read(resident.device(WireDeviceCommand.Overview)))
        true
    }

    fun remoteFile(input: WireDeviceCommand.Files, done: (WireRemoteFileReply) -> Unit) = dispatch(input) {
        val reply = connect(input, read = { WireRemoteFileReply.read(it) }) {
            (it as? WireRemoteFileReply.Permission)?.host
        } ?: return@dispatch false
        when (reply) {
            is WireRemoteFileReply.Failed -> issue = deviceMessage(reply.problem.key, files = true)
            is WireRemoteFileReply.Permission -> issue = R.string.remote_files_unknown
            else -> done(reply)
        }
        true
    }

    fun manageMcp(input: WireDeviceCommand) = dispatch(input) {
        val reply = connect(input, read = { WireMcpManageReply.read(it) }) {
            (it as? WireMcpManageReply.Permission)?.host
        } ?: return@dispatch false
        when (reply) {
            is WireMcpManageReply.Ok -> Unit
            is WireMcpManageReply.Failed -> issue = mcpMessage(reply.problem)
            is WireMcpManageReply.Permission -> issue = R.string.ext_ssh_failed
        }
        true
    }

    /** SSH account commands. Rust's reply alone decides whether the step succeeded. */
    fun account(input: WireDeviceCommand, done: (WireAccountReply) -> Unit = {}) = dispatch(input) {
        val result = connect(input, read = { WireAccountReply.read(it) }) {
            (it as? WireAccountReply.Permission)?.host
        } ?: return@dispatch false
        issue = accountMessage(result)
        if (issue == 0) done(result)
        true
    }

    fun mcpInstall(input: WireDeviceCommand, done: (WireMcpInstallReply) -> Unit) = dispatch(input) {
        val result = connect(input, read = { WireMcpInstallReply.read(it) }) {
            (it as? WireMcpInstallReply.Permission)?.host
        } ?: return@dispatch false
        when (result) {
            is WireMcpInstallReply.Failed -> issue = mcpMessage(result.problem)
            is WireMcpInstallReply.Permission -> issue = R.string.ext_ssh_failed
            else -> done(result)
        }
        true
    }

    private fun updateOverview(next: WireDeviceOverview) {
        accounts = next.accounts
        services = next.services
    }

    private fun dispatch(input: WireDeviceCommand, run: suspend () -> Boolean) {
        if (busy) return
        busy = true
        issue = 0
        scope.launch {
            try {
                val refresh = try {
                    run() && input != WireDeviceCommand.Overview &&
                        input !is WireDeviceCommand.Files && input !is WireDeviceCommand.TestAccount
                } catch (cancel: CancellationException) { throw cancel }
                catch (failure: Exception) {
                    issue = deviceMessage(failure.bindingCode(), input is WireDeviceCommand.Files)
                    // An install with no receipt may still have a local record to inspect.
                    input is WireDeviceCommand.Install
                }
                if (refresh) {
                    try {
                        updateOverview(WireDeviceOverview.read(resident.device(WireDeviceCommand.Overview)))
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (failure: Exception) {
                        if (issue == 0) issue = deviceMessage(failure.bindingCode())
                    }
                }
            } finally { busy = false }
        }
    }

    @Composable
    fun Status() {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (issue != 0) Text(stringResource(issue), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
internal fun rememberDevices(resident: AndroidResident, load: Boolean = true): DeviceList {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val devices = remember(resident) { DeviceList(resident, scope, context) }
    devices.permission?.let { (host, answer) -> LocalDeviceAccess(host, answer) }
    LaunchedEffect(devices, load) { if (load) devices.refresh() }
    return devices
}

@Composable
internal fun LocalDeviceAccess(host: String, answer: CompletableDeferred<Boolean>) {
    val context = LocalContext.current
    var denied by remember(answer) { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) answer.complete(true) else denied = true
    }
    LifecycleResumeEffect(answer) {
        if (context.localDevicesAllowed()) answer.complete(true)
        onPauseOrDispose { }
    }
    AlertDialog(
        onDismissRequest = { answer.complete(false) },
        title = { Text(stringResource(R.string.devices_lan_title)) },
        text = { Text(stringResource(if (denied) R.string.devices_lan_denied else R.string.devices_lan_reason, host)) },
        confirmButton = { TextButton(onClick = {
            if (denied) context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)))
            else launcher.launch(android.Manifest.permission.ACCESS_LOCAL_NETWORK)
        }) { Text(stringResource(if (denied) R.string.devices_lan_settings else R.string.devices_lan_continue)) } },
        dismissButton = { TextButton(onClick = { answer.complete(false) }) { Text(stringResource(android.R.string.cancel)) } }
    )
}

@Composable
private fun Choice(label: String, selected: Boolean, enabled: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected, enabled, Role.RadioButton, onClick = choose).padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun InstallDeviceMcp(devices: DeviceList, install: McpInstall, cancel: () -> Unit, installed: () -> Unit) {
    val source = install.source
    var adding by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(install.account) }
    var args by remember { mutableStateOf(source.arguments.text()) }
    var inspection by remember { mutableStateOf<WireMcpInstallReply?>(null) }
    var entry by remember { mutableStateOf<String?>(null) }
    var accepted by remember { mutableStateOf(false) }
    val account = devices.accounts.singleOrNull { it.ready && it.id == selected }
    val checked = inspection
    val plan = checked as? WireMcpInstallReply.Inspected
    val current = install.installed
    val enabled = !devices.busy
    fun reset() { inspection = null; entry = null; accepted = false; devices.issue = 0 }
    if (adding) {
        LoginDialog(devices, null, { adding = false }) { selected = it; adding = false; reset() }
        return
    }
    AlertDialog(
        onDismissRequest = { if (enabled) cancel() },
        title = { Text(stringResource(when {
            current != null -> R.string.ext_ssh_update
            plan == null -> R.string.ext_ssh_choose
            else -> R.string.ext_ssh_install_confirm
        })) },
        text = {
            DalappDialogBody {
                Text(source.`package` + "@" + source.version, style = MaterialTheme.typography.titleSmall)
                if (current != null) Text(stringResource(R.string.ext_ssh_current, current.version))
                devices.accounts.filter { it.ready && (current == null || it.id == selected) }.forEach { row ->
                    val id = row.id
                    Choice(id, id == selected, enabled) { selected = id; reset() }
                }
                if (current == null) TextButton(enabled = enabled, onClick = { adding = true }) {
                    Text(stringResource(R.string.ext_ssh_new))
                }
                if (account != null) Text(account.pin, style = MaterialTheme.typography.labelSmall)
                OutlinedTextField(args, { args = it; reset() }, Modifier.fillMaxWidth(), enabled = enabled,
                    label = { Text(stringResource(R.string.ext_ssh_args)) }, maxLines = 5,
                    supportingText = { Text(stringResource(R.string.ext_ssh_args_hint)) })
                when {
                    checked == WireMcpInstallReply.Current -> Text(stringResource(R.string.ext_ssh_latest))
                    plan == null -> {
                        Text(stringResource(R.string.ext_ssh_check))
                        Text(stringResource(R.string.ext_ssh_low), color = MaterialTheme.colorScheme.error)
                    }
                    else -> {
                        Text(stringResource(R.string.ext_ssh_details, plan.version, plan.node, plan.npm))
                        if (plan.engine.isNotEmpty()) Text(stringResource(R.string.ext_ssh_engine, plan.engine))
                        Text(stringResource(R.string.ext_ssh_bin))
                        plan.entries.forEach { name ->
                            Choice(name, name == entry, enabled) { entry = name; accepted = false }
                        }
                        Text(stringResource(R.string.ext_ssh_place))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(accepted, { accepted = it }, enabled = enabled && entry != null)
                            Text(stringResource(R.string.ext_ssh_approve))
                        }
                    }
                }
                devices.Status()
            }
        },
        confirmButton = {
            if (checked == null) {
                TextButton(enabled = enabled && account != null, onClick = {
                    val login = account ?: return@TextButton
                    devices.mcpInstall(WireDeviceCommand.Inspect(login.id, login.pin,
                        source.`package`, source.version, args, current?.id)) {
                        inspection = it
                        entry = (it as? WireMcpInstallReply.Inspected)?.default_entry
                    }
                }) { Text(stringResource(R.string.ext_ssh_inspect)) }
            } else if (plan != null) TextButton(enabled = enabled && accepted && entry != null, onClick = {
                val bin = entry ?: return@TextButton
                reset()
                devices.mcpInstall(WireDeviceCommand.Install(plan.nonce, bin)) {
                    if (it == WireMcpInstallReply.Ok) installed()
                }
            }) { Text(stringResource(R.string.ext_ssh_confirm)) }
        },
        dismissButton = { TextButton(enabled = enabled, onClick = cancel) { Text(stringResource(android.R.string.cancel)) } }
    )
}
