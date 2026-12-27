package com.henry.dalapp.feature.environment

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.identityMarker
import com.henry.dalapp.host.*
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.HostFleet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The sheet owns every pending secret and form. A refresh only reads; a lost mutation reply never
 * causes a second invitation or decision. A new applicant invalidates the whole review. */
@Composable
internal fun ClientDirectoryDialog(fleet: HostFleet, device: HostDevice, onDismiss: () -> Unit) {
    val endpoint = if (device.isLan) device.familyEndpoint else {
        val endpoints by fleet.vpsClientEndpoints.collectAsStateWithLifecycle()
        endpoints[device.sshId]?.takeIf { it.serverId == device.serverId }
    }
    val forwardVps: (suspend (String) -> ClientDirectoryView)? = if (device.isLan) null else { application ->
        fleet.manageClient(device, ClientActions.VPS_APPLY, vpsEndpoint = endpoint, application = application)
    }
    key(device.serverId, endpoint) {
        ClientReviewDialog(device.name, device.assistants.associate { it.id to it.name }, endpoint,
            device.hasCurrentRoster, files = true, networkAvailable = device.isLan, onDismiss = onDismiss,
            forwardVps = forwardVps) { action, item, grant ->
            fleet.manageClient(device, action, item, grant, vpsEndpoint = endpoint)
        }
    }
}

