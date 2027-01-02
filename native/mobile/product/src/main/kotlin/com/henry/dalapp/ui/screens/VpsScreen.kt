package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.contract.resident.Command
import com.henry.dalapp.contract.resident.HostMethod
import com.henry.dalapp.contract.resident.WireHostAction
import com.henry.dalapp.contract.resident.WirePcAction
import com.henry.dalapp.contract.resident.WireDeviceRoute
import com.henry.dalapp.contract.resident.WireMailHost
import com.henry.dalapp.contract.resident.WireAccountRow
import com.henry.dalapp.contract.resident.WireServerRow
import com.henry.dalapp.contract.resident.WireComputerRow
import com.henry.dalapp.contract.resident.WireHostPanel
import com.henry.dalapp.contract.resident.WireHostPhase
import com.henry.dalapp.contract.resident.WireHostRecovery
import com.henry.dalapp.contract.resident.WireHostReply
import com.henry.dalapp.contract.resident.WireHostFailure
import com.henry.dalapp.contract.resident.WireBindingProgress
import com.henry.dalapp.contract.resident.WireBindingStep
import androidx.compose.foundation.text.selection.SelectionContainer
import com.henry.dalapp.contract.resident.WireDeviceCommand
import com.henry.dalapp.contract.resident.WirePeerOperation
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import kotlinx.coroutines.*

internal fun WireServerRow.route() = WireDeviceRoute(id, pin, windows = false, paired = server)
internal fun WireMailHost.route() = WireDeviceRoute(id, pin, windows = false, paired = server)
internal fun WireComputerRow.route() = WireDeviceRoute(id, pin, windows)

internal fun WireHostReply.hostValue() = when (this) {
    is WireHostReply.Ok -> value
    is WireHostReply.Error -> throw HomeFailure(failure)
    is WireHostReply.Permission -> throw HomeFailure(denied)
}

@Composable
internal fun HostIssue(message: Int, failure: WireHostFailure?) {
    val binding = failure?.binding
    if (failure == null || binding == null) {
        Text(stringResource(message), color = MaterialTheme.colorScheme.error)
        return
    }
    val progress = when (binding.progress) {
        WireBindingProgress.NotSent -> R.string.vps_binding_not_sent
        WireBindingProgress.Pending -> R.string.vps_binding_pending
        WireBindingProgress.Rejected -> R.string.vps_binding_rejected
        WireBindingProgress.SaveReceipt -> R.string.vps_binding_save_receipt
        WireBindingProgress.Applied -> R.string.vps_binding_applied
    }
    Text(stringResource(progress), color = MaterialTheme.colorScheme.error)
    if (binding.progress != WireBindingProgress.Applied) {
        Text(stringResource(R.string.vps_binding_code, failure.code), style = MaterialTheme.typography.bodySmall)
    }
    binding.issues.forEach { issue ->
        val reason = when (issue.step) {
            WireBindingStep.BindingCleanup -> R.string.vps_binding_cleanup
            WireBindingStep.BindingRestart -> R.string.vps_binding_restart
            WireBindingStep.BindingRuntime -> R.string.vps_binding_runtime
        }
        Text(stringResource(reason), color = MaterialTheme.colorScheme.error)
        issue.code?.let { Text(stringResource(R.string.vps_binding_code, it), style = MaterialTheme.typography.bodySmall) }
    }
    binding.clear_error?.let { code ->
        Text(stringResource(R.string.vps_binding_clear), color = MaterialTheme.colorScheme.error)
        Text(stringResource(R.string.vps_binding_code, code), style = MaterialTheme.typography.bodySmall)
    }
    SelectionContainer {
        Text(stringResource(R.string.vps_binding_reference, binding.operation), style = MaterialTheme.typography.bodySmall)
    }
}

