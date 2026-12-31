package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.storage.Unresolved
import java.util.concurrent.atomic.AtomicBoolean

/** Leaving the dialog invalidates even a click waiting for the resident lock. */
@Composable
internal fun InFocusedWindow(content: @Composable (() -> Boolean) -> Unit) {
    val window = LocalWindowInfo.current
    if (window.isWindowFocused) {
        val live = remember(window) { AtomicBoolean(true) }
        DisposableEffect(live) { onDispose { live.set(false) } }
        content { live.get() && window.isWindowFocused }
    }
}

@Composable
internal fun ReceiptDialog(
    action: Unresolved,
    title: String,
    busy: Boolean,
    error: Int?,
    end: ((Unresolved, () -> Boolean) -> Unit)? = null,
    record: (String, () -> Boolean) -> Unit,
) {
    var open by remember(action) { mutableStateOf(false) }
    var ending by remember(action) { mutableStateOf(false) }
    Row {
        TextButton({ open = true }, enabled = !busy) { Text(stringResource(R.string.resident_check_receipt)) }
        if (action.canEnd && end != null) {
            FilledTonalButton({ ending = true }, enabled = !busy) {
                Text(stringResource(R.string.resident_end_unconfirmed))
            }
        }
    }
    if (ending && action.canEnd && end != null) key(action) {
        AlertDialog(
            onDismissRequest = { ending = false },
            title = { Text(stringResource(R.string.resident_end_unconfirmed)) },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    Text(action.question, maxLines = 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Text(stringResource(R.string.resident_end_unconfirmed_detail))
                    error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                InFocusedWindow { focused ->
                    Button({ end(action, focused) }, enabled = !busy) {
                        Text(stringResource(R.string.resident_end_keep_record))
                    }
                }
            },
            dismissButton = {
                TextButton({ ending = false }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
    if (open) key(action) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { open = false }) {
            InFocusedWindow { focused ->
                var receipt by remember { mutableStateOf("") }
                Surface(shape = MaterialTheme.shapes.extraLarge) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(title, style = MaterialTheme.typography.titleLarge)
                        if (action.forwarded) Text(stringResource(R.string.resident_forward))
                        SelectionContainer { Text(action.question) }
                        HorizontalDivider()
                        Text(
                            stringResource(
                                when {
                                    action.summary -> R.string.resident_summary_receipt
                                    action.call != null -> R.string.resident_tool_receipt
                                    else -> R.string.resident_model_receipt
                                }
                            )
                        )
                        SelectionContainer { Text(listOfNotNull(action.call, action.id).joinToString("\n")) }
                        OutlinedTextField(
                            receipt,
                            { receipt = it },
                            singleLine = true,
                            label = { Text(stringResource(R.string.resident_receipt)) }
                        )
                        error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                        Row {
                            TextButton({ open = false }) { Text(stringResource(android.R.string.cancel)) }
                            Button(
                                { record(receipt, focused) },
                                enabled = !busy && receipt.isNotBlank()
                            ) {
                                Text(stringResource(R.string.resident_record_receipt))
                            }
                        }
                    }
                }
            }
        }
    }
}
