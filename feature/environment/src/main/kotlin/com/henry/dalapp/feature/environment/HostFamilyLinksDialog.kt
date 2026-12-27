package com.henry.dalapp.feature.environment

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.env.SshHostChanged
import com.henry.dalapp.host.FamilyLink
import com.henry.dalapp.host.FamilyLinkRoute
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.HostFleet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Let assistants on this home hand tasks to chosen assistants on another home the owner paired. */
@Composable
internal fun HostFamilyLinksDialog(fleet: HostFleet, device: HostDevice, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val devices by fleet.devices.collectAsStateWithLifecycle()
    val servers by fleet.servers.collectAsStateWithLifecycle()
    val names = servers.associate { it.id to it.name }
    fun label(host: HostDevice) = names[host.sshId] ?: host.name
    var links by remember(device.serverId) { mutableStateOf<List<FamilyLink>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<Pair<Int, Boolean>?>(null) }
    var adding by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<FamilyLink?>(null) }
    var unreachable by remember { mutableStateOf<FamilyLink?>(null) }

    fun run(failure: Int, success: Int? = null, onFailure: () -> Unit = {}, action: suspend () -> List<FamilyLink>) {
        if (busy) return
        busy = true
        notice = null
        scope.launch {
            try {
                links = action()
                notice = success?.let { it to false }
            } catch (e: CancellationException) { throw e }
            catch (_: SshHostChanged) { notice = R.string.host_fingerprint_changed to true }
            catch (e: HostFailure) {
                notice = (if (e.code == "NO_ROUTE") R.string.host_links_no_route else failure) to true
                onFailure()
            } catch (_: Exception) {
                notice = failure to true
                onFailure()
            } finally { busy = false }
        }
    }
    LaunchedEffect(device.serverId) { run(R.string.host_links_failed) { fleet.familyLinks(device) } }

    if (adding) {
        AddFamilyLink(fleet, device, devices.values.filter { it.paired && it.removal == null && it.serverId != device.serverId }, ::label,
            busy = busy, notice = notice, onCancel = { adding = false; notice = null }) { target, chosen ->
            run(R.string.host_links_failed, R.string.host_links_added) {
                fleet.createFamilyLink(device, target, linkName(label(device)), linkName(label(target)), chosen).also { adding = false }
            }
        }
        return
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.host_links)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HostMessage(R.string.host_links_scope)
                if (busy) HostProgress(R.string.host_links_working)
                notice?.let { (text, error) -> HostMessage(text, error = error) }
                if (links?.isEmpty() == true) HostMessage(R.string.host_links_empty)
                links?.forEach { link ->
                    HorizontalDivider()
                    val target = devices.values.firstOrNull { it.paired && it.serverId == link.route.serverId }
                    Text(target?.let(::label) ?: stringResource(R.string.host_links_unknown_host), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(link.route.kindLabel), style = MaterialTheme.typography.bodySmall)
                    HostDialogButton(R.string.host_links_remove, { removing = link }, enabled = !busy, danger = true)
                }
            }
        },
        confirmButton = { HostDialogButton(R.string.host_links_add, { notice = null; adding = true }, enabled = !busy && links != null) },
        dismissButton = { HostDialogButton(R.string.host_close, onDismiss, enabled = !busy) },
        properties = hostDialogProperties(busy),
    )

    removing?.let { link ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.host_links_remove)) },
            text = { HostMessage(R.string.host_links_remove_scope) },
            confirmButton = { HostDialogButton(R.string.host_links_remove, {
                removing = null
                run(R.string.host_links_remove_unreachable, R.string.host_links_removed, onFailure = { unreachable = link }) {
                    fleet.removeFamilyLink(device, link, revokeTarget = true)
                }
            }, enabled = !busy, danger = true) },
            dismissButton = { HostDialogButton(R.string.host_cancel, { removing = null }) },
        )
    }
    unreachable?.let { link ->
        AlertDialog(
            onDismissRequest = { unreachable = null },
            title = { Text(stringResource(R.string.host_links_remove_here)) },
            text = { HostMessage(R.string.host_links_remove_here_scope) },
            confirmButton = { HostDialogButton(R.string.host_links_remove_here, {
                unreachable = null
                run(R.string.host_links_failed, R.string.host_links_removed) {
                    fleet.removeFamilyLink(device, link, revokeTarget = false)
                }
            }, enabled = !busy, danger = true) },
            dismissButton = { HostDialogButton(R.string.host_cancel, { unreachable = null }) },
        )
    }
}

