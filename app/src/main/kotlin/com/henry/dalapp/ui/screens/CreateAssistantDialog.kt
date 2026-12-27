package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.R
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.feature.chat.ChatViewModel.Creation
import com.henry.dalapp.feature.chat.R as ChatR
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.storage.HostFleet
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun CreateAssistantDialog(
    submission: Creation,
    onDismiss: () -> Unit,
    fleet: HostFleet,
    initialHost: String?,
    chooseLocation: Boolean,
    onHosted: (String) -> Unit,
    onCreate: (String) -> Unit,
) {
    val devices by fleet.devices.collectAsStateWithLifecycle()
    val ready by fleet.storageReady.collectAsStateWithLifecycle()
    val storageFailed by fleet.storageFailed.collectAsStateWithLifecycle()
    val paired = devices.values.filter { it.paired && it.removal == null }
    // A missing selection is not a request to create on the phone. Keep the original server
    // even if the connection slot is removed or later points at a different computer.
    var selectedServer by rememberSaveable(initialHost) { mutableStateOf<String?>(null) }
    val hostId = initialHost ?: selectedServer
    val host = paired.singleOrNull { if (initialHost != null) it.sshId == initialHost else it.serverId == selectedServer }
    val scope = rememberCoroutineScope()
    val assistantId = rememberSaveable(hostId) { UUID.randomUUID().toString() }
    var sending by remember { mutableStateOf(false) }
    var checkingServer by rememberSaveable(hostId) { mutableStateOf<String?>(null) }
    val unknown = checkingServer != null
    var error by rememberSaveable(hostId) { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    val submitted = sending || submission == Creation.SAVING || submission == Creation.COMPLETE
    val trimmedName = name.trim()
    val malformed = name.isNotEmpty() && !ResidentProfile.validEditedName(name)
    AlertDialog(
        onDismissRequest = { if (!submitted) onDismiss() },
        title = { Text(stringResource(ChatR.string.assistant_create_action)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, enabled = !submitted && !unknown, singleLine = true,
                    label = { Text(stringResource(DesignR.string.persona_name)) }, isError = malformed,
                    supportingText = if (malformed) ({ Text(stringResource(DesignR.string.assistant_name_limit,
                        ResidentProfile.DISPLAY_NAME_UNITS / 2, ResidentProfile.DISPLAY_NAME_UNITS)) }) else null,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (chooseLocation && (paired.isNotEmpty() || hostId != null)) {
                    Text(stringResource(R.string.host_location), style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = hostId == null, onClick = { selectedServer = null },
                            enabled = !submitted && !unknown, label = { Text(stringResource(R.string.host_phone)) })
                        for (device in paired) {
                            FilterChip(selected = device.serverId == selectedServer, enabled = !submitted && !unknown,
                                onClick = { selectedServer = device.serverId },
                                label = { Text(if (device.isLan) device.name else stringResource(R.string.host_vps_device, device.name)) })
                        }
                    }
                    Text(stringResource(R.string.host_location_fixed), style = MaterialTheme.typography.bodySmall)
                }
                val hint = when {
                    hostId == null && !chooseLocation -> null
                    storageFailed -> R.string.host_storage_issue
                    !ready -> R.string.host_devices_loading
                    hostId == null -> null
                    host == null && chooseLocation && !unknown -> R.string.host_creation_unavailable
                    host == null || unknown && checkingServer != host.serverId -> ChatR.string.hosted_chat_auth
                    host.outdated -> ChatR.string.hosted_chat_unsupported
                    !host.online -> R.string.host_offline
                    else -> null
                }
                if (hint != null) Text(stringResource(hint), style = MaterialTheme.typography.bodySmall)
                if (!sending && (unknown || error || submission == Creation.FAILED)) {
                    Text(stringResource(if (unknown) R.string.host_check_creation else R.string.assistant_create_failed),
                        color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                if (hostId == null) onCreate(trimmedName)
                else if (host != null && !sending) {
                    sending = true
                    scope.launch {
                        try {
                            if (!unknown) {
                                val target = fleet.devices.value[host.sshId]
                                check(target != null && target.serverId == host.serverId && target.paired && target.removal == null &&
                                    target.online && !target.outdated)
                                checkingServer = host.serverId
                                val request = HostRequest("create", host.serverId, assistantId = assistantId, name = trimmedName)
                                check(fleet.request(host.sshId, request).assistants.single().id == assistantId)
                            }
                            // Reconcile a lost reply on the original home only. A failed read never authorizes another create.
                            val current = fleet.ensureAvailable(host.sshId, refreshRoster = true)
                            check(current.serverId == checkingServer && current.hasCurrentRoster && current.removal == null)
                            if (current.confirmsAssistant(assistantId)) onHosted(HostedId(current.serverId, assistantId).key)
                            else { checkingServer = null; error = true }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { error = true }
                        finally { sending = false }
                    }
                }
            }, enabled = !submitted && when {
                hostId != null && (!ready || storageFailed) -> false
                unknown -> host != null && host.serverId == checkingServer
                else -> trimmedName.isNotEmpty() && !malformed && (hostId == null || host?.online == true && !host.outdated)
            }) {
                Text(stringResource(when { submitted -> R.string.assistant_create_saving; unknown -> R.string.host_check; else -> R.string.assistant_create_submit }))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !submitted) { Text(stringResource(R.string.drawer_cancel)) }
        },
    )
}