internal class VpsPage<T>(
    val title: Int,
    private val load: suspend Vps.() -> T,
    val fullScreen: Boolean = false,
    private val content: @Composable Vps.(T) -> Unit,
) {
    suspend fun prepare(ui: Vps): @Composable () -> Unit {
        val data = load(ui)
        return { content(ui, data) }
    }
}
internal class VpsConfirmation(val label: Int, val reason: Int, val subject: String, val action: () -> Unit)

internal class Vps(
    private val devices: DeviceList,
    private val account: WireDeviceRoute?,
    private val scope: CoroutineScope,
    first: VpsPage<*>? = null,
    private val interactive: Boolean = true,
) {
    val workspaceNames get() = devices.workspaceNames
    val windows = account?.windows == true
    val remoteLabel get() = if (windows) R.string.pc_name else R.string.peer_server
    val id = account?.account.orEmpty()
    val label = if (windows) id.takeLast(8) else id
    private val pages = mutableStateListOf<VpsPage<*>>(
        first ?: VpsPage(R.string.vps_manage, { inspectHost() }) { Overview(it) }
    )
    private var panel: WireHostPanel? = null
    private val seen get() = panel?.seen
    val availableTools get() = checkNotNull(panel).tools
    val isolatedAccount get() = seen?.isolated == true
    val page get() = pages.last()
    val root get() = pages.size == 1
    var result by mutableStateOf<(@Composable () -> Unit)?>(null)
        private set
    var prompt by mutableStateOf<VpsConfirmation?>(null)
    var issue by mutableIntStateOf(0)
        private set
    var busy by mutableStateOf(false)
        private set
    var failure by mutableStateOf<WireHostFailure?>(null)
        private set
    var recovery by mutableStateOf<WireHostRecovery?>(null)
        private set
    val ready get() = !busy && recovery != WireHostRecovery.Recheck && recovery != WireHostRecovery.CheckReceipt
    private var job: Job? = null

    private fun route(destination: WireDeviceRoute? = account) =
        (destination ?: WireDeviceRoute(account = "", windows = false)).copy(seen = seen)

    suspend fun call(method: HostMethod) = call(WireHostAction.Control(method))

    suspend fun call(input: WireHostAction) = dispatch(WireDeviceCommand.Host(route(), input))

    suspend fun computer(input: WirePcAction, destination: WireDeviceRoute? = account) =
        dispatch(WireDeviceCommand.Computer(route(destination), input))

    suspend fun peer(operation: WirePeerOperation) =
        dispatch(WireDeviceCommand.Collaborate(route(), operation))

    private suspend fun dispatch(input: WireDeviceCommand): JsonElement =
        devices.host(input, interactive).hostValue()

    suspend fun inspectHost() = WireHostPanel.read(call(HostMethod.Inspect)).also { panel = it }

    suspend fun intent(command: Command) = call(WireHostAction.Request(command))

    fun launch(action: suspend Vps.() -> Unit) {
        if (busy) return
        busy = true
        issue = 0
        failure = null
        job = scope.launch {
            try {
                action()
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                this@Vps.failure = (failure as? HomeFailure)?.host
                issue = connectionIssue(failure.bindingCode())
                recovery = this@Vps.failure?.recovery ?: WireHostRecovery.Recheck
            } finally { if (isActive) busy = false }
        }
    }

    private suspend fun read() {
        result = page.prepare(this)
        recovery = null
    }

    fun refresh() = launch {
        if (recovery == WireHostRecovery.CheckReceipt) {
            // Refresh the authenticated route first. The services page then
            // checks the original receipt, without replaying the edit.
            inspectHost()
        }
        if (recovery == WireHostRecovery.Recheck && !root) {
            // Redisplaying a draft cannot confirm a lost write.
            while (!root) pages.removeAt(pages.lastIndex)
            result = null
        }
        read()
    }

    fun <T> open(title: Int, load: suspend Vps.() -> T, fullScreen: Boolean = false, render: @Composable Vps.(T) -> Unit) {
        if (!ready) return
        pages.add(VpsPage(title, load, fullScreen, render))
        result = null
        refresh()
    }

    fun back(entry: VpsPage<*>, exit: () -> Unit) {
        job?.cancel()
        busy = false
        if (root || page === entry) return exit()
        backToParent()
    }

    fun backToParent() {
        if (busy || root) return
        pages.removeAt(pages.lastIndex)
        result = null
        refresh()
    }

    fun confirm(label: Int, why: Int, subject: String = this.label, action: () -> Unit) {
        if (ready) prompt = VpsConfirmation(label, why, subject, action)
    }

    fun change(up: Boolean = false, action: suspend Vps.() -> Unit) {
        if (!ready) return
        launch {
            action()
            if (up && !root) pages.removeAt(pages.lastIndex)
            result = null
            read()
        }
    }
}