private val FamilyLinkRoute.kindLabel get() = when {
    sshUser != null -> R.string.host_links_route_ssh
    relayed -> R.string.host_links_route_relay
    else -> R.string.host_links_route_lan
}

/** Both ends store a client name: one line, at most 64 characters, no control characters. */
private fun linkName(label: String) = label.filterNot(Char::isISOControl).trim().take(64).trim()

@Composable
private fun AddFamilyLink(
    fleet: HostFleet, issuer: HostDevice, candidates: List<HostDevice>, label: (HostDevice) -> String,
    busy: Boolean, notice: Pair<Int, Boolean>?, onCancel: () -> Unit, onCreate: (HostDevice, Set<String>) -> Unit,
) {
    var targetId by remember { mutableStateOf<String?>(null) }
    val target = candidates.firstOrNull { it.sshId == targetId }
    var chosen by remember(targetId) { mutableStateOf(emptySet<String>()) }
    // Null while checking; a found route is only a candidate, the target still checks every request.
    var route by remember(targetId) { mutableStateOf<Result<FamilyLinkRoute?>?>(null) }
    LaunchedEffect(target?.sshId, target?.serverId) {
        if (target != null) route = try { Result.success(fleet.familyLinkRoute(issuer, target)) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(e) }
    }
    val ready = target != null && target.hasCurrentRoster && route?.getOrNull() != null
    AlertDialog(
        onDismissRequest = { if (!busy) onCancel() },
        title = { Text(stringResource(R.string.host_links_add)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (busy) HostProgress(R.string.host_links_working)
                notice?.let { (text, error) -> HostMessage(text, error = error) }
                Text(stringResource(R.string.host_links_target), style = MaterialTheme.typography.titleSmall)
                if (candidates.isEmpty()) HostMessage(R.string.host_links_no_target)
                candidates.forEach { host ->
                    val selected = host.sshId == targetId
                    Row(Modifier.fillMaxWidth().selectable(selected, !busy, role = Role.RadioButton) { targetId = host.sshId },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected, null, enabled = !busy)
                        Text(label(host))
                    }
                }
                if (target != null) when {
                    !target.hasCurrentRoster -> HostMessage(R.string.host_links_target_offline, error = true)
                    route == null -> HostProgress(R.string.host_links_checking_route)
                    route?.exceptionOrNull() is SshHostChanged -> HostMessage(R.string.host_fingerprint_changed, error = true)
                    route?.getOrNull() == null -> HostMessage(R.string.host_links_no_route, error = true)
                    else -> {
                        Text(stringResource(R.string.host_links_assistants), style = MaterialTheme.typography.titleSmall)
                        HostMessage(R.string.host_links_assistants_scope)
                        if (target.assistants.isEmpty()) HostMessage(R.string.host_links_no_assistants)
                        target.assistants.forEach { assistant ->
                            val checked = assistant.id in chosen
                            Row(Modifier.fillMaxWidth().toggleable(checked, !busy, Role.Checkbox) {
                                chosen = if (it) chosen + assistant.id else chosen - assistant.id
                            }, verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked, null, enabled = !busy)
                                Text(assistant.name)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { HostDialogButton(R.string.host_links_create, {
            if (target != null) onCreate(target, chosen)
        }, enabled = !busy && ready && chosen.isNotEmpty()) },
        dismissButton = { HostDialogButton(R.string.host_cancel, onCancel, enabled = !busy) },
        properties = hostDialogProperties(busy),
    )
}
