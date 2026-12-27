package com.henry.dalapp.feature.environment

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect

/** Strict RFC 1918 literals only. Also defines which DSH hosts can use HTTP. */
fun isPrivateIpv4(host: String): Boolean {
    val octets = host.split('.')
    if (octets.size != 4) return false
    val parts = octets.map { part ->
        val value = part.toIntOrNull() ?: return false
        if (value !in 0..255 || value.toString() != part) return false
        value
    }
    return parts[0] == 10 || (parts[0] == 172 && parts[1] in 16..31) ||
        (parts[0] == 192 && parts[1] == 168)
}

internal fun needsLocalNetworkPermission(host: String, sdk: Int): Boolean = sdk >= 37 &&
    (isPrivateIpv4(host) || host.removeSuffix(".").endsWith(".local", ignoreCase = true))

/** Gate the first connection, not a retry: WebView and SSH both inherit the app's permission. */
@Composable
fun deviceNetworkReady(host: String, visible: Boolean = true, lanDevice: Boolean = false, onCancel: () -> Unit): Boolean {
    if (!needsLocalNetworkPermission(host, Build.VERSION.SDK_INT) && !(lanDevice && Build.VERSION.SDK_INT >= 37)) return true
    val context = LocalContext.current
    val permission = Manifest.permission.ACCESS_LOCAL_NETWORK
    fun allowed() = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    // A retained, hidden device must not prompt or start its pending login when another device gets access.
    var granted by remember(context, host) { mutableStateOf(visible && allowed()) }
    if (!visible) return granted
    LifecycleResumeEffect(host) {
        granted = allowed()
        onPauseOrDispose { }
    }
    if (granted) return true

    var denied by remember(host) { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { result ->
        granted = result
        denied = !result
    }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.devices_lan_title)) },
        text = { Text(stringResource(if (denied) R.string.devices_lan_denied else R.string.devices_lan_reason, host)) },
        confirmButton = {
            TextButton(onClick = {
                if (denied) {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null)))
                } else request.launch(permission)
            }) { Text(stringResource(if (denied) R.string.devices_lan_settings else R.string.devices_lan_continue)) }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.devices_cancel)) } },
    )
    return false
}
