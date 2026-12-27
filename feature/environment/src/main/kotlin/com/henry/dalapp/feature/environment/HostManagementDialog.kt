package com.henry.dalapp.feature.environment

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.env.DalappHostBlocker
import com.henry.dalapp.env.DalappHostNotReady
import com.henry.dalapp.env.DalappHostOperationUnconfirmed
import com.henry.dalapp.env.LanIdentityChanged
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.env.SshHostChanged
import com.henry.dalapp.host.HostServiceKind
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.storage.HostRemoval
import com.henry.dalapp.storage.HostServiceSyncFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class HostChange(val title: Int, val body: Int, val confirm: Int, val progress: Int, val failure: Int) {
    UNIFY(R.string.host_unify, R.string.host_unify_scope, R.string.host_unify_confirm,
        R.string.host_syncing, R.string.host_sync_failed),
    UPGRADE(R.string.host_upgrade, R.string.host_upgrade_scope, R.string.host_upgrade,
        R.string.host_upgrading, R.string.host_upgrade_failed),
    UNINSTALL(R.string.host_uninstall, R.string.host_uninstall_scope, R.string.host_uninstall,
        R.string.host_uninstalling, R.string.host_uninstall_failed),
    UNPAIR(R.string.host_unpair, R.string.host_unpair_scope, R.string.host_unpair,
        R.string.host_unpairing, R.string.host_unpair_failed),
    FORGET(R.string.host_confirm_pc_reset, R.string.host_confirm_pc_reset_scope, R.string.host_remove_local,
        R.string.host_unpairing, R.string.host_unpair_failed),
}

