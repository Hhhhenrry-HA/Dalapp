package com.henry.dalapp.feature.providers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.env.DalappHostOperationUnconfirmed
import com.henry.dalapp.env.LanIdentityChanged
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.env.SshHostChanged
import com.henry.dalapp.host.providerDigest
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.HostFleet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ProviderAvailabilityEntry(fleet: HostFleet, profile: ProviderProfile, enabled: Boolean, hasDraft: Boolean) {
    var open by remember(profile.id) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = providerActionModifier) {
        Text(stringResource(R.string.provider_host_availability))
    }
    if (open) ProviderAvailabilityDialog(fleet, profile, hasDraft) { open = false }
}

private enum class ProviderDeviceChange(val title: Int, val progress: Int) {
    ENABLE(R.string.provider_host_share_title, R.string.provider_host_syncing),
    DISABLE(R.string.provider_host_remove_title, R.string.provider_host_removing),
    UPGRADE(R.string.provider_host_upgrade, R.string.provider_host_upgrading),
    RETRY(R.string.provider_host_retry, R.string.provider_host_syncing),
}

private data class ProviderDeviceRequest(val id: String, val change: ProviderDeviceChange)

@Composable
private fun ProviderAvailabilityDialog(fleet: HostFleet, profile: ProviderProfile, hasDraft: Boolean, onDismiss: () -> Unit) {
    val devices by fleet.devices.collectAsStateWithLifecycle()
    val servers by fleet.servers.collectAsStateWithLifecycle()
    val serverById = servers.associateBy { it.id }
    val storageFailed by fleet.storageFailed.collectAsStateWithLifecycle()
    val storageReady by fleet.storageReady.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var confirmation by remember { mutableStateOf<ProviderDeviceRequest?>(null) }
    var working by remember { mutableStateOf<ProviderDeviceRequest?>(null) }
    var failure by remember { mutableStateOf<Pair<String, Int>?>(null) }
    val digest = remember(profile) { providerDigest(profile) }
    val paired = devices.values.filter { it.paired }.sortedWith(compareBy({ it.name }, { it.sshId }))

    fun apply(request: ProviderDeviceRequest) {
        if (working != null || storageFailed) return
        working = request
        failure = null
        scope.launch {
            try {
                val current = checkNotNull(fleet.devices.value[request.id])
                check(current.paired)
                when (request.change) {
                    ProviderDeviceChange.ENABLE -> {
                        check(fleet.profiles.value.firstOrNull { it.id == profile.id } == profile)
                        fleet.share(request.id, profile.id, true)
                    }
                    ProviderDeviceChange.DISABLE -> fleet.share(request.id, profile.id, false)
                    ProviderDeviceChange.UPGRADE -> {
                        check(!current.isLan && fleet.servers.value.any { it.id == current.sshId })
                        fleet.upgrade(request.id)
                    }
                    ProviderDeviceChange.RETRY -> fleet.refresh(request.id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: SshHostChanged) {
                failure = request.id to R.string.provider_host_fingerprint_changed
            } catch (_: DalappHostOperationUnconfirmed) {
                failure = request.id to R.string.provider_host_upgrade_unconfirmed
            } catch (e: Exception) {
                val identityChanged = e is LanIdentityChanged ||
                    e is HostFailure && e.code == "AUTH" && fleet.devices.value[request.id]?.isLan == true
                failure = request.id to when {
                    identityChanged -> R.string.provider_host_lan_identity_changed
                    request.change == ProviderDeviceChange.UPGRADE -> R.string.provider_host_upgrade_failed
                    else -> R.string.provider_host_sync_failed
                }
            } finally {
                working = null
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (working == null) onDismiss() },
        title = { Text(stringResource(R.string.provider_host_availability)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(profile.effectiveName(), style = MaterialTheme.typography.titleMedium)
                ProviderPanel {
                    Text(stringResource(R.string.provider_host_phone), style = MaterialTheme.typography.titleSmall)
                    ProviderHint(R.string.provider_host_local)
                }
                if (!storageReady) {
                    ProviderStatus(R.string.provider_host_storage_loading)
                } else if (storageFailed) {
                    ProviderStatus(R.string.provider_host_storage_failed, error = true)
                } else if (paired.isEmpty()) {
                    ProviderHint(R.string.provider_host_no_devices)
                } else {
                    if (hasDraft) ProviderHint(R.string.provider_host_save_note)
                    paired.forEach { device ->
                        key(device.sshId) {
                            val grant = device.grants[profile.id]
                            val shared = grant?.shared == true
                            val stale = grant?.shared == true && grant.digest != digest
                            val needsUpgrade = device.outdated || device.online && shared && !stale && profile.id in device.unsupported
                            val needsSync = grant?.pending == true || stale
                            val progress = working?.takeIf { it.id == device.sshId }
                            val status = when {
                                progress != null -> progress.change.progress
                                needsUpgrade -> if (device.isLan) R.string.provider_host_update_on_pc else R.string.provider_host_needs_upgrade
                                grant == null -> R.string.provider_host_not_shared
                                !shared && grant.pending -> R.string.provider_host_pending_removal
                                !shared -> R.string.provider_host_removed
                                needsSync && !device.online -> R.string.provider_host_pending_offline
                                needsSync -> R.string.provider_host_pending
                                else -> R.string.provider_host_synced
                            }
                            ProviderPanel {
                                // Removal always remains available, even with a draft or an unsupported protocol.
                                val canToggle = working == null && (shared || !hasDraft)
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                                        value = shared,
                                        enabled = canToggle,
                                        role = Role.Switch,
                                        onValueChange = { enable -> confirmation = ProviderDeviceRequest(device.sshId,
                                            if (enable) ProviderDeviceChange.ENABLE else ProviderDeviceChange.DISABLE) },
                                    ).padding(vertical = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(providerDeviceLabel(device, serverById[device.sshId]), style = MaterialTheme.typography.titleSmall)
                                        ProviderStatus(status)
                                    }
                                    Switch(checked = shared, onCheckedChange = null, enabled = canToggle)
                                }
                                if (progress != null) LinearProgressIndicator(Modifier.fillMaxWidth())
                                val rowError = failure?.takeIf { it.first == device.sshId }?.second
                                if (rowError != null) ProviderStatus(rowError, error = true)
                                if (needsUpgrade && !device.isLan && device.sshId in serverById) {
                                    TextButton(
                                        onClick = { confirmation = ProviderDeviceRequest(device.sshId, ProviderDeviceChange.UPGRADE) },
                                        enabled = working == null && rowError != R.string.provider_host_upgrade_unconfirmed &&
                                            rowError != R.string.provider_host_upgrade_failed,
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) { Text(stringResource(R.string.provider_host_upgrade)) }
                                } else if (needsSync) {
                                    TextButton(
                                        onClick = { apply(ProviderDeviceRequest(device.sshId, ProviderDeviceChange.RETRY)) },
                                        enabled = working == null,
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) { Text(stringResource(R.string.provider_host_retry)) }
                                }
                                if (!shared && grant?.pending == true) ProviderHint(R.string.provider_host_revoke_key)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, enabled = working == null, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.providers_close))
            }
        },
        properties = DialogProperties(dismissOnBackPress = working == null, dismissOnClickOutside = working == null),
    )
    confirmation?.let { request ->
        val target = devices[request.id]
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text(stringResource(request.change.title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (target?.paired != true) ProviderHint(R.string.provider_host_device_unavailable)
                    else when (request.change) {
                        ProviderDeviceChange.ENABLE -> Text(stringResource(R.string.provider_host_share_body,
                            profile.effectiveName(), providerDeviceLabel(target, serverById[target.sshId])))
                        ProviderDeviceChange.DISABLE -> ProviderRevocationImpact(profile, listOf(target), servers, includePhone = false)
                        ProviderDeviceChange.UPGRADE -> Text(stringResource(R.string.provider_host_upgrade_body,
                            providerDeviceLabel(target, serverById[target.sshId])))
                        ProviderDeviceChange.RETRY -> Unit
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { confirmation = null; apply(request) },
                    enabled = target?.paired == true && !storageFailed,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(when (request.change) {
                        ProviderDeviceChange.DISABLE -> R.string.provider_host_confirm_remove
                        ProviderDeviceChange.ENABLE -> R.string.provider_host_confirm_share
                        ProviderDeviceChange.UPGRADE -> R.string.provider_host_upgrade
                        ProviderDeviceChange.RETRY -> R.string.provider_host_retry
                    }))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmation = null }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.providers_cancel))
                }
            },
        )
    }
}

