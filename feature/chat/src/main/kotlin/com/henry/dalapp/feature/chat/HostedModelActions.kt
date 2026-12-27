package com.henry.dalapp.feature.chat

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.env.DalappHostOperationUnconfirmed
import com.henry.dalapp.env.SshHostChanged
import com.henry.dalapp.env.LanIdentityChanged
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.HostFleet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Creation and model switching both keep the draft while a server catches up. */
@Composable
fun HostedModelActions(fleet: HostFleet, device: HostDevice, enabled: Boolean, showServices: Boolean = true,
    onUpdated: () -> Unit = {}) = key(device.sshId, device.serverId) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf<Int?>(null) }
    var confirm by remember { mutableStateOf<String?>(null) }
    fun run(change: suspend () -> Unit) {
        if (busy || !enabled) return
        issue = null
        busy = true
        scope.launch {
            try {
                change()
                onUpdated()
            } catch (e: CancellationException) { throw e }
            catch (_: DalappHostOperationUnconfirmed) { issue = R.string.hosted_upgrade_unknown }
            catch (_: SshHostChanged) { issue = R.string.hosted_host_changed }
            catch (e: Exception) {
                issue = when {
                    e is LanIdentityChanged || device.isLan && e is HostFailure && e.code == "AUTH" -> R.string.hosted_chat_auth
                    device.isLan -> R.string.hosted_lan_sync_failed
                    else -> R.string.hosted_sync_failed
                }
            }
            finally { busy = false }
        }
    }
    if (busy) LinearProgressIndicator()
    issue?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
    if (device.needsUpgrade) {
        Text(stringResource(if (device.isLan) R.string.hosted_update_on_pc else R.string.hosted_upgrade_reason, device.name))
        if (!device.isLan && issue != R.string.hosted_upgrade_unknown) TextButton(enabled = enabled && !busy,
            onClick = { run { fleet.upgrade(device.sshId) } }) { Text(stringResource(R.string.hosted_upgrade)) }
    }
    if (showServices) {
        val profiles by fleet.profiles.collectAsStateWithLifecycle()
        val available = device.models(profiles).mapTo(mutableSetOf()) { it.grant.serviceId }
        val missing = profiles.filter { it.models.isNotEmpty() && it.id !in available }
        if (!device.outdated && (!device.online || missing.any { device.grants[it.id]?.shared != false && it.id !in device.unsupported })) {
            TextButton(enabled = enabled && !busy, onClick = { run { fleet.refresh(device.sshId) } }) {
                Text(stringResource(R.string.hosted_sync_retry))
            }
        }
        for (profile in missing) {
            val off = device.grants[profile.id]?.shared == false
            val names = profile.models.joinToString("、") { it.effectiveDisplayName() }
            Text(stringResource(if (off) R.string.hosted_service_disabled else R.string.hosted_service_pending,
                profile.effectiveName(), names))
            if (off) TextButton(enabled = enabled && !busy, onClick = { confirm = profile.id }) {
                Text(stringResource(R.string.hosted_service_enable))
            }
        }
        missing.firstOrNull { it.id == confirm }?.let { profile ->
            AlertDialog(onDismissRequest = { confirm = null },
                title = { Text(stringResource(R.string.hosted_service_enable)) },
                text = { Text(stringResource(R.string.hosted_service_consent, profile.effectiveName(), device.name)) },
                confirmButton = { TextButton(onClick = {
                    confirm = null
                    run { fleet.share(device.sshId, profile.id, true) }
                }) { Text(stringResource(R.string.hosted_service_enable)) } },
                dismissButton = { TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.hosted_chat_cancel)) } })
        }
    }
}