internal fun Vps.connectionIssue(code: String?) = when {
    windows && code == "AUTH" -> R.string.pc_auth
    windows && code == "CHECK_EDIT" -> R.string.vps_unknown
    windows && code in setOf("unsupported", "unavailable") -> R.string.pc_runtime
    else -> vpsIssue(code)
}

internal fun vpsIssue(code: String?) = when (code) {
    "PC_OFFLINE" -> R.string.pc_offline
    "PC_IDENTITY" -> R.string.pc_identity
    "RELAYED" -> R.string.pc_relay_home
    "RELAY_PORT" -> R.string.pc_relay_port
    "RELAY_IN_USE" -> R.string.pc_relay_in_use
    "RELAY_DOWN" -> R.string.pc_relay_down
    "PC_QR" -> R.string.pc_rescan
    "PC_EXPIRED" -> R.string.pc_expired
    "WEB_EXPIRED" -> R.string.web_expired
    "WEB_SITE" -> R.string.web_invalid_site
    "WEB_WRONG_SITE" -> R.string.web_wrong_site
    "EXPIRED" -> R.string.peer_expired
    "MEMBER", "MEMBER_KEYS", "MEMBER_LIMIT" -> R.string.peer_key_problem
    "MEMBER_LOGIN_REQUIRED" -> R.string.peer_login_required
    "MEMBER_REVOKED" -> R.string.peer_revoked
    "RECEIPT" -> R.string.peer_receipt_issue
    "ROSTER" -> R.string.peer_roster_changed
    "ROOM_PENDING" -> R.string.remote_members_waiting
    "ROOM_MODEL" -> R.string.remote_members_model
    "SPACE_SAVED" -> R.string.remote_space_saved
    "PAIRED" -> R.string.peer_taken
    "CONFIG_CHANGED" -> R.string.peer_external_change
    "CHANGED", "stale", "missing", "PENDING_SWITCH" -> R.string.vps_changed
    "AUTH", "denied" -> R.string.vps_auth
    "INACTIVE", "UNCLEAN_EXIT", "ACTIVE", "BOOT" -> R.string.vps_inactive
    "SQLITE" -> R.string.vps_sqlite
    "IDENTITY", "FOREIGN_UNIT", "EXISTING_HOME" -> R.string.vps_identity
    "PACKAGE", "ARTIFACT_MISMATCH", "MANIFEST_PIN" -> R.string.vps_package
    "USER" -> R.string.vps_user
    "SERVICE_ACCOUNT" -> R.string.vps_service_account
    "HOST" -> R.string.vps_host_failed
    "LOCAL_GROUP_WRITE" -> R.string.vps_local_group_write
    "ACCOUNT_PATH", "DIR" -> R.string.vps_account_path
    "PRIVATE_DIR", "PRIVATE_FILE" -> R.string.vps_private_data
    "PLATFORM" -> R.string.vps_platform
    "LINGER", "LINGER_UNKNOWN" -> R.string.vps_linger
    "BUSY", "busy" -> R.string.vps_busy
    "UPLOAD" -> R.string.vps_upload
    "CHECK_EDIT" -> R.string.vps_check_edit
    "permission" -> R.string.vps_permission
    "content" -> R.string.remote_files_text
    "conflict" -> R.string.vps_conflict
    "budget" -> R.string.vps_large
    "invalid", "format" -> R.string.ext_invalid
    "unsupported", "unavailable", "EXEC", "MANAGER_REPLY" -> R.string.vps_runtime
    "connection", "login", "changed", "key" -> deviceMessage(code)
    else -> R.string.vps_unknown
}

