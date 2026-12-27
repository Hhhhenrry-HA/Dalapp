package com.henry.dalapp.feature.environment

import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.henry.dalapp.host.FamilyInvite
import com.henry.dalapp.host.validClientName
import com.henry.dalapp.storage.FamilyAccess
import kotlinx.coroutines.CancellationException

private class FamilyEnrollment(val invite: FamilyInvite, val label: String, val name: String)

@Composable
internal fun FamilyAddDialog(access: FamilyAccess, onNetworkReady: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    var invite by remember { mutableStateOf<FamilyInvite?>(null) }
    var label by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf<Int?>(null) }
    var requested by remember { mutableStateOf<FamilyEnrollment?>(null) }
    val request = requested
    val endpoint = invite?.endpoint
    if (request != null) {
        val target = request.invite.endpoint
        if (!deviceNetworkReady(target.address, lanDevice = target.isLan, onCancel = { requested = null })) return
        LaunchedEffect(request) {
            onNetworkReady()
            try {
                access.add(request.invite, request.label, request.name)
                invite = null
                onClose()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                // Do not keep an invitation after attempting enrollment or offer to resend it blindly.
                invite = null
                notice = R.string.family_add_failed
            } finally { requested = null }
        }
    }

    val busy = request != null
    val labelInvalid = label.isNotEmpty() && !validClientName(label.trim())
    val nameInvalid = name.isNotEmpty() && !validClientName(name.trim())
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        properties = hostDialogProperties(busy),
        title = { Text(stringResource(R.string.family_add)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HostMessage(R.string.family_paste_help)
                OutlinedButton(onClick = {
                    val raw = try {
                        context.getSystemService(ClipboardManager::class.java)?.primaryClip
                            ?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString()?.trim()
                    } catch (_: RuntimeException) { null }
                    invite = if (raw.isNullOrEmpty()) null else try { FamilyInvite.parse(raw) }
                    catch (_: IllegalArgumentException) { null }
                    notice = when {
                        raw.isNullOrEmpty() -> R.string.family_clipboard_empty
                        invite == null -> R.string.family_invite_invalid
                        else -> null
                    }
                }, enabled = !busy) { Text(stringResource(R.string.family_paste)) }
                notice?.let { HostMessage(it, error = true) }
                if (endpoint != null) {
                    Text(stringResource(R.string.family_target, endpoint.displayAddress()), style = MaterialTheme.typography.titleSmall)
                    HostMessage(if (endpoint.isLan) R.string.family_target_lan else R.string.family_target_remote)
                    OutlinedTextField(
                        value = label, onValueChange = { label = it }, enabled = !busy, singleLine = true,
                        modifier = Modifier.fillMaxWidth(), isError = labelInvalid,
                        label = { Text(stringResource(R.string.family_label)) },
                        supportingText = { Text(stringResource(if (labelInvalid) R.string.family_name_invalid else R.string.family_label_hint)) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    )
                    OutlinedTextField(
                        value = name, onValueChange = { name = it }, enabled = !busy, singleLine = true,
                        modifier = Modifier.fillMaxWidth(), isError = nameInvalid,
                        label = { Text(stringResource(R.string.family_name)) },
                        supportingText = { Text(stringResource(if (nameInvalid) R.string.family_name_invalid else R.string.family_name_hint)) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    )
                }
                if (busy) HostProgress(R.string.family_adding)
            }
        },
        confirmButton = {
            if (endpoint != null) HostDialogButton(
                R.string.family_add_confirm,
                onClick = {
                    val current = invite
                    val deviceLabel = label.trim()
                    val applicantName = name.trim()
                    if (requested == null && current != null && validClientName(deviceLabel) && validClientName(applicantName)) {
                        requested = FamilyEnrollment(current, deviceLabel, applicantName)
                    }
                },
                enabled = !busy && validClientName(label.trim()) && validClientName(name.trim()),
            )
        },
        dismissButton = { HostDialogButton(R.string.family_cancel, onClose, enabled = !busy) },
    )
}
