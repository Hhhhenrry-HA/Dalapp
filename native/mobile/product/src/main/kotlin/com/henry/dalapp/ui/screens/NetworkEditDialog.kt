package com.henry.dalapp.ui.screens

import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.WireNetworkPanelNode
import com.henry.dalapp.contract.resident.WireNetworkPanelSource
import com.henry.dalapp.network.*
import com.henry.dalapp.ui.components.DalappDialogBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class NetworkEditTarget(val source: WireNetworkPanelSource, val node: WireNetworkPanelNode? = null)

@Composable
internal fun NetworkEditDialog(network: NetworkPageBinding.Actions, target: NetworkEditTarget, dismiss: () -> Unit, saved: () -> Unit) {
    val (source, node) = target
    val copy = node?.copy_on_edit == true
    val originalName = node?.name ?: source.name
    val initialName = if (copy) stringResource(R.string.network_edit_copy_name, originalName.take(250)) else originalName
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // Draft credentials intentionally never enter saved instance state.
    var name by remember { mutableStateOf(initialName) }
    var url by remember { mutableStateOf(source.secret.orEmpty()) }
    var useLink by remember { mutableStateOf(false) }
    var link by remember { mutableStateOf("") }
    var changes by remember { mutableStateOf(emptyMap<NodeField, String>()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val changedConnection = when {
        node == null -> url.trim() != source.secret.orEmpty()
        useLink -> link.isNotBlank()
        else -> changes.isNotEmpty()
    }
    val valid = name.isNotBlank() && (!useLink || link.isNotBlank()) &&
        (node != null || !source.subscription || url.isNotBlank())
    fun save() {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                if (node != null) network.editNode(node, name, changes, link.takeIf { useLink })
                else network.editSource(source, name, url.takeIf { source.subscription })
                saved()
                Toast.makeText(context, if (copy) R.string.network_edit_copied else R.string.network_edit_saved, Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: context.getString(R.string.network_action_failed)
            } finally { busy = false }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = {
            androidx.compose.foundation.layout.Column {
                Text(stringResource(when {
                    node != null -> R.string.network_edit_node
                    source.subscription -> R.string.network_edit_subscription
                    else -> R.string.network_edit_source
                }))
                error?.let {
                    Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        text = {
            DalappDialogBody {
                val note = when {
                    copy -> R.string.network_edit_copy_note
                    node == null && !source.subscription -> R.string.network_edit_group_note
                    node == null -> R.string.network_edit_url_note
                    node.active -> R.string.network_edit_active
                    else -> null
                }
                if (note != null) Text(stringResource(note), style = MaterialTheme.typography.bodyMedium)
                EditField(R.string.network_edit_label, name, busy, maxLength = 256) { name = it; error = null }
                if (node == null) {
                    if (source.subscription) EditField(R.string.network_edit_url, url, busy, secret = true) { url = it; error = null }
                } else {
                    TextButton(enabled = !busy, onClick = { useLink = !useLink; error = null }) {
                        Text(stringResource(if (useLink) R.string.network_edit_fields else R.string.network_edit_link))
                    }
                    if (useLink) {
                        EditField(R.string.network_edit_link_label, link, busy, secret = true) { link = it; error = null }
                    } else {
                        for (field in NodeField.entries) if (field.name in node.secret) key(field) {
                            val original = node.secret.getValue(field.name)
                            EditField(field.label, changes[field] ?: original, busy, field.secret, number = field == NodeField.PORT) {
                                changes = if (it == original) changes - field else changes + (field to it)
                                error = null
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && valid && (copy || changedConnection || name.trim() != originalName), onClick = ::save) {
                Text(stringResource(if (copy) R.string.network_edit_copy else R.string.network_edit_save))
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = dismiss) { Text(stringResource(R.string.network_cancel)) } },
    )
}

@Composable
private fun EditField(
    label: Int, value: String, busy: Boolean, secret: Boolean = false, number: Boolean = false,
    maxLength: Int = MAX_NETWORK_INPUT_CHARS, onChange: (String) -> Unit,
) {
    val title = stringResource(label)
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value, onValueChange = { if (it.length <= maxLength) onChange(it) },
        modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !busy, label = { Text(title) },
        visualTransformation = if (secret && !visible) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = when {
            secret -> KeyboardType.Password
            number -> KeyboardType.Number
            else -> KeyboardType.Text
        }),
        trailingIcon = if (!secret) null else { {
            IconButton(enabled = !busy, onClick = { visible = !visible }) {
                Icon(if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    stringResource(if (visible) R.string.network_edit_hide else R.string.network_edit_show, title))
            }
        } },
    )
}

private val NodeField.label: Int get() = when (this) {
    NodeField.SERVER -> R.string.network_edit_server
    NodeField.PORT -> R.string.network_edit_port
    NodeField.USERNAME -> R.string.network_edit_username
    NodeField.PASSWORD -> R.string.network_edit_password
    NodeField.UUID -> R.string.network_edit_uuid
    NodeField.TOKEN -> R.string.network_edit_token
    NodeField.CIPHER -> R.string.network_edit_cipher
    NodeField.SNI, NodeField.SERVER_NAME -> R.string.network_edit_sni
    NodeField.FLOW -> R.string.network_edit_flow
    NodeField.FINGERPRINT -> R.string.network_edit_fp
    NodeField.PUBLIC_KEY -> R.string.network_edit_public_key
    NodeField.SHORT_ID -> R.string.network_edit_short_id
    NodeField.WS_PATH -> R.string.network_edit_path
    NodeField.GRPC_SERVICE -> R.string.network_edit_service
    NodeField.OBFS_PASSWORD -> R.string.network_edit_obfs
}
