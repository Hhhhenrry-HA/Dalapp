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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.navigation.Route

@Composable
internal fun MyAvatarEditor(inbox: Inbox) {
    val name = inbox.presentation.selfNickname
    ChatProfileHeader("self", name.ifBlank { stringResource(R.string.home_me) },
        { inbox.actions.avatar("self", it) }, onNicknameChange = inbox.actions::nickname,
        enabled = inbox.presentation.loaded, nickname = name, nicknameError = { draft ->
            if (com.henry.dalapp.storage.ChatPresentationStore.validNickname(draft)) null
            else stringResource(R.string.home_nickname_format, com.henry.dalapp.storage.ChatPresentationStore.MAX_NICKNAME_LENGTH)
        })
    Text(stringResource(R.string.home_local_look), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun ContactScreen(
    row: InboxRow, inbox: Inbox, onBack: () -> Unit, onOpen: (String) -> Unit, onNavigate: (Route) -> Unit,
    onDelete: () -> Unit, canDelete: Boolean,
) {
    val id = row.key
    val colors = MaterialTheme.colorScheme
    val actions = inbox.actions
    val phone = row.target.phone
    var confirm by remember(id) { mutableStateOf(false) }
    SubPageScaffold(stringResource(R.string.home_contact), onBack) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxHeight().padding(padding).verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ChatProfileHeader(id, row.target.displayName, { actions.avatar(id, it) }, enabled = inbox.presentation.loaded)
                Text(row.target.device, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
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
                    LinkRow(Icons.Rounded.FolderOpen, R.string.home_files) { onNavigate(Route.Workspace(id, null)) }
                }
            }
            PreferenceBlock { ChatPreferences(row, inbox) }
            if (phone) {
                TextButton(onClick = { confirm = true }, enabled = canDelete, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error)) {
                    Text(stringResource(R.string.assistant_drawer_delete))
                }
                if (!canDelete) Text(stringResource(R.string.assistant_drawer_delete_busy), style = MaterialTheme.typography.bodySmall)
            } else Text(stringResource(R.string.home_vps_details), color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.assistant_drawer_delete_title)) },
        text = { Text(stringResource(R.string.assistant_drawer_delete_body, row.target.displayName),
            Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = { confirm = false; onDelete() }, enabled = canDelete) {
            Text(stringResource(R.string.assistant_drawer_delete), color = colors.error)
        } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.drawer_cancel)) } })
}

/** Avatar, pin and mute for a group, shown at the top of the group's own settings page. */
@Composable
internal fun GroupPreferences(row: InboxRow, inbox: Inbox) {
    Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ChatProfileHeader(row.key, row.target.displayName, { inbox.actions.avatar(row.key, it) }, enabled = inbox.presentation.loaded)
        Text(stringResource(R.string.home_local_look), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    PreferenceBlock { ChatPreferences(row, inbox) }
}

@Composable
private fun ChatPreferences(row: InboxRow, inbox: Inbox) {
    val id = row.key
    val actions = inbox.actions
    ChatSwitch(R.string.inbox_pin, row.prefs.pinned) { pin ->
        actions.change(id) { it.copy(pinned = pin, hiddenUntilId = if (pin) null else it.hiddenUntilId) }
    }
    ChatSwitch(R.string.inbox_mute, row.prefs.muted, R.string.home_mute_hint) { mute ->
        actions.change(id) { it.copy(muted = mute) }
    }
    if (row.hidden) LinkRow(Icons.Rounded.Forum, R.string.inbox_restore) {
        actions.change(id) { it.copy(hiddenUntilId = null) }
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

@Composable
internal fun ChooseAssistant(friends: List<InboxRow>, choose: (String) -> Unit, dismiss: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.home_phone_target)) }, text = {
        if (friends.isEmpty()) Text(stringResource(R.string.assistant_drawer_empty)) else LazyColumn {
            items(friends, key = { it.key }) { row ->
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { choose(row.key) }
                    .heightIn(min = 56.dp).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ChatAvatar(row.key, row.target.displayName)
                    PrimaryName(row.target.displayName, Modifier.weight(1f))
                }
            }
        }
    }, confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.drawer_cancel)) } })
}

@Composable
internal fun MissingChat(onBack: () -> Unit) {
    SubPageScaffold(stringResource(R.string.home_messages), onBack) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).padding(24.dp), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.home_no_contact))
        }
    }
}

@Composable
internal fun LoadingChat(failed: Boolean, retry: () -> Unit, onBack: () -> Unit) {
    SubPageScaffold(stringResource(R.string.home_messages), onBack) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
            if (failed) TextButton(onClick = retry) { Text(stringResource(R.string.home_drafts_failed)) }
            else CircularProgressIndicator()
        }
    }
}

@Composable
internal fun AboutScreen(onBack: () -> Unit, updates: @Composable () -> Unit) {
    SubPageScaffold(stringResource(R.string.home_about), onBack) { padding ->
        Column(Modifier.dalappPageWidth().padding(padding).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
            PreferenceBlock { updates() }
        }
    }
}
