package com.henry.dalapp.feature.environment

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.Inet4Address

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
            networkAvailable = endpoint != null, onDismiss = { directory = false }, manage = home::manage)
        return
    }
    val context = LocalContext.current
    var opening by remember(endpoint) { mutableStateOf(false) }
    var lookupError by remember(endpoint) { mutableStateOf<Int?>(null) }
    val pending = busy || opening
    AlertDialog(
        onDismissRequest = { if (!pending) onDismiss() },
        title = { Text(label) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HostMessage(R.string.phone_home_purpose)
                if (pending) LinearProgressIndicator(Modifier.fillMaxWidth())
                else {
                    val issue = lookupError ?: when {
                        error -> R.string.phone_home_operation_failed
                        failed -> R.string.phone_home_failed
                        else -> null
                    }
                    if (issue != null) HostMessage(issue, error = true)
                }
                if (endpoint == null) {
                    HostMessage(R.string.phone_home_enable_notice)
                    HostDialogButton(R.string.phone_home_enable, {
                        lookupError = null
                        opening = true
                    }, enabled = !pending)
                } else {
                    HostMessage(R.string.phone_home_running, stringResource(R.string.host_clients),
                        stringResource(R.string.host_client_new_invite))
                    HostDialogButton(R.string.phone_home_stop, viewModel::close, enabled = !pending, danger = true)
                }
                HostMessage(R.string.phone_home_privacy)
                // Existing grants remain revocable even when the listener is off.
                HostDialogButton(R.string.host_clients, { directory = true }, enabled = !pending)
            }
        },
        confirmButton = { HostDialogButton(R.string.host_close, onDismiss, enabled = !pending) },
    )
    if (opening && deviceNetworkReady(stringResource(R.string.phone_home_network), lanDevice = true) { opening = false }) {
        LaunchedEffect(home) {
            // Resolve after the permission dialog: the user may have changed networks in Settings.
            try {
                val address = withContext(Dispatchers.IO) {
                    val network = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
                    network.invitationAddress(home.addresses())
                }
                if (address == null) lookupError = R.string.phone_home_no_address else viewModel.open(address)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { lookupError = R.string.phone_home_operation_failed }
            finally { opening = false }
        }
    }
}

// One explicit start, not a subscription: a later network change must never reopen a closed listener.
@Suppress("DEPRECATION") // allNetworks includes local-only Wi-Fi when cellular or a VPN is the default.
private fun ConnectivityManager.invitationAddress(available: List<String>): String? {
    val primary = activeNetwork
    return allNetworks.mapNotNull { network ->
        val caps = getNetworkCapabilities(network) ?: return@mapNotNull null
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) {
            return@mapNotNull null
        }
        val link = getLinkProperties(network) ?: return@mapNotNull null
        val address = link.linkAddresses.firstNotNullOfOrNull { local ->
            (local.address as? Inet4Address)?.hostAddress?.takeIf { it in available }
        } ?: return@mapNotNull null
        val priority = when {
            network == primary -> 0
            link.routes.any { it.isDefaultRoute && it.destination.address is Inet4Address } -> 1
            else -> 2 // No gateway or Internet validation is required for a local invitation.
        }
        priority to address
    }.minByOrNull { it.first }?.second
}