@Composable
internal fun ClientReviewDialog(
    label: String, assistants: Map<String, String>, endpoint: FamilyEndpoint?, hasCurrentRoster: Boolean,
    files: Boolean, networkAvailable: Boolean, onDismiss: () -> Unit,
    forwardVps: (suspend (String) -> ClientDirectoryView)? = null,
    manage: suspend (String, String, ClientGrant?) -> ClientDirectoryView,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var view by remember { mutableStateOf<ClientDirectoryView?>(null) }
    var deadline by remember { mutableLongStateOf(0L) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<Int?>(null) }
    var notice by remember { mutableStateOf<Int?>(null) }
    var revoke by remember { mutableStateOf<ClientGrant?>(null) }
    val secure = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
    val vps = forwardVps != null

    fun update(error: Int, success: Int? = null, read: Boolean = false,
        operation: suspend () -> ClientDirectoryView) {
        if (busy) return
        busy = true
        failure = null
        if (!read) notice = null
        scope.launch {
            try {
                val before = SystemClock.elapsedRealtime()
                val result = operation()
                val expired = read && view?.pendingId != null && result.pendingId == null
                now = SystemClock.elapsedRealtime()
                deadline = before + result.secondsRemaining.coerceIn(0, 120) * 1_000L
                view = result
                if (vps && (result.vpsAccess == null || result.vpsAccess == VpsAccess.CHECK ||
                        (read || success == R.string.host_client_granted) && result.vpsAccess != VpsAccess.READY)) notice = null
                else if (expired) notice = R.string.host_client_stale
                else if (!read) notice = success
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) {
                val badApplication = when ((e as? HostFailure)?.code) {
                    "VPS_APPLICATION_INVALID" -> R.string.host_client_vps_invalid_application
                    "VPS_APPLICATION_MISMATCH" -> R.string.host_client_vps_wrong_application
                    else -> null
                }
                if (badApplication == null) {
                    // Keep previously listed VPS identities revocable, without trusting pending claims or access status.
                    view = if (vps) view?.copy(invitation = null, applicant = null, secondsRemaining = 0,
                        vpsAccess = VpsAccess.CHECK, vpsBinding = null) else null
                    notice = null
                }
                failure = badApplication ?: error
            } finally { busy = false }
        }
    }
    fun refresh() = update(R.string.host_clients_refresh_failed, read = true) { manage(ClientActions.DIRECTORY, "", null) }
    LaunchedEffect(Unit) { refresh() }
    val current = view
    val pending = current?.pendingId
    LaunchedEffect(pending, networkAvailable) {
        if (pending == null) return@LaunchedEffect
        while (true) {
            delay(1_000)
            now = SystemClock.elapsedRealtime()
            if (networkAvailable && view?.pendingId == pending && !busy) refresh()
            if (!networkAvailable && now >= deadline) break
        }
    }
    val seconds = ((deadline - now + 999) / 1_000).coerceIn(0, 120).toInt()
    val applicant = current?.applicant
    val names = remember(assistants) { assistants.mapValues { (id, name) ->
        val ids = assistants.filterValues { it == name }.keys.toList()
        identityMarker(id, ids)?.let { "$name · $it" } ?: name
    } }
    val ready = !vps || current?.vpsAccess == VpsAccess.READY
    val mayOffer = ready && endpoint != null && hasCurrentRoster && names.isNotEmpty()
    val pendingMatches = !vps || endpoint?.vpsBinding?.let { it == current?.vpsBinding } == true
    AlertDialog(
        properties = secure,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.host_clients)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label, style = MaterialTheme.typography.titleMedium)
                failure?.let { HostMessage(it, error = true) }
                notice?.let { HostMessage(it) }
                if (current == null && busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (vps) {
                    HostMessage(R.string.host_clients_vps_note)
                    when (current?.vpsAccess ?: VpsAccess.DISABLED) {
                        VpsAccess.DISABLED -> if (current != null) HostMessage(R.string.host_clients_vps_disabled)
                        VpsAccess.CHECK -> HostMessage(R.string.host_clients_vps_check)
                        VpsAccess.READY -> when {
                            endpoint == null || pending != null && !pendingMatches -> HostMessage(R.string.host_client_vps_endpoint_changed)
                            !mayOffer -> HostMessage(R.string.host_clients_no_invite)
                            else -> Unit
                        }
                    }
                } else if (!mayOffer) HostMessage(R.string.host_clients_no_invite)
                if (pending != null) {
                    if (!vps || seconds > 0) HostMessage(R.string.host_client_invite_expires, seconds)
                    else HostMessage(R.string.host_client_vps_expired)
                    current.invitation?.let { invitation ->
                        if (endpoint != null && seconds > 0 && ready && pendingMatches &&
                            (!vps || invitation.vpsBinding == current.vpsBinding)) {
                            HostMessage(if (vps) R.string.host_client_vps_invite_instructions else R.string.host_client_invite_instructions)
                            HostDialogButton(R.string.host_client_copy_invite, {
                                if (SystemClock.elapsedRealtime() < deadline) {
                                    notice = try {
                                        copySensitive(context, FamilyInvite(endpoint, invitation).encode())
                                        if (vps) R.string.host_client_vps_copied else R.string.host_client_copied
                                    } catch (_: RuntimeException) { R.string.host_client_copy_failed }
                                }
                            }, enabled = !vps || !busy)
                            if (forwardVps != null) key(invitation.id) {
                                VpsApplicationTransfer(!busy, onPasted = { pasted ->
                                    notice = null
                                    failure = if (pasted) null else R.string.host_client_vps_paste_failed
                                }) { application ->
                                    if (SystemClock.elapsedRealtime() < deadline) {
                                        update(R.string.host_client_vps_transfer_failed) { forwardVps(application) }
                                    } else now = SystemClock.elapsedRealtime()
                                }
                            }
                        }
                    }
                    if (applicant != null && seconds > 0 && ready && pendingMatches) {
                        key(applicant, names) {
                            ReviewApplicant(applicant, names, !busy && hasCurrentRoster, files, vps) { grant ->
                                if (SystemClock.elapsedRealtime() < deadline) {
                                    update(R.string.host_client_stale, R.string.host_client_granted) {
                                        manage(ClientActions.CONFIRM, endpoint?.vpsBinding.orEmpty(), grant)
                                    }
                                } else if (vps) now = SystemClock.elapsedRealtime()
                            }
                        }
                    }
                    HostDialogButton(if (applicant == null) R.string.host_client_cancel_invite else R.string.host_client_decline, {
                        update(R.string.host_client_stale, R.string.host_client_cancelled) { manage(ClientActions.CANCEL, pending, null) }
                    }, enabled = !busy, danger = true)
                } else if (current != null && mayOffer) {
                    HostDialogButton(R.string.host_client_new_invite, {
                        update(R.string.host_client_invite_failed) {
                            if (vps) manage(ClientActions.VPS_INVITE, requireNotNull(endpoint?.vpsBinding), null)
                            else manage(ClientActions.INVITE, "", null)
                        }
                    }, enabled = !busy)
                }
                if ((!vps || current?.vpsAccess == VpsAccess.READY || current?.vpsAccess == VpsAccess.DISABLED) &&
                    current?.clients?.isEmpty() == true) HostMessage(R.string.host_clients_empty)
                current?.clients?.forEach { client ->
                    HorizontalDivider()
                    Text(client.name, style = MaterialTheme.typography.titleSmall)
                    Text(clientCheckCode(client.fingerprint))
                    client.assistants.forEach { (id, rights) ->
                        // A delegation link cannot read the conversation; it only hands over tasks.
                        val permissions = if (client.delegation) listOf(stringResource(R.string.host_client_delegation)) else buildList {
                            add(stringResource(R.string.host_client_read))
                            if (rights.textOnly) add(stringResource(R.string.host_client_text_only))
                            if (!vps && rights.send) add(stringResource(R.string.host_client_send))
                            if (!vps && rights.approve) add(stringResource(R.string.host_client_approve))
                            if (rights.stop) add(stringResource(R.string.host_client_stop))
                            if (rights.files) add(stringResource(if (vps) R.string.host_client_vps_files else R.string.host_client_files))
                        }
                        Text("${names[id] ?: id} · ${permissions.joinToString(" / ")}", style = MaterialTheme.typography.bodySmall)
                    }
                    HostDialogButton(R.string.host_client_revoke, { revoke = client }, enabled = !busy, danger = true)
                }
            }
        },
        confirmButton = { HostDialogButton(R.string.host_client_refresh, ::refresh, enabled = !busy) },
        dismissButton = { HostDialogButton(R.string.host_close, onDismiss) },
    )
    revoke?.let { target ->
        AlertDialog(
            properties = secure,
            onDismissRequest = { revoke = null },
            title = { Text(stringResource(R.string.host_client_revoke)) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(target.name)
                Text(clientCheckCode(target.fingerprint))
                HostMessage(R.string.host_client_revoke_scope)
            } },
            confirmButton = { HostDialogButton(R.string.host_client_revoke, {
                revoke = null
                update(R.string.host_client_revoke_failed, R.string.host_client_revoked) { manage(ClientActions.REVOKE, target.id, null) }
            }, enabled = !busy && current?.clients?.contains(target) == true, danger = true) },
            dismissButton = { HostDialogButton(R.string.host_cancel, { revoke = null }) },
        )
    }
}