/** A confirmation can show only the last observed roster; a missing row is not evidence of no work. */
@Composable
internal fun ProviderRevocationImpact(
    profile: ProviderProfile,
    devices: Collection<HostDevice>,
    servers: List<SshEnvironmentConfig>,
    includePhone: Boolean,
) {
    val serverById = servers.associateBy { it.id }
    val affected = devices.filter { device ->
        device.grants[profile.id]?.let { it.shared || it.pending } == true
    }.sortedWith(compareBy({ it.name }, { it.sshId }))
    val modelIds = profile.models.mapTo(mutableSetOf()) { it.id }
    if (includePhone) ProviderHint(R.string.provider_host_delete_phone)
    if (affected.isNotEmpty()) {
        Text(stringResource(R.string.provider_host_affected_devices), style = MaterialTheme.typography.titleSmall)
        affected.forEach { device ->
            Text(providerDeviceLabel(device, serverById[device.sshId]))
            device.assistants.filter { it.modelId in modelIds }.forEach { assistant ->
                Text(
                    stringResource(
                        if (assistant.active == null) R.string.provider_host_affected_assistant else R.string.provider_host_affected_task,
                        assistant.name,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
        }
        ProviderHint(R.string.provider_host_impact_uncertain)
        ProviderHint(R.string.provider_host_remove_offline)
        ProviderHint(R.string.provider_host_revoke_key)
    }
}

@Composable
private fun providerDeviceLabel(device: HostDevice, config: SshEnvironmentConfig?): String {
    val address = device.lanAddress
    return when {
        address != null -> stringResource(R.string.provider_host_lan_label, device.name, address)
        config != null -> stringResource(R.string.provider_host_device_label, config.name, config.username, config.host, config.port)
        else -> device.name
    }
}
