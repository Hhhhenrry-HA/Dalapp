package com.henry.dalapp.feature.environment

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.env.DalappHostBlocker
import com.henry.dalapp.env.DalappHostNotReady
import com.henry.dalapp.env.DalappHostOperationUnconfirmed
import com.henry.dalapp.env.LanIdentityChanged
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.env.SshHostChanged
import com.henry.dalapp.host.HostServiceKind
import com.henry.dalapp.host.ServiceGrant
import com.henry.dalapp.host.providerDigest
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostExtension
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.storage.HostServiceAvailability
import com.henry.dalapp.storage.HostServiceSyncFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class HostChange(val title: Int, val body: Int, val confirm: Int, val progress: Int, val failure: Int) {
    UPGRADE(R.string.host_upgrade, R.string.host_upgrade_scope, R.string.host_upgrade,
        R.string.host_upgrading, R.string.host_upgrade_failed),
    UNINSTALL(R.string.host_uninstall, R.string.host_uninstall_scope, R.string.host_uninstall,
        R.string.host_uninstalling, R.string.host_uninstall_failed),
    SHARE_MEMORY(R.string.host_memory_allow, R.string.host_memory_allow_body, R.string.host_share,
        R.string.host_syncing, R.string.host_sync_failed),
    REMOVE_MEMORY(R.string.host_memory_revoke, R.string.host_memory_revoke_body, R.string.host_remove,
        R.string.host_syncing, R.string.host_sync_failed),
    SHARE_USER(R.string.host_user_share, R.string.host_user_share_scope, R.string.host_share,
        R.string.host_syncing, R.string.host_sync_failed),
    REMOVE_USER(R.string.host_user_remove, R.string.host_user_remove_scope, R.string.host_remove,
        R.string.host_syncing, R.string.host_sync_failed),
}

private enum class HostExtensionGroup(val kind: String, val title: Int, val shareBody: Int, val removeBody: Int) {
    SKILL("skill", R.string.host_skills, R.string.host_skill_share_scope, R.string.host_skill_remove_scope),
    MCP("mcp", R.string.host_mcp, R.string.host_mcp_share_scope, R.string.host_mcp_remove_scope),
}

private val HostServiceKind.label: Int
    get() = when (this) {
        HostServiceKind.SPEECH -> R.string.host_service_speech
        HostServiceKind.IMAGE -> R.string.host_service_image
        HostServiceKind.SEARCH -> R.string.host_service_search
        HostServiceKind.WEB -> R.string.host_service_web
    }

private data class HostServiceChange(val kind: HostServiceKind, val allow: Boolean)