@Composable
internal fun VpsScreen(devices: DeviceList, account: WireAccountRow, exit: () -> Unit) {
    val scope = rememberCoroutineScope()
    val ui = remember(account) { Vps(devices, WireDeviceRoute(account.id, account.pin, windows = false), scope) }
    VpsPages(ui, exit)
}

@Composable
internal fun VpsPages(ui: Vps, exit: () -> Unit) {
    val entry = remember(ui) { ui.page }
    val back = { ui.back(entry, exit) }
    BackHandler(onBack = back)
    LaunchedEffect(ui) { if (ui.root) ui.refresh() }
    if (ui.page.fullScreen && ui.result != null) {
        key(ui.page) { ui.result?.invoke() }
        return
    }
    if (ui.windows && ui.root && ui.recovery == WireHostRecovery.Reconnect) with(ui) { Reconnect() }
    SubPageScaffold(stringResource(ui.page.title), back, actions = {
        IconButton(enabled = !ui.busy, onClick = ui::refresh) {
            Icon(Icons.Rounded.Refresh, stringResource(R.string.remote_files_refresh))
        }
    }) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).imePadding()) {
            if (ui.id.isNotEmpty()) Text(if (ui.windows) stringResource(R.string.pc_title, ui.label) else ui.id, Modifier.padding(horizontal = DalappSpacing.Page),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            if (ui.issue != 0) {
                Column(Modifier.padding(horizontal = DalappSpacing.Page)) {
                    HostIssue(ui.issue, ui.failure)
                    if (ui.recovery == WireHostRecovery.Protect && ui.id.isNotEmpty() && !ui.windows && ui.root) {
                        with(ui) { Control(R.string.vps_protect, HostMethod.ProtectLocal, R.string.vps_protect_note) }
                    }
                    TextButton(onClick = ui::refresh) {
                        Text(stringResource(if (ui.recovery == WireHostRecovery.Recheck && !ui.root) R.string.vps_recheck_home else R.string.vps_recheck))
                    }
                }
            }
            key(ui.page) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(DalappSpacing.Page),
                    verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page)) {
                    ui.result?.invoke()
                }
            }
        }
    }
    ui.prompt?.let { ask ->
        AlertDialog(onDismissRequest = { ui.prompt = null },
            title = { Text(stringResource(ask.label)) },
            text = { DalappDialogBody { Text(ask.subject); Text(stringResource(ask.reason)) } },
            confirmButton = { TextButton(onClick = { ui.prompt = null; ask.action() }) {
                Text(stringResource(ask.label))
            } },
            dismissButton = { TextButton(onClick = { ui.prompt = null }) { Text(stringResource(android.R.string.cancel)) } })
    }
}

@Composable
internal fun Vps.Action(label: Int, enabled: Boolean = true, click: () -> Unit) {
    FilledTonalButton(onClick = click, enabled = ready && enabled) { Text(stringResource(label)) }
}

@Composable
internal fun Vps.Menu(label: Int, click: () -> Unit) {
    OutlinedButton(onClick = click, enabled = ready, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(label))
    }
}

@Composable
private fun Vps.Control(label: Int, method: HostMethod, reason: Int = 0) {
    Action(label) {
        val apply = { change { call(method) } }
        if (reason == 0) apply() else confirm(label, reason, action = apply)
    }
}