// Claiming hides the invitation secret, but the applicant retains the same id for cancel/confirm.
private val ClientDirectoryView.pendingId get() = invitation?.id ?: applicant?.id

@Composable
private fun VpsApplicationTransfer(enabled: Boolean, onPasted: (Boolean) -> Unit, forward: (String) -> Unit) {
    val context = LocalContext.current
    var application by remember { mutableStateOf<String?>(null) }
    HostDialogButton(R.string.host_client_vps_paste, {
        application = try {
            val clip = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
            clip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString()?.takeIf { it.isNotBlank() }
        } catch (_: RuntimeException) { null }
        onPasted(application != null)
    }, enabled = enabled)
    application?.let { text ->
        HostMessage(R.string.host_client_vps_pasted)
        HostDialogButton(R.string.host_client_vps_transfer, { forward(text) }, enabled = enabled)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReviewApplicant(
    person: ClientApplicant, names: Map<String, String>, enabled: Boolean, files: Boolean, vps: Boolean,
    confirm: (ClientGrant) -> Unit,
) {
    var selected by remember { mutableStateOf<Map<String, ClientRights>>(emptyMap()) }
    var checked by remember { mutableStateOf(false) }
    Text(stringResource(R.string.host_client_request_title, person.name), style = MaterialTheme.typography.titleSmall)
    Text(stringResource(R.string.host_client_check_code, clientCheckCode(person.fingerprint)))
    FilterChip(selected = checked, onClick = { checked = !checked },
        label = { Text(stringResource(R.string.host_client_check_code_confirmed)) })
    HostMessage(if (vps) R.string.host_client_vps_permissions else R.string.host_client_request_privacy)
    names.forEach { (id, name) ->
        val rights = selected[id]
        fun set(next: ClientRights) { selected = selected + (id to next) }
        FilterChip(selected = rights != null, onClick = {
            if (rights == null) set(ClientRights()) else selected = selected - id
        }, label = { Text(name) })
        if (rights != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (vps) {
                FilterChip(rights.textOnly, { set(rights.copy(textOnly = !rights.textOnly)) }, { Text(stringResource(R.string.host_client_text_only)) })
            } else {
                FilterChip(rights.send, { set(rights.copy(send = !rights.send)) }, { Text(stringResource(R.string.host_client_send)) })
                FilterChip(rights.approve, { set(rights.copy(approve = !rights.approve)) }, { Text(stringResource(R.string.host_client_approve)) })
            }
            FilterChip(rights.stop, { set(rights.copy(stop = !rights.stop)) }, { Text(stringResource(R.string.host_client_stop)) })
            if (files) FilterChip(rights.files, { set(rights.copy(files = !rights.files)) }, {
                Text(stringResource(if (vps) R.string.host_client_vps_files else R.string.host_client_files))
            })
        }
    }
    if (!vps) HostMessage(if (files) R.string.host_client_confirm_effect else R.string.phone_home_approval)
    HostDialogButton(R.string.host_client_confirm, {
        confirm(ClientGrant(person.id, person.name, person.fingerprint, selected))
    }, enabled = enabled && checked && selected.isNotEmpty())
}

internal fun copySensitive(context: Context, text: String) {
    val clip = ClipData.newPlainText("Dalapp", text)
    clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
}
