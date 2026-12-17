package com.henry.dalapp

import android.content.ClipboardManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DeviceEditor(
    action: DeviceDialog, devices: List<WebDevice>, busy: Boolean, dismiss: () -> Unit,
    onOpen: (WebDevice, WebLaunch) -> Unit, onRename: (WebDevice, String) -> Unit, onRemove: (WebDevice) -> Unit,
) {
    if (action is DeviceDialog.Replace) {
        AlertDialog(onDismissRequest = dismiss,
            title = { Text(stringResource(R.string.web_replace_title, action.device.name)) },
            text = { Text(stringResource(R.string.web_replace_note, action.evictedName)) },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { onOpen(action.device, action.launch) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.web_open))
                }
            },
            dismissButton = {
                TextButton(onClick = dismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.web_cancel)) }
            })
        return
    }
    if (action is DeviceDialog.Remove) {
        AlertDialog(onDismissRequest = dismiss,
            title = { Text(stringResource(R.string.web_confirm, action.device.name)) },
            text = { Text(stringResource(R.string.web_remove_note)) },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { onRemove(action.device) }) {
                    Text(stringResource(R.string.web_remove), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.web_cancel)) } })
        return
    }
    val rename = (action as? DeviceDialog.Rename)?.device
    val login = (action as? DeviceDialog.Login)?.device
    val context = LocalContext.current
    var name by remember { mutableStateOf(rename?.name.orEmpty()) }
    var address by remember { mutableStateOf("") }
    var emptyClip by remember { mutableStateOf(false) }
    val launch = remember(address) { WebLaunch.parse(address) }
    val existing = devices.find { it.root == launch?.root }
    val invalidName = (rename != null || name.isNotBlank()) && !validDeviceName(name.trim())
    val error = when {
        emptyClip -> stringResource(R.string.web_clip_empty)
        address.isBlank() -> null
        launch == null -> stringResource(R.string.web_invalid)
        login != null && launch.root != login.root -> stringResource(R.string.web_mismatch, login.name)
        login != null && !launch.hasToken -> stringResource(R.string.web_token_required)
        else -> null
    }
    val enabled = !busy && when {
        rename != null -> !invalidName && name.trim() != rename.name
        else -> launch != null && error == null && (existing != null || !invalidName)
    }
    fun submit() {
        if (!enabled) return
        if (rename != null) onRename(rename, name.trim())
        else if (launch != null) onOpen(existing ?: WebDevice(name.trim().ifEmpty { launch.label }, launch.root), launch)
    }
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Column(Modifier.widthIn(max = 600.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(when {
                rename != null -> R.string.web_rename
                login != null -> R.string.web_login
                else -> R.string.web_sign_in_dsh
            }), style = MaterialTheme.typography.headlineSmall)
            (login ?: rename)?.let { Text(it.root, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (login != null) {
                Text(stringResource(R.string.web_login_reload_note), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (rename == null) {
                Text(stringResource(R.string.web_first_setup), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (rename == null) {
                val hideAddress = '?' in address || '@' in address || '#' in address
                val addressHint = error ?: when {
                    existing != null && login == null -> stringResource(R.string.web_existing, existing.name)
                    launch != null && hideAddress -> launch.root
                    login != null && address.isBlank() -> stringResource(R.string.web_token_required)
                    else -> null
                }
                OutlinedTextField(value = address, onValueChange = { address = it; emptyClip = false },
                    modifier = Modifier.fillMaxWidth(), singleLine = true, shape = MaterialTheme.shapes.large,
                    label = { Text(stringResource(if (login == null) R.string.web_address else R.string.web_login_link)) },
                    isError = error != null,
                    supportingText = if (addressHint != null) { { Text(addressHint) } } else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password,
                        imeAction = if (login != null || existing != null) ImeAction.Done else ImeAction.Next),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    visualTransformation = if (hideAddress) PasswordVisualTransformation() else VisualTransformation.None,
                    trailingIcon = {
                        if (address.isEmpty()) TextButton(onClick = {
                            val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
                            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                            emptyClip = text.isBlank()
                            address = text
                        }) { Text(stringResource(R.string.web_paste)) }
                        else IconButton(onClick = { address = ""; emptyClip = false }) {
                            Icon(Icons.Rounded.Close, stringResource(R.string.web_clear))
                        }
                    })
                if (launch?.root?.startsWith("http://") == true) {
                    Text(stringResource(R.string.web_lan_http), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (login == null && existing == null) {
                OutlinedTextField(value = name, onValueChange = { name = it }, modifier = Modifier.fillMaxWidth(),
                    singleLine = true, shape = MaterialTheme.shapes.large, isError = invalidName,
                    label = { Text(stringResource(if (rename == null) R.string.web_name_optional else R.string.web_name)) },
                    placeholder = { Text(launch?.label ?: stringResource(R.string.web_example)) },
                    supportingText = if (invalidName) { { Text(stringResource(R.string.web_name_error)) } } else null,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { submit() }))
            }
            Button(onClick = ::submit, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)) {
                Text(stringResource(when {
                    rename != null -> R.string.web_save
                    login != null -> R.string.web_login
                    existing != null -> R.string.web_open
                    else -> R.string.web_connect
                }))
            }
        }
    }
}
