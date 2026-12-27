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
import kotlinx.coroutines.launch

/** Reach a Windows host away from home through one of the owner's paired servers. */
@Composable
internal fun HostRelayDialog(fleet: HostFleet, device: HostDevice, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val devices by fleet.devices.collectAsStateWithLifecycle()
    val servers by fleet.servers.collectAsStateWithLifecycle()
    val names = servers.associate { it.id to it.name }
    val candidates = devices.values.filter { it.paired && !it.isLan }
    var status by remember { mutableStateOf<HostRelayStatus?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<Pair<Int, Boolean>?>(null) }

    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        notice = null
        scope.launch {
            try {
                action()
                status = fleet.relayStatus(device.sshId)
            } catch (e: CancellationException) { throw e }
            catch (_: SshHostChanged) { notice = R.string.host_fingerprint_changed to true }
            catch (e: HostFailure) { notice = (if (e.code == "RELAYED") R.string.host_relay_in_use else R.string.host_relay_failed) to true }
            catch (_: Exception) { notice = R.string.host_relay_failed to true }
            finally { busy = false }
        }
    }
    LaunchedEffect(device.serverId) { if (device.online) run {} }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.host_relay)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HostMessage(R.string.host_relay_scope)
                if (busy) HostProgress(R.string.host_relay_working)
                notice?.let { (text, error) -> HostMessage(text, error = error) }
                if (device.relayVpsId != null) HostMessage(when (status?.state) {
                    RelayState.CONNECTED -> R.string.host_relay_connected
                    RelayState.HOST_CHANGED -> R.string.host_relay_host_changed
                    RelayState.FAILED -> R.string.host_relay_retrying
                    else -> R.string.host_relay_connecting
                }, error = status?.state == RelayState.HOST_CHANGED || status?.state == RelayState.FAILED)
                if (device.online && device.relayed) HostMessage(R.string.host_relay_in_use)
                if (candidates.isEmpty()) HostMessage(R.string.host_relay_no_server)
                // Changing the relay restarts the host's publisher, which would cut a relayed request before its reply.
                val editable = !busy && device.online && !device.relayed
                candidates.forEach { server ->
                    val selected = device.relayVpsId == server.sshId
                    Row(Modifier.fillMaxWidth().selectable(selected, editable && !selected, role = Role.RadioButton) {
                        run { fleet.setRelay(device.sshId, server.sshId) }
                    }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected, null, enabled = editable)
                        Text(names[server.sshId] ?: server.name)
                    }
                }
                if (device.relayVpsId != null) HostDialogButton(R.string.host_relay_off,
                    { run { fleet.setRelay(device.sshId, null) } }, enabled = editable, danger = true)
                if (!device.online) HostMessage(R.string.host_relay_needs_connection)
            }
        },
        confirmButton = {},
        dismissButton = { HostDialogButton(R.string.host_close, onDismiss, enabled = !busy) },
        properties = hostDialogProperties(busy),
    )
}
