package com.henry.dalapp.feature.environment

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.env.LanIdentityChanged
import com.henry.dalapp.host.LanInvite
import com.henry.dalapp.storage.HostAlreadyPaired
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.HostFleet
import java.io.IOException
import kotlinx.coroutines.CancellationException

private enum class PairIssue(val label: Int) {
    INVALID_QR(R.string.devices_qr_invalid), WRONG_DEVICE(R.string.devices_qr_wrong_device),
    EXPIRED(R.string.devices_qr_expired), IDENTITY(R.string.devices_qr_identity),
    OFFLINE(R.string.devices_qr_offline), RECEIPT(R.string.devices_qr_receipt),
    ALREADY_PAIRED(R.string.devices_qr_already_paired), FAILED(R.string.devices_qr_failed),
    SERVICES_CHANGED(R.string.devices_qr_services_changed),
}

private enum class PairAction { ENROLL, RESUME }

@Composable
internal fun LanPairingDialog(
    fleet: HostFleet,
    initialPending: HostDevice? = null,
    onDismiss: () -> Unit,
    onPaired: (String) -> Unit,
    onOpenProviders: () -> Unit,
) {
    val profiles by fleet.profiles.collectAsStateWithLifecycle()
    val defaultName = stringResource(R.string.devices_pc_section)
    val hasModel = profiles.any { it.models.isNotEmpty() }
    var name by remember { mutableStateOf(initialPending?.name ?: defaultName) }
    var pending by remember { mutableStateOf(initialPending) }
    // Neither the raw QR nor the parsed invite belongs in navigation, SavedStateHandle, or rememberSaveable.
    var invite by remember { mutableStateOf<LanInvite?>(null) }
    var scanning by remember { mutableStateOf(initialPending == null) }
    var issue by remember { mutableStateOf<PairIssue?>(null) }
    var action by remember { mutableStateOf<PairAction?>(null) }
    var reviewedProfiles by remember { mutableStateOf<List<ProviderProfile>?>(null) }
    var busy by remember { mutableStateOf(false) }
    val currentInvite = invite
    val currentPending = pending
    val currentAction = action

    fun scanAgain() {
        issue = null
        invite = null
        scanning = true
    }

    if (scanning) {
        LanScannerDialog(onDismiss) { raw ->
            val parsed = try { LanInvite.parse(raw) } catch (_: IllegalArgumentException) { null }
            when {
                parsed == null -> issue = PairIssue.INVALID_QR
                pending?.serverId?.let { it != parsed.serverId } == true -> issue = PairIssue.WRONG_DEVICE
                else -> invite = parsed
            }
            scanning = false
        }
        return
    }

    val host = when (currentAction) {
        PairAction.ENROLL -> currentInvite?.address
        PairAction.RESUME -> currentPending?.lanAddress
        null -> null
    }
    val networkReady = host != null && deviceNetworkReady(host, lanDevice = true) {
        action = null
        reviewedProfiles = null
    }
    if (currentAction != null && host != null && !networkReady) return

    LaunchedEffect(currentAction, networkReady) {
        if (currentAction == null || !networkReady) return@LaunchedEffect
        busy = true
        issue = null
        try {
            val id = when (currentAction) {
                PairAction.ENROLL -> {
                    if (reviewedProfiles != fleet.profiles.value) {
                        issue = PairIssue.SERVICES_CHANGED
                        return@LaunchedEffect
                    }
                    fleet.enrollLan(checkNotNull(currentInvite), name.trim())
                }
                PairAction.RESUME -> checkNotNull(currentPending).sshId.also { fleet.resumeLan(it) }
            }
            invite = null
            onPaired(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val serverId = currentInvite?.serverId ?: currentPending?.serverId
            val row = fleet.devices.value.values.firstOrNull { it.isLan && it.serverId == serverId }
            val code = (e as? HostFailure)?.code
            issue = when {
                e is LanIdentityChanged || code == "AUTH" -> PairIssue.IDENTITY
                code == "PAIR_CODE" -> PairIssue.EXPIRED
                e is HostAlreadyPaired -> PairIssue.ALREADY_PAIRED
                row != null && !row.paired && currentAction == PairAction.ENROLL -> PairIssue.RECEIPT
                e is IOException || currentAction == PairAction.RESUME -> PairIssue.OFFLINE
                else -> PairIssue.FAILED
            }
            pending = row?.takeUnless { it.paired } ?: currentPending
            if (row != null && row.paired && issue !in setOf(PairIssue.IDENTITY, PairIssue.ALREADY_PAIRED)) {
                // Pairing already committed; configuration delivery is tracked by the management UI.
                invite = null
                onPaired(row.sshId)
            } else if (issue == PairIssue.IDENTITY || issue == PairIssue.EXPIRED || pending != null) {
                invite = null
            }
        } finally {
            busy = false
            action = null
            reviewedProfiles = null
        }
    }

    AlertDialog(
        onDismissRequest = { if (action == null) onDismiss() },
        properties = pairDialogProperties(busy = action != null),
        title = { Text(stringResource(if (currentInvite != null) R.string.devices_qr_review else R.string.devices_scan_pc)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    currentInvite != null -> {
                        Text(stringResource(R.string.devices_qr_target, currentInvite.address, currentInvite.port))
                        HostMessage(R.string.devices_qr_fingerprint, currentInvite.fingerprint)
                        OutlinedTextField(name, { name = it }, enabled = action == null, singleLine = true,
                            label = { Text(stringResource(R.string.devices_qr_name)) }, modifier = Modifier.fillMaxWidth())
                        Text(stringResource(R.string.host_services), style = MaterialTheme.typography.titleSmall)
                        profiles.forEach { Text(it.effectiveName()) }
                        HostMessage(R.string.devices_qr_service_scope)
                        if (!hasModel) {
                            HostMessage(R.string.devices_qr_no_services)
                            HostDialogButton(R.string.host_open_providers, onOpenProviders, enabled = action == null)
                        }
                        if (action == null && issue == null) HostDialogButton(R.string.devices_qr_rescan, ::scanAgain)
                    }
                    currentPending != null -> {
                        Text(currentPending.name, style = MaterialTheme.typography.titleMedium)
                        if (issue == null || issue == PairIssue.RECEIPT || issue == PairIssue.OFFLINE) {
                            HostMessage(R.string.devices_qr_receipt)
                        }
                    }
                }
                Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                    if (busy) HostProgress(if (currentAction == PairAction.RESUME) R.string.devices_qr_checking else R.string.devices_qr_connecting)
                    issue?.takeUnless { it == PairIssue.RECEIPT && currentPending != null }?.let { HostMessage(it.label, error = true) }
                }
            }
        },
        confirmButton = {
            when {
                action != null || issue == PairIssue.IDENTITY || issue == PairIssue.ALREADY_PAIRED -> Unit
                issue in setOf(PairIssue.INVALID_QR, PairIssue.WRONG_DEVICE, PairIssue.EXPIRED) ->
                    Button(onClick = ::scanAgain) { Text(stringResource(R.string.devices_qr_rescan)) }
                currentInvite != null -> Button(onClick = { reviewedProfiles = profiles; action = PairAction.ENROLL },
                    enabled = name.isNotBlank() && hasModel) {
                    Text(stringResource(if (issue == PairIssue.OFFLINE) R.string.devices_qr_retry else R.string.devices_qr_confirm))
                }
                currentPending?.lanAddress != null -> Button(onClick = { action = PairAction.RESUME }) {
                    Text(stringResource(R.string.devices_qr_resume))
                }
                else -> Unit
            }
        },
        dismissButton = { HostDialogButton(R.string.host_close, onDismiss, enabled = action == null) },
    )
}