internal fun HostDevice.statusLabel(): Int = when {
    !paired -> if (isLan) R.string.devices_qr_receipt else R.string.host_uninstalled
    removal == HostRemoval.UNPAIR_REQUESTED -> R.string.host_unpair_uncertain
    needsUpgrade -> if (isLan) R.string.devices_pc_version else R.string.host_needs_upgrade
    removal != null -> R.string.host_removing
    !unified -> R.string.host_unify_needed
    !online -> R.string.host_not_connected
    syncFailed || memorySyncFailed -> R.string.host_sync_failed
    pendingConfig || user == null || !rosterConfirmed -> R.string.host_syncing
    relayed -> R.string.host_connected_relayed
    else -> R.string.host_connected
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun HostManagementDialog(
    fleet: HostFleet,
    device: HostDevice,
    onDismiss: () -> Unit,
    onCreateHosted: (String) -> Unit,
    onOpenProviders: () -> Unit,
    sshConfig: SshEnvironmentConfig? = null,
    mustInspect: Boolean = false,
    onRequireInspection: () -> Unit = {},
    onRepair: (() -> Unit)? = null,
    phoneAssistants: Map<String, String> = emptyMap(),
) {
    val id = device.sshId
    val name = sshConfig?.name ?: device.name
    val scope = rememberCoroutineScope()
    var change by remember(id, device.serverId) { mutableStateOf<HostChange?>(null) }
    var busy by remember { mutableStateOf<Int?>(null) }
    var notice by remember { mutableStateOf<Int?>(null) }
    var showClients by remember(id, device.serverId) { mutableStateOf(false) }
    var showProjects by remember(id, device.serverId) { mutableStateOf(false) }
    var showRelay by remember(id, device.serverId) { mutableStateOf(false) }
    var showLinks by remember(id, device.serverId) { mutableStateOf(false) }
    val relaying = fleet.devices.collectAsStateWithLifecycle().value.values.any { it.relayVpsId == id }
    val active = device.paired && device.removal == null
    val available = busy == null && !mustInspect

    fun run(progress: Int, failure: Int, action: suspend () -> Unit) {
        if (busy != null) return
        notice = null
        busy = progress
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: LanIdentityChanged) {
                notice = R.string.devices_qr_identity
            } catch (e: HostFailure) {
                notice = when {
                    e.code == "RELAYED" -> R.string.host_relay_in_use
                    e.code == "BUSY" -> R.string.host_busy
                    e.code == "CLEANUP_PENDING" -> R.string.host_cleanup_pending
                    device.isLan && e.code == "AUTH" -> R.string.devices_qr_identity
                    else -> failure
                }
            } catch (_: SshHostChanged) {
                onRequireInspection()
                notice = R.string.host_fingerprint_changed
            } catch (e: DalappHostNotReady) {
                onRequireInspection()
                notice = when {
                    DalappHostBlocker.DEPLOYMENT_PENDING in e.inspection.blockers -> R.string.host_block_deployment
                    DalappHostBlocker.UNSUPPORTED_DATA in e.inspection.blockers -> R.string.host_block_data
                    else -> R.string.host_upgrade_blocked
                }
            } catch (_: DalappHostOperationUnconfirmed) {
                onRequireInspection()
                notice = R.string.host_operation_unconfirmed
            } catch (_: Exception) {
                if (progress == R.string.host_upgrading) onRequireInspection()
                notice = failure
            } finally {
                busy = null
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (busy == null) onDismiss() },
        title = { Text(stringResource(R.string.host_manage)) },
        text = {
            HostDialogContent(name, null) {
                Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HostMessage(busy ?: device.statusLabel())
                    notice?.takeUnless { it == device.statusLabel() }?.let { HostMessage(it, error = true) }
                    if (device.paired && busy == null) HostSyncIssues(fleet, device)
                }
                if (device.paired) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (active && !device.unified) {
                            HostDialogButton(R.string.host_unify, { change = HostChange.UNIFY }, enabled = available)
                        }
                        HostDialogButton(R.string.host_check_connection, {
                            run(R.string.host_checking, R.string.host_check_failed) { fleet.refresh(id) }
                        }, enabled = busy == null)
                        if (active) {
                            HostDialogButton(R.string.host_open_providers, onOpenProviders, enabled = busy == null)
                            HostDialogButton(R.string.host_projects, { showProjects = true }, enabled = available && device.hasCurrentRoster)
                            if (device.isLan) HostDialogButton(R.string.host_relay, { showRelay = true }, enabled = available)
                            HostDialogButton(R.string.host_clients, { showClients = true }, enabled = available)
                            HostDialogButton(R.string.host_links, { showLinks = true }, enabled = available && device.hasCurrentRoster)
                        }
                        if (device.isLan) {
                            HostDialogButton(R.string.host_unpair, { change = HostChange.UNPAIR }, enabled = available, danger = true)
                            if (device.removal == HostRemoval.UNPAIR_REQUESTED) {
                                HostDialogButton(R.string.host_confirm_pc_reset, { change = HostChange.FORGET }, enabled = available)
                            }
                        } else if (sshConfig != null) {
                            onRepair?.let { HostDialogButton(R.string.host_repair, it, enabled = busy == null) }
                            HostDialogButton(R.string.host_upgrade, { change = HostChange.UPGRADE }, enabled = available)
                            HostDialogButton(R.string.host_uninstall, { change = HostChange.UNINSTALL },
                                enabled = available && !relaying, danger = true)
                        }
                    }
                    if (!device.isLan && mustInspect) HostMessage(R.string.host_manage_recheck_scope)
                    if (!device.isLan && relaying) HostMessage(R.string.host_uninstall_relay_in_use)
                }
            }
        },
        confirmButton = {
            if (active && device.hasCurrentRoster) HostDialogButton(R.string.host_create, { onCreateHosted(id) }, enabled = available)
        },
        dismissButton = { HostDialogButton(R.string.host_close, onDismiss, enabled = busy == null) },
        properties = hostDialogProperties(busy != null),
    )

    if (showClients && active) ClientDirectoryDialog(fleet, device) { showClients = false }
    if (showProjects && active) HostProjectsDialog(fleet, device, phoneAssistants) { showProjects = false }
    if (showRelay && active && device.isLan) HostRelayDialog(fleet, device) { showRelay = false }
    if (showLinks && active) HostFamilyLinksDialog(fleet, device) { showLinks = false }

    change?.let { request ->
        val removing = request == HostChange.UNINSTALL || request == HostChange.UNPAIR
        AlertDialog(
            onDismissRequest = { change = null },
            title = { Text(stringResource(request.title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HostMessage(request.body, name)
                    if (request == HostChange.UNIFY) HostMessage(R.string.host_unified_scope)
                    if (removing) {
                        HostMessage(R.string.host_cleanup_scope)
                        device.assistants.forEach { assistant ->
                            HostMessage(if (assistant.active == null) R.string.host_affected_assistant
                                else R.string.host_affected_running_assistant, assistant.name)
                        }
                        if (!device.hasCurrentRoster) HostMessage(R.string.host_roster_may_be_stale)
                    }
                }
            },
            confirmButton = {
                HostDialogButton(request.confirm, {
                    change = null
                    run(request.progress, request.failure) {
                        val latest = fleet.devices.value.getValue(id)
                        check(latest.paired && latest.serverId == device.serverId)
                        when (request) {
                            HostChange.UNIFY -> fleet.confirmUnified(id, device.serverId)
                            HostChange.UPGRADE -> fleet.upgrade(id)
                            HostChange.UNINSTALL -> fleet.uninstall(device)
                            HostChange.UNPAIR -> { fleet.unpair(device); onDismiss() }
                            HostChange.FORGET -> { fleet.confirmUnpairedOnComputer(device); onDismiss() }
                        }
                    }
                }, danger = removing || request == HostChange.FORGET)
            },
            dismissButton = { HostDialogButton(R.string.host_cancel, { change = null }) },
        )
    }
}

@Composable
private fun HostSyncIssues(fleet: HostFleet, device: HostDevice) {
    val unreadable by fleet.unreadableServices.collectAsStateWithLifecycle()
    if (device.memorySyncFailed) HostMessage(R.string.host_memory_failed, error = true)
    if (device.removal == null && unreadable.any { device.unified || device.services[it]?.shared == true }) {
        HostMessage(R.string.host_tool_service_unreadable, error = true)
    }
    device.serviceFailures.forEach { (kind, failure) ->
        val label = when (kind) {
            HostServiceKind.SPEECH -> R.string.host_service_speech
            HostServiceKind.IMAGE -> R.string.host_service_image
            HostServiceKind.SEARCH -> R.string.host_service_search
            HostServiceKind.WEB -> R.string.host_service_web
        }
        val issue = if (device.services[kind]?.shared != true) R.string.host_tool_service_revoke_failed else when (failure) {
            HostServiceSyncFailure.INVALID_CONFIGURATION -> R.string.host_tool_service_rejected
            HostServiceSyncFailure.UNSUPPORTED -> R.string.host_tool_service_unsupported
            HostServiceSyncFailure.STALE -> R.string.host_tool_service_stale
        }
        HostMessage(R.string.host_service_status, stringResource(label), stringResource(issue), error = true)
    }
    if (device.grants.values.any { !it.shared && it.pending } ||
        device.extensions.any { (key, grant) -> key.startsWith("mcp:") && !grant.shared && grant.pending }) {
        HostMessage(R.string.host_revoke_credential)
    }
}