@Composable
private fun Vps.Overview(panel: WireHostPanel) {
    val state = panel.seen
    val actions = panel.controls
    val status = when (panel.phase) {
        WireHostPhase.Locked -> R.string.vps_locked
        WireHostPhase.Pending -> R.string.vps_pending
        WireHostPhase.Retained -> R.string.vps_retained
        WireHostPhase.New -> R.string.vps_new
        WireHostPhase.Failed -> R.string.vps_failed
        WireHostPhase.Running -> R.string.vps_running
        WireHostPhase.Stopped -> R.string.vps_stopped
    }
    SectionCard(stringResource(status), state.arch.orEmpty().uppercase()) {
        when (panel.phase) {
            WireHostPhase.Locked -> {
                val replace = state.linked == true
                Text(stringResource(if (replace) R.string.vps_transfer_info else R.string.vps_authorize_info))
                Control(if (replace) R.string.vps_transfer else R.string.vps_authorize, HostMethod.Authorize,
                    if (replace) R.string.vps_transfer_info else R.string.vps_authorize_info)
            }
            WireHostPhase.Pending -> {
                Text(stringResource(R.string.vps_pending_info))
                Control(R.string.vps_continue, HostMethod.Resume, R.string.vps_switch_info)
                if (HostMethod.Rollback in actions) Control(R.string.vps_rollback, HostMethod.Rollback, R.string.vps_rollback_info)
            }
            WireHostPhase.Retained, WireHostPhase.New -> {
                Text(stringResource(R.string.vps_install_info))
                val setup = when {
                    state.protect == true -> R.string.vps_install_protect
                    state.isolated == true -> R.string.vps_install_isolate
                    else -> 0
                }
                val detail = if (setup == 0) "" else stringResource(setup)
                if (detail.isNotEmpty()) Text(detail)
                if (HostMethod.Install in actions) {
                    val subject = listOf(id, detail).filter { it.isNotBlank() }.joinToString("\n")
                    Action(R.string.vps_install) {
                        confirm(R.string.vps_install, R.string.vps_install_info, subject) {
                            change { call(HostMethod.Install) }
                        }
                    }
                }
                else Text(stringResource(R.string.vps_package))
            }
            else -> {
                Text(stringResource(if (state.enabled == true) R.string.vps_auto_on else R.string.vps_auto_off))
                if (state.linger == false) Text(stringResource(R.string.vps_linger))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (HostMethod.Stop in actions) Control(R.string.vps_stop, HostMethod.Stop, R.string.vps_stop_info)
                    if (HostMethod.Start in actions) Control(R.string.vps_start, HostMethod.Start)
                    Control(R.string.vps_restart, HostMethod.Restart, R.string.vps_restart_info)
                    if (HostMethod.Disable in actions) Control(R.string.vps_disable, HostMethod.Disable)
                    if (HostMethod.Enable in actions) Control(R.string.vps_enable, HostMethod.Enable)
                }
            }
        }
    }
    if (HostMethod.Revoke !in actions) return
    if (panel.phase == WireHostPhase.Running) {
        PreferenceBlock {
            Menu(R.string.vps_assistants) { assistants() }
            Menu(R.string.peer_title) { collaborate() }
            Menu(R.string.web_access) { webAccess() }
            Menu(R.string.vps_providers) { providers() }
            Menu(R.string.vps_skills) { skills() }
            Menu(R.string.vps_tasks) { tasks() }
        }
    }
    if (HostMethod.Logs in actions) Menu(R.string.vps_logs) { logs() }
    SectionCard(stringResource(R.string.vps_management)) {
        if (HostMethod.Uninstall in actions) {
            when {
                !panel.bundled -> Text(stringResource(R.string.vps_package))
                HostMethod.Upgrade in actions -> Control(R.string.vps_upgrade, HostMethod.Upgrade, R.string.vps_switch_info)
                else -> Text(stringResource(R.string.vps_current))
            }
        }
        Control(R.string.vps_revoke, HostMethod.Revoke, R.string.vps_revoke_info)
        if (HostMethod.Uninstall in actions) Control(R.string.vps_uninstall, HostMethod.Uninstall, R.string.vps_uninstall_info)
    }
}
