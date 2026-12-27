package com.henry.dalapp.feature.environment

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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.env.RelayState
import com.henry.dalapp.env.SshHostChanged
import com.henry.dalapp.host.HostRelayStatus
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.HostFleet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Enabling the route is an explicit one-time decision. A radio selection alone never modifies
 * the server's login policy. The paired transports handle leaving and returning to the LAN. */
@Composable
internal fun HostRelayDialog(fleet: HostFleet, device: HostDevice, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val devices by fleet.devices.collectAsStateWithLifecycle()
    val servers by fleet.servers.collectAsStateWithLifecycle()
    val names = servers.associate { it.id to it.name }
    val candidates = devices.values.filter { it.paired && !it.isLan && it.removal == null }
    val active = device.relayVpsId
    var choice by remember(device.serverId, active) { mutableStateOf(active) }
    val selected = candidates.singleOrNull() ?: candidates.singleOrNull { it.sshId == choice }
    var status by remember(device.serverId, active) { mutableStateOf<HostRelayStatus?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<Int?>(null) }
    val editable = !busy && device.online && !device.relayed && device.removal == null

    fun applyRoute(server: String?) {
        if (!editable) return
        busy = true
        notice = null
        scope.launch {
            try { fleet.setRelay(device.sshId, server) }
            catch (e: CancellationException) { throw e }
            catch (_: SshHostChanged) { notice = R.string.host_fingerprint_changed }
            catch (e: HostFailure) { notice = if (e.code == "RELAYED") R.string.host_relay_in_use else R.string.host_relay_failed }
            catch (_: Exception) { notice = R.string.host_relay_failed }
            finally { busy = false }
        }
    }

    LaunchedEffect(device.serverId, active, device.online, busy) {
        if (active == null || !device.online || busy) return@LaunchedEffect
        while (true) {
            status = try { fleet.relayStatus(device.sshId) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { notice = R.string.host_relay_failed; return@LaunchedEffect }
            if (status?.state == RelayState.HOST_CHANGED || status?.state == RelayState.CONNECTED) break
            delay(3_000)
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.host_relay)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HostMessage(R.string.host_relay_scope)
                if (busy) HostProgress(R.string.host_relay_working)
                notice?.let { HostMessage(it, error = true) }
                if (!device.online) HostMessage(R.string.host_relay_needs_connection)
                else if (device.relayed) HostMessage(R.string.host_relay_in_use)
                else if (active != null && notice == null && !busy) HostMessage(when (status?.state) {
                    RelayState.CONNECTED -> R.string.host_relay_connected
                    RelayState.HOST_CHANGED -> R.string.host_relay_host_changed
                    RelayState.FAILED -> R.string.host_relay_retrying
                    else -> R.string.host_relay_connecting
                }, error = status?.state == RelayState.HOST_CHANGED || status?.state == RelayState.FAILED)
                if (candidates.isEmpty()) HostMessage(R.string.host_relay_no_server)
                else if (candidates.size == 1) {
                    val only = candidates.single()
                    Text(stringResource(R.string.host_relay_selected, names[only.sshId] ?: only.name))
                } else candidates.forEach { server ->
                    val checked = selected == server
                    Row(Modifier.fillMaxWidth().selectable(checked, editable, role = Role.RadioButton) {
                        choice = server.sshId
                    }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(checked, null, enabled = editable)
                        Text(names[server.sshId] ?: server.name)
                    }
                }
                if (active != null) HostDialogButton(R.string.host_relay_off,
                    { applyRoute(null) }, enabled = editable, danger = true)
            }
        },
        confirmButton = {
            if (selected != null && selected.sshId != active) HostDialogButton(
                if (active == null) R.string.host_relay_enable else R.string.host_relay_switch,
                { applyRoute(selected.sshId) }, enabled = editable)
        },
        dismissButton = { HostDialogButton(R.string.host_close, onDismiss, enabled = !busy) },
        properties = hostDialogProperties(busy),
    )
}