@Composable
private fun LanScannerDialog(onDismiss: () -> Unit, onRead: (String) -> Unit) {
    val context = LocalContext.current
    val permission = Manifest.permission.CAMERA
    fun cameraAllowed() = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    val hasCamera = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA)
    var granted by remember(context) { mutableStateOf(cameraAllowed()) }
    var denied by remember { mutableStateOf(false) }
    var cameraFailed by remember { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        granted = allowed
        denied = !allowed
    }
    LifecycleResumeEffect(context) {
        granted = cameraAllowed()
        onPauseOrDispose { }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = pairDialogProperties(),
        title = { Text(stringResource(R.string.devices_scan_pc)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HostMessage(when {
                    !hasCamera -> R.string.devices_camera_missing
                    cameraFailed -> R.string.devices_camera_failed
                    granted -> R.string.devices_qr_camera_aim
                    denied -> R.string.devices_camera_denied
                    else -> R.string.devices_camera_reason
                }, error = cameraFailed || denied && !granted)
                if (hasCamera && granted && !cameraFailed) {
                    LanQrCamera(Modifier.fillMaxWidth().height(260.dp).background(Color.Black),
                        onRead = onRead, onError = { cameraFailed = true })
                }
            }
        },
        confirmButton = {
            when {
                hasCamera && !granted && denied -> Button(onClick = {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null)))
                }) { Text(stringResource(R.string.devices_lan_settings)) }
                hasCamera && !granted -> Button(onClick = { request.launch(permission) }) {
                    Text(stringResource(R.string.devices_camera_allow))
                }
                hasCamera && cameraFailed -> Button(onClick = { cameraFailed = false }) {
                    Text(stringResource(R.string.devices_qr_retry))
                }
            }
        },
        dismissButton = { HostDialogButton(R.string.devices_cancel, onDismiss) },
    )
}

private fun pairDialogProperties(busy: Boolean = false) = DialogProperties(
    dismissOnBackPress = !busy, dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn,
)
