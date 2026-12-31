package com.henry.dalapp.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.string
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.JsonObject

private enum class Leave { Close, Reconnect }

@Composable
private fun TerminalDisplay(terminal: TerminalSession, account: String, modifier: Modifier) {
    val scroll = rememberScrollState()
    LaunchedEffect(scroll) {
        var previous = 0
        snapshotFlow { scroll.maxValue }.collect { bottom ->
            if (!scroll.isScrollInProgress && scroll.value >= previous) scroll.scrollTo(bottom)
            previous = bottom
        }
    }
    Column(modifier.fillMaxWidth().padding(horizontal = DalappSpacing.Page)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(account, Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                style = MaterialTheme.typography.labelLarge, maxLines = 1)
            Text(stringResource(terminal.status.label), style = MaterialTheme.typography.labelMedium,
                color = if (terminal.status == TerminalSession.Status.Connected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (terminal.status == TerminalSession.Status.Connecting) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
        }
        if (terminal.issue != 0) {
            Text(stringResource(terminal.issue), Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium)
        }
        if (terminal.recovered && terminal.active) {
            Text(stringResource(R.string.terminal_local_recovered),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        Box(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(vertical = 12.dp)) {
            if (terminal.output.isEmpty() && terminal.status == TerminalSession.Status.Connected) {
                Text(stringResource(R.string.terminal_waiting), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else SelectionContainer {
                Text(terminal.output, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun TerminalInput(terminal: TerminalSession) {
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TerminalKey(stringResource(R.string.terminal_ctrl_c), terminal.ready) { terminal.shortcut("\u0003") }
            TerminalKey(stringResource(R.string.terminal_tab), terminal.ready) { terminal.shortcut("\t") }
            for (command in listOf("pwd", "ls -la")) {
                TerminalKey(command, terminal.ready) { terminal.shortcut(command + "\n") }
            }
            TerminalKey(stringResource(R.string.terminal_clear), terminal.output.isNotEmpty(), terminal::clear)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                terminal.draft, terminal::edit, Modifier.weight(1f),
                placeholder = { Text(stringResource(R.string.terminal_input)) },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { terminal.submit() }),
                shape = MaterialTheme.shapes.large,
            )
            DalappIconButton(Icons.AutoMirrored.Rounded.Send, stringResource(R.string.terminal_send),
                terminal::submit, enabled = terminal.ready && terminal.draft.isNotBlank())
        }
    }
}

@Composable
private fun TerminalKey(label: String, enabled: Boolean, click: () -> Unit) {
    FilledTonalButton(click, enabled = enabled, shape = MaterialTheme.shapes.medium,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
        Text(label, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun SshTerminal(devices: DeviceList, account: JsonObject, close: () -> Unit) {
    val context = LocalContext.current
    val terminal = remember(devices, account) {
        TerminalSession(devices, account) { folder ->
            android.widget.Toast.makeText(context, context.getString(R.string.terminal_local_copy, folder),
                android.widget.Toast.LENGTH_LONG).show()
        }
    }
    var leaving by remember { mutableStateOf<Leave?>(null) }
    fun back() {
        if (terminal.active || terminal.draft.isNotEmpty()) leaving = Leave.Close else close()
    }
    LaunchedEffect(terminal) { terminal.run(close) }
    BackHandler { back() }
    SubPageScaffold(stringResource(if (terminal.local) R.string.terminal_local else R.string.devices_terminal), ::back, actions = {
        DalappIconButton(Icons.Rounded.Refresh, stringResource(R.string.terminal_reconnect), {
            if (terminal.active) leaving = Leave.Reconnect else terminal.reconnect()
        }, enabled = terminal.ready || !terminal.active)
    }) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).imePadding()) {
            TerminalDisplay(terminal, account.string("id"), Modifier.weight(1f))
            TerminalInput(terminal)
        }
    }
    leaving?.let { action ->
        val reconnect = action == Leave.Reconnect
        AlertDialog(
            onDismissRequest = { leaving = null },
            title = { Text(stringResource(if (reconnect) R.string.terminal_confirm_reconnect else R.string.terminal_confirm_close)) },
            text = {
                DalappDialogBody {
                    if (terminal.active) Text(stringResource(if (terminal.local) R.string.terminal_local_close
                        else R.string.terminal_disconnect_note))
                    if (!reconnect && terminal.draft.isNotEmpty()) Text(stringResource(R.string.terminal_discard))
                }
            },
            confirmButton = {
                TextButton({
                    leaving = null
                    if (reconnect) terminal.reconnect() else terminal.leave()
                }) { Text(stringResource(if (reconnect) R.string.terminal_reconnect else R.string.terminal_leave)) }
            },
            dismissButton = {
                TextButton({ leaving = null }) { Text(stringResource(R.string.terminal_stay)) }
            }
        )
    }
}