private data class HostExtensionChange(val extension: HostExtension, val group: HostExtensionGroup, val allow: Boolean)

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun HostManagementDialog(
    fleet: HostFleet,
    device: HostDevice,
    profiles: List<ProviderProfile>,
    onDismiss: () -> Unit,
    onCreateHosted: (String) -> Unit,
    onOpenProviders: () -> Unit,
    sshConfig: SshEnvironmentConfig? = null,
    mustInspect: Boolean = false,
    onRequireInspection: () -> Unit = {},
    onRepair: (() -> Unit)? = null,
    /** This phone's own assistants, by ID, for project grants. */
    phoneAssistants: Map<String, String> = emptyMap(),
) {
    val id = device.sshId
    val name = sshConfig?.name ?: device.name
    val scope = rememberCoroutineScope()
    val extensions by fleet.extensions.collectAsStateWithLifecycle()
    val serviceAvailability by fleet.serviceAvailability.collectAsStateWithLifecycle()
    var serviceChange by remember { mutableStateOf<HostServiceChange?>(null) }
    var change by remember { mutableStateOf<HostChange?>(null) }
    var extensionChange by remember(id, device.serverId) { mutableStateOf<HostExtensionChange?>(null) }
    var busy by remember { mutableStateOf<Int?>(null) }
    var notice by remember { mutableStateOf<Pair<Int, Boolean>?>(null) }
    var showClients by remember(id, device.serverId) { mutableStateOf(false) }
    var showProjects by remember(id, device.serverId) { mutableStateOf(false) }
    var showRelay by remember(id, device.serverId) { mutableStateOf(false) }
    var showLinks by remember(id, device.serverId) { mutableStateOf(false) }
    val profilesById = profiles.associateBy { it.id }
    val userShare = device.user
    val hasGrants = userShare.needsRemovalBeforeUninstall() || device.memory.needsRemovalBeforeUninstall() ||
        device.grants.values.any { it.needsRemovalBeforeUninstall() } ||
        device.extensions.values.any { it.needsRemovalBeforeUninstall() } ||
        device.services.values.any { it.needsRemovalBeforeUninstall() }
    // Uninstalling a relay server would strand the computer's key line on it; the relay is changed from that computer.
    val relaying = fleet.devices.collectAsStateWithLifecycle().value.values.any { it.relayVpsId == id }
    val canCreate = device.paired && device.online && device.models(profiles).isNotEmpty()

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
                notice = R.string.devices_qr_identity to true
            } catch (e: HostFailure) {
                notice = (if (device.isLan && e.code == "AUTH") R.string.devices_qr_identity else failure) to true
                if (progress == R.string.host_upgrading || progress == R.string.host_uninstalling) onRequireInspection()
            } catch (_: SshHostChanged) {
                onRequireInspection()
                notice = R.string.host_fingerprint_changed to true
            } catch (e: DalappHostNotReady) {
                onRequireInspection()
                notice = when {
                    DalappHostBlocker.DEPLOYMENT_PENDING in e.inspection.blockers -> R.string.host_block_deployment
                    DalappHostBlocker.UNSUPPORTED_DATA in e.inspection.blockers -> R.string.host_block_data
                    else -> R.string.host_upgrade_blocked
                } to true
            } catch (_: DalappHostOperationUnconfirmed) {
                onRequireInspection()
                notice = R.string.host_operation_unconfirmed to true
            } catch (_: Exception) {
                if (progress == R.string.host_upgrading || progress == R.string.host_uninstalling) onRequireInspection()
                notice = failure to true
            } finally {
                busy = null
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (busy == null) onDismiss() },
        title = { Text(stringResource(R.string.host_manage)) },
        text = {
            val subtitle = if (sshConfig != null) {
                stringResource(R.string.host_account, sshConfig.username, sshConfig.host, sshConfig.port)
            } else device.lanAddress
            HostDialogContent(name, subtitle) {
                Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    busy?.let { HostProgress(it) }
                    notice?.let { (label, error) -> HostMessage(label, error = error) }
                    if (notice == null || device.paired) {
                        HostMessage(when {
                            !device.paired -> R.string.host_uninstalled
                            device.isLan && device.outdated -> R.string.devices_pc_version
                            device.online && device.relayed -> R.string.host_connected_relayed
                            device.online -> R.string.host_connected
                            else -> R.string.host_not_connected
                        })
                    }
                }
                if (device.paired) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HostDialogButton(R.string.host_check_connection, {
                            run(R.string.host_checking, R.string.host_check_failed) {
                                fleet.refresh(id)
                                // A successful check reconciles connectivity, not an uncertain install outcome.
                            }
                        }, enabled = busy == null)
                        HostDialogButton(R.string.host_clients, { showClients = true }, enabled = busy == null && !mustInspect)
                        HostDialogButton(R.string.host_projects, { showProjects = true },
                            enabled = busy == null && !mustInspect && device.online && !device.outdated)
                        if (device.isLan) HostDialogButton(R.string.host_relay, { showRelay = true }, enabled = busy == null)
                        HostDialogButton(R.string.host_links, { showLinks = true },
                            enabled = busy == null && !mustInspect && device.online && !device.outdated)
                        if (!device.isLan && sshConfig != null) {
                            onRepair?.let { HostDialogButton(R.string.host_repair, it, enabled = busy == null) }
                            HostDialogButton(R.string.host_upgrade, { change = HostChange.UPGRADE }, enabled = busy == null && !mustInspect)
                            HostDialogButton(R.string.host_uninstall, { change = HostChange.UNINSTALL },
                                enabled = busy == null && !hasGrants && !relaying && !mustInspect, danger = true)
                        }
                    }
                    if (!device.isLan && mustInspect) HostMessage(R.string.host_manage_recheck_scope)
                    if (!device.isLan && hasGrants) HostMessage(R.string.host_uninstall_requires_removal)
                    if (!device.isLan && relaying) HostMessage(R.string.host_uninstall_relay_in_use)
                    HostGrantToggle(stringResource(R.string.host_user_title), userShare, device.online, busy == null) { allow ->
                        change = if (allow) HostChange.SHARE_USER else HostChange.REMOVE_USER
                    }
                    HostGrantToggle(stringResource(R.string.host_memory_title), device.memory, device.online, busy == null,
                        errorLabel = R.string.host_memory_failed.takeIf { device.memorySyncFailed }) { allow ->
                        change = if (allow) HostChange.SHARE_MEMORY else HostChange.REMOVE_MEMORY
                    }
                    Text(stringResource(R.string.host_services), style = MaterialTheme.typography.titleSmall)
                    val unnamedRemoved = device.grants.count { (id, grant) -> id !in profilesById && !grant.shared && !grant.pending }
                    val unnamedPending = device.grants.count { (id, grant) -> id !in profilesById && !grant.shared && grant.pending }
                    val missingSource = device.grants.count { (id, grant) -> id !in profilesById && grant.shared }
                    device.grants.forEach { (id, grant) ->
                        val profile = profilesById[id] ?: return@forEach
                        val state = hostGrantState(grant, device.online, id in device.unsupported,
                            stale = grant.shared && grant.digest != providerDigest(profile),
                            upgradeLabel = if (device.isLan) R.string.devices_pc_version else R.string.host_needs_upgrade)
                        Text(stringResource(R.string.host_service_status,
                            profile.effectiveName(), stringResource(state)))
                    }
                    if (missingSource > 0) HostMessage(R.string.host_items_unverified, missingSource)
                    if (unnamedPending > 0) HostMessage(R.string.host_deleted_items_pending, unnamedPending)
                    if (unnamedRemoved > 0) HostMessage(R.string.host_deleted_items_removed, unnamedRemoved)
                    if (device.grants.any { it.value.pending && !it.value.shared } || missingSource > 0) {
                        HostMessage(R.string.host_revoke_credential)
                    }
                    HostDialogButton(R.string.host_open_providers, onOpenProviders, enabled = busy == null)
                    Text(stringResource(R.string.host_tool_services), style = MaterialTheme.typography.titleSmall)
                    HostServiceKind.entries.forEach { kind ->
                        val grant = device.services[kind]
                        val availability = serviceAvailability[kind]
                        val available = availability == HostServiceAvailability.AVAILABLE
                        HostGrantToggle(stringResource(kind.label), grant, device.online,
                            enabled = busy == null && (available || grant?.shared == true),
                            errorLabel = device.serviceFailures[kind]?.label(grant?.shared == true),
                            hint = availability?.hint(grant?.shared == true)) { allow ->
                            serviceChange = HostServiceChange(kind, allow)
                        }
                    }
                    HostExtensionGrants(extensions, device, enabled = busy == null, onChange = { extensionChange = it })
                }
            }
        },
        confirmButton = {
            if (canCreate) HostDialogButton(R.string.host_create, { onCreateHosted(id) }, enabled = busy == null)
        },
        dismissButton = { HostDialogButton(R.string.host_close, onDismiss, enabled = busy == null) },
        properties = hostDialogProperties(busy != null),
    )

    if (showClients && device.paired) ClientDirectoryDialog(fleet, device) { showClients = false }
    if (showProjects && device.paired) HostProjectsDialog(fleet, device, phoneAssistants) { showProjects = false }
    if (showRelay && device.paired && device.isLan) HostRelayDialog(fleet, device) { showRelay = false }
    if (showLinks && device.paired) HostFamilyLinksDialog(fleet, device) { showLinks = false }

    change?.let { request ->
        AlertDialog(
            onDismissRequest = { change = null },
            title = { Text(stringResource(request.title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HostMessage(request.body, name)
                    if (request == HostChange.UNINSTALL) {
                        device.assistants.forEach { assistant ->
                            val active = assistant.active
                            if (active == null) HostMessage(R.string.host_affected_assistant, assistant.name)
                            else HostMessage(R.string.host_affected_running_assistant, assistant.name)
                        }
                        if (!device.online) HostMessage(R.string.host_roster_may_be_stale)
                    }
                }
            },
            confirmButton = {
                HostDialogButton(request.confirm, {
                    change = null
                    run(request.progress, request.failure) {
                        val latest = fleet.devices.value[id] ?: error("Host not found")
                        check(latest.paired)
                        when (request) {
                            HostChange.UPGRADE -> {
                                check(!latest.isLan)
                                fleet.upgrade(id)
                                notice = R.string.host_upgraded to false
                            }
                            HostChange.UNINSTALL -> {
                                check(!latest.isLan)
                                fleet.uninstall(id)
                                notice = R.string.host_uninstalled to false
                            }
                            HostChange.SHARE_MEMORY -> fleet.shareMemory(id, true)
                            HostChange.REMOVE_MEMORY -> fleet.shareMemory(id, false)
                            HostChange.SHARE_USER -> fleet.shareUser(id, true)
                            HostChange.REMOVE_USER -> fleet.shareUser(id, false)
                        }
                    }
                }, danger = request in setOf(HostChange.UNINSTALL, HostChange.REMOVE_USER, HostChange.REMOVE_MEMORY))
            },
            dismissButton = { HostDialogButton(R.string.host_cancel, { change = null }) },
        )
    }
    serviceChange?.let { request ->
        val availability = serviceAvailability[request.kind]
        val available = availability == HostServiceAvailability.AVAILABLE
        AlertDialog(
            onDismissRequest = { serviceChange = null },
            title = { Text(stringResource(request.kind.label)) },
            text = {
                val body = when {
                    !request.allow -> R.string.host_tool_service_remove_scope
                    request.kind == HostServiceKind.WEB -> R.string.host_tool_service_web_scope
                    else -> R.string.host_tool_service_share_scope
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HostMessage(body, name)
                    if (request.allow) availability?.hint(shared = false)?.let { HostMessage(it, error = true) }
                }
            },
            confirmButton = {
                HostDialogButton(if (request.allow) R.string.host_share else R.string.host_remove, {
                    serviceChange = null
                    run(R.string.host_syncing, R.string.host_sync_failed) {
                        fleet.shareService(id, request.kind, request.allow)
                    }
                }, enabled = device.paired && (!request.allow || available), danger = !request.allow)
            },
            dismissButton = { HostDialogButton(R.string.host_cancel, { serviceChange = null }) },
        )
    }
    extensionChange?.let { request ->
        val available = extensions.any { it == request.extension }
        AlertDialog(
            onDismissRequest = { extensionChange = null },
            title = { Text(stringResource(if (request.allow) R.string.host_extension_share else R.string.host_extension_remove)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(request.extension.name, style = MaterialTheme.typography.titleMedium)
                    if (request.allow && !available) HostMessage(R.string.host_extension_source_changed, error = true)
                    else HostMessage(if (request.allow) request.group.shareBody else request.group.removeBody, name)
                }
            },
            confirmButton = {
                HostDialogButton(if (request.allow) R.string.host_share else R.string.host_remove, {
                    extensionChange = null
                    run(R.string.host_syncing, R.string.host_sync_failed) {
                        check(fleet.devices.value[id]?.paired == true)
                        if (request.allow) check(request.extension in fleet.extensions.value)
                        fleet.shareExtension(id, request.extension.key, request.allow,
                            expectedServerId = device.serverId, expectedDigest = request.extension.skillDigest.takeIf { request.allow })
                    }
                }, enabled = device.paired && (!request.allow || available), danger = !request.allow)
            },
            dismissButton = { HostDialogButton(R.string.host_cancel, { extensionChange = null }) },
        )
    }
}

