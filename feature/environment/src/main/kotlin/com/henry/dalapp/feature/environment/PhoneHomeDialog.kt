package com.henry.dalapp.feature.environment

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException

@Composable
internal fun PhoneHomeDialog(viewModel: PhoneHomeViewModel, onDismiss: () -> Unit) {
    val home = viewModel.home
    val endpoint by home.endpoint.collectAsStateWithLifecycle()
    val assistants by home.assistants.collectAsStateWithLifecycle()
    val failed by home.failed.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    var directory by remember(endpoint) { mutableStateOf(false) }
    val label = stringResource(R.string.phone_home_title)
    if (directory) {
        ClientReviewDialog(label, assistants, endpoint, hasCurrentRoster = true, files = false,
            networkAvailable = true, onDismiss = { directory = false }, manage = home::manage)
        return
    }
    var lookup by remember(endpoint) { mutableIntStateOf(0) }
    var addresses by remember(endpoint) { mutableStateOf<List<String>?>(null) }
    var selected by remember(endpoint) { mutableStateOf<String?>(null) }
    var lookupFailed by remember(endpoint) { mutableStateOf(false) }
    LaunchedEffect(lookup) {
        if (lookup == 0) return@LaunchedEffect
        addresses = null
        lookupFailed = false
        try { addresses = home.addresses() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { lookupFailed = true }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(label) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (error || lookupFailed) HostMessage(R.string.phone_home_operation_failed, error = true)
                val active = endpoint
                if (active == null) {
                    if (failed) HostMessage(R.string.phone_home_failed, error = true)
                    HostMessage(R.string.phone_home_default_closed)
                    HostMessage(R.string.phone_home_privacy)
                    if (lookup > 0) {
                        if (addresses == null && !lookupFailed) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (addresses?.isEmpty() == true) HostMessage(R.string.phone_home_no_address)
                        if (!addresses.isNullOrEmpty()) HostMessage(R.string.phone_home_enable_notice)
                        addresses.orEmpty().forEach { address ->
                            TextButton(onClick = { selected = address }, enabled = !busy && selected == null) { Text(address) }
                        }
                    }
                    HostDialogButton(if (lookup == 0) R.string.phone_home_enable else R.string.phone_home_find_addresses,
                        { lookup++ }, enabled = !busy && selected == null)
                } else {
                    HostMessage(R.string.phone_home_running, active.address)
                    HostMessage(R.string.phone_home_privacy)
                    HostDialogButton(R.string.phone_home_stop, viewModel::close, enabled = !busy, danger = true)
                }
                HostDialogButton(R.string.host_clients, { directory = true }, enabled = !busy && selected == null)
            }
        },
        confirmButton = { HostDialogButton(R.string.host_close, onDismiss, enabled = !busy) },
    )
    selected?.let { address ->
        if (deviceNetworkReady(address, lanDevice = true) { selected = null }) LaunchedEffect(address) {
            selected = null
            viewModel.open(address)
        }
    }
}
