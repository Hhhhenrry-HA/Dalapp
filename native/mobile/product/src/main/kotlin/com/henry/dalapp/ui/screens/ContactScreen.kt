package com.henry.dalapp.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.navigation.Route

@Composable
internal fun ContactScreen(
    row: InboxRow, inbox: Inbox, onBack: () -> Unit, onOpen: (String) -> Unit, onNavigate: (Route) -> Unit,
    onDelete: () -> Unit, canDelete: Boolean, onDeleteHistory: () -> Unit,
) {
    val id = row.key
    val colors = MaterialTheme.colorScheme
    val phone = !row.group
    var confirm by remember(id, row.name, row.history_epoch) { mutableStateOf(false) }
    var clear by remember(id, row.name, row.history_epoch, canDelete) { mutableStateOf(false) }
    SubPageScaffold(stringResource(R.string.home_contact), onBack) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxHeight().padding(padding).verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                EditableChatPhoto(row, inbox)
                Text(stringResource(R.string.resident_local), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            Button(onClick = { onOpen(id) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.home_start_chat))
            }
            PreferenceBlock {
                LinkRow(Icons.Rounded.Person, R.string.home_persona) { onNavigate(Route.Persona(id)) }
                LinkRow(Icons.Rounded.Psychology, R.string.home_private_memory) { onNavigate(Route.PrivateMemory(id)) }
                LinkRow(Icons.Rounded.Search, R.string.home_search_history) { onNavigate(Route.Search(id)) }
                if (phone) {
                    LinkRow(Icons.Rounded.Tune, R.string.home_models) { onNavigate(Route.Presets(id)) }
                    LinkRow(Icons.Rounded.Schedule, R.string.home_tasks) { onNavigate(Route.Tasks(assistantId = id)) }
                    LinkRow(Icons.Rounded.FolderOpen, R.string.home_files) { onNavigate(Route.Workspace(id)) }
                }
            }
            PreferenceBlock { ChatPreferences(row, inbox) }
            if (phone) {
                TextButton(onClick = { clear = true }, enabled = canDelete, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error)) {
                    Text(stringResource(R.string.context_clear))
                }
                TextButton(onClick = { confirm = true }, enabled = canDelete, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error)) {
                    Text(stringResource(R.string.assistant_drawer_delete))
                }
                if (!canDelete) Text(stringResource(R.string.assistant_drawer_delete_busy), style = MaterialTheme.typography.bodySmall)
            } else Text(stringResource(R.string.home_vps_details), color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
        }
    }
    if (clear) AlertDialog(onDismissRequest = { clear = false },
        title = { Text(stringResource(R.string.context_clear_title, row.name)) },
        text = { Text(stringResource(R.string.context_clear_body), Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = { clear = false; onDeleteHistory() }, enabled = canDelete) {
            Text(stringResource(R.string.context_clear_confirm), color = colors.error)
        } },
        dismissButton = { TextButton(onClick = { clear = false }) { Text(stringResource(R.string.drawer_cancel)) } })
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.assistant_drawer_delete_title)) },
        text = { Text(stringResource(R.string.assistant_drawer_delete_body, row.name),
            Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = { confirm = false; onDelete() }, enabled = canDelete) {
            Text(stringResource(R.string.assistant_drawer_delete), color = colors.error)
        } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.drawer_cancel)) } })
}

@Composable
private fun EditableChatPhoto(row: InboxRow, inbox: Inbox) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember(row.key) { mutableStateOf(false) }
    var failed by remember(row.key) { mutableStateOf(false) }
    ChatProfileHeader(row.key, row.name, { image ->
        saving = true
        failed = false
        scope.launch {
            try { inbox.actions.avatar(context, row.key, image) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { saving = false }
        }
    }, enabled = !saving && !inbox.loading)
    if (failed) Text(stringResource(R.string.profile_appearance_failed), color = MaterialTheme.colorScheme.error)
}

@Composable
internal fun GroupPreferences(row: InboxRow, inbox: Inbox) {
    Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        EditableChatPhoto(row, inbox)
        Text(stringResource(R.string.home_local_look), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    PreferenceBlock { ChatPreferences(row, inbox) }
}

@Composable
private fun ChatPreferences(row: InboxRow, inbox: Inbox) {
    val id = row.key
    val actions = inbox.actions
    ChatSwitch(R.string.inbox_pin, row.pinned) { pin ->
        actions.pin(id, pin)
    }
    ChatSwitch(R.string.inbox_mute, row.muted, R.string.home_mute_hint) { mute ->
        actions.mute(id, mute)
    }
    if (row.hidden) LinkRow(Icons.Rounded.Forum, R.string.inbox_restore) {
        actions.hide(id, null)
    }
}

@Composable
private fun ChatSwitch(label: Int, value: Boolean, description: Int? = null, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value, role = Role.Switch, onValueChange = change)
        .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(label), style = MaterialTheme.typography.bodyLarge)
            if (description != null) Text(stringResource(description), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = value, onCheckedChange = null)
    }
}