@Composable
private fun HostExtensionGrants(
    extensions: List<HostExtension>,
    device: HostDevice,
    enabled: Boolean,
    onChange: (HostExtensionChange) -> Unit,
) {
    val visibleKeys = mutableSetOf<String>()
    var pendingMcpRemoval = false
    HostExtensionGroup.entries.forEach { group ->
        val entries = extensions.filter { it.kind == group.kind }
        if (entries.isNotEmpty()) {
            Text(stringResource(group.title), style = MaterialTheme.typography.titleSmall)
            entries.forEach { extension ->
                visibleKeys += extension.key
                val grant = device.extensions[extension.key]
                if (group == HostExtensionGroup.MCP && grant?.let { !it.shared && it.pending } == true) {
                    pendingMcpRemoval = true
                }
                HostGrantToggle(extension.name, grant, device.online, enabled) { allow ->
                    onChange(HostExtensionChange(extension, group, allow))
                }
            }
        }
    }
    val unlisted = device.extensions.filterKeys { it !in visibleKeys }
    if (unlisted.isNotEmpty()) {
        Text(stringResource(R.string.host_unlisted_extensions), style = MaterialTheme.typography.titleSmall)
        var missing = 0
        for ((key, grant) in unlisted) {
            val id = com.henry.dalapp.storage.hostSkillId(key)
            if (id == null && (grant.shared || grant.pending)) pendingMcpRemoval = true
            if (!grant.shared) continue
            if (id == null) {
                missing++
                continue
            }
            // A paired server may have no assistants, so its chat skill page need not exist.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(id, Modifier.weight(1f))
                HostDialogButton(R.string.host_revoke_missing_skill, {
                    val group = HostExtensionGroup.SKILL
                    onChange(HostExtensionChange(HostExtension(key, id, group.kind), group, allow = false))
                }, enabled = enabled)
            }
        }
        val removing = unlisted.values.count { !it.shared && it.pending }
        val removed = unlisted.values.count { !it.shared && !it.pending }
        if (missing > 0) HostMessage(R.string.host_extensions_unverified, missing)
        if (removing > 0) HostMessage(R.string.host_extensions_pending, removing)
        if (removed > 0) HostMessage(R.string.host_extensions_removed, removed)
    }
    if (pendingMcpRemoval) HostMessage(R.string.host_mcp_revoke_credential)
}

