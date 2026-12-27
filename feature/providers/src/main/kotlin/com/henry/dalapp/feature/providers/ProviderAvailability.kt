package com.henry.dalapp.feature.providers

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.storage.HostDevice

/** A confirmation can show only the last observed roster; a missing row is not evidence of no work. */
@Composable
internal fun ProviderRevocationImpact(
    profile: ProviderProfile,
    devices: Collection<HostDevice>,
    servers: List<SshEnvironmentConfig>,
) {
    val serverById = servers.associateBy { it.id }
    val affected = devices.filter { device ->
        device.grants[profile.id]?.let { it.shared || it.pending } == true
    }.sortedWith(compareBy({ it.name }, { it.sshId }))
    val modelIds = profile.models.mapTo(mutableSetOf()) { it.id }
    ProviderHint(R.string.provider_host_delete_phone)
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