@Composable
private fun HostGrantToggle(
    name: String,
    grant: ServiceGrant?,
    online: Boolean,
    enabled: Boolean,
    errorLabel: Int? = null,
    hint: Int? = null,
    onChange: (Boolean) -> Unit,
) {
    val shared = grant?.shared == true
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
            value = shared, enabled = enabled, role = Role.Switch, onValueChange = onChange,
        ).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name)
            if (errorLabel != null) HostMessage(errorLabel, error = true)
            else HostMessage(hostGrantState(grant, online))
            hint?.let { HostMessage(it) }
        }
        Switch(checked = shared, onCheckedChange = null, enabled = enabled)
    }
}

private fun HostServiceAvailability.hint(shared: Boolean): Int? = when (this) {
    HostServiceAvailability.AVAILABLE -> null
    HostServiceAvailability.UNCONFIGURED -> R.string.host_tool_service_unavailable
    HostServiceAvailability.UNREADABLE -> if (shared) R.string.host_tool_service_unreadable_shared
        else R.string.host_tool_service_unreadable
}

private fun HostServiceSyncFailure.label(shared: Boolean): Int = if (!shared) R.string.host_tool_service_revoke_failed
    else when (this) {
        HostServiceSyncFailure.INVALID_CONFIGURATION -> R.string.host_tool_service_rejected
        HostServiceSyncFailure.UNSUPPORTED -> R.string.host_tool_service_unsupported
        HostServiceSyncFailure.STALE -> R.string.host_tool_service_stale
    }

private fun ServiceGrant?.needsRemovalBeforeUninstall() = this != null && (shared || pending)

private fun hostGrantState(grant: ServiceGrant?, online: Boolean, unsupported: Boolean = false, stale: Boolean = false,
    upgradeLabel: Int = R.string.host_needs_upgrade): Int = when {
    grant == null -> R.string.host_not_shared
    !grant.shared && grant.pending -> R.string.host_removal_pending
    !grant.shared -> R.string.host_removed
    unsupported && online && !stale -> upgradeLabel
    (grant.pending || stale) && !online -> R.string.host_sync_pending_offline
    grant.pending || stale -> R.string.host_sync_pending
    else -> R.string.host_synced
}
