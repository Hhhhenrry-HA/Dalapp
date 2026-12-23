package com.henry.dalapp.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.henry.dalapp.agent.GroupProfile
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.agent.nameIn
import com.henry.dalapp.ui.components.SectionCard
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth

private enum class EditGroup { TITLE, ANNOUNCEMENT, ADD, CLEAR, DELETE }

@Composable
internal fun GroupDetailsScreen(
    profile: GroupProfile,
    candidates: List<GroupCandidate>,
    editable: Boolean,
    managing: Boolean,
    syncError: String?,
    onBack: () -> Unit,
    onUpdate: (GroupProfile) -> Unit,
    onClear: () -> Unit,
    onDelete: () -> Unit,
    onContext: () -> Unit,
) {
    var action by rememberSaveable { mutableStateOf<String?>(null) }
    var removeId by rememberSaveable { mutableStateOf<String?>(null) }
    val available = remember(candidates) { candidates.filter { it.available }.mapTo(hashSetOf()) { it.member.id } }
    val currentIds = profile.members.mapTo(hashSetOf()) { it.id }
    BackHandler(onBack = onBack)
    SubPageScaffold(stringResource(R.string.group_details), onBack) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).imePadding(), horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier.dalappPageWidth().fillMaxSize().verticalScroll(rememberScrollState()).padding(DalappSpacing.Page),
                verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page),
            ) {
                if (managing) {
                    Text(stringResource(R.string.group_management_working), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else if (!editable) {
                    Text(stringResource(R.string.group_edit_busy), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                syncError?.let { error ->
                    Text(error, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
                }
                SectionCard(profile.title, stringResource(R.string.group_member_count, profile.members.size)) {
                    GroupDetailRow(stringResource(R.string.group_title), profile.title, editable, R.string.group_edit_action) { action = EditGroup.TITLE.name }
                    val announcement = profile.announcement.takeUnless { it.isBlank() } ?: stringResource(R.string.group_not_set)
                    GroupDetailRow(stringResource(R.string.group_announcement), announcement, editable, R.string.group_edit_action) {
                        action = EditGroup.ANNOUNCEMENT.name
                    }
                }
                SectionCard(stringResource(R.string.group_members), stringResource(R.string.group_members_history_notice)) {
                    for (member in profile.members) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(member.nameIn(profile.members), style = MaterialTheme.typography.bodyLarge)
                                Text(member.device, style = MaterialTheme.typography.bodySmall)
                                if (member.id !in available) Text(stringResource(R.string.group_unavailable),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(enabled = editable && profile.members.size > 1, onClick = { removeId = member.id }) {
                                Text(stringResource(R.string.group_remove_member))
                            }
                        }
                    }
                    if (profile.members.size == 1) Text(stringResource(R.string.group_needs_member),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(enabled = editable, onClick = { action = EditGroup.ADD.name }) {
                        Text(stringResource(R.string.group_add_members))
                    }
                }
                SectionCard(stringResource(R.string.group_context)) {
                    GroupDetailRow(stringResource(R.string.group_open_context), stringResource(R.string.group_context_overview), onClick = onContext)
                }
                SectionCard(stringResource(R.string.group_records)) {
                    TextButton(enabled = editable, onClick = { action = EditGroup.CLEAR.name }) {
                        Text(stringResource(R.string.group_clear))
                    }
                    TextButton(enabled = editable, onClick = { action = EditGroup.DELETE.name }) {
                        Text(stringResource(R.string.group_delete), color = if (editable) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
    when (action) {
        EditGroup.TITLE.name -> GroupFieldDialog(R.string.group_title, profile.title, editable, singleLine = true, onClose = { action = null }) {
            action = null
            if (it != profile.title) onUpdate(profile.copy(title = it))
        }
        EditGroup.ANNOUNCEMENT.name -> GroupFieldDialog(R.string.group_announcement, profile.announcement, editable, singleLine = false, onClose = { action = null }) {
            action = null
            if (it != profile.announcement) onUpdate(profile.copy(announcement = it))
        }
        EditGroup.ADD.name -> GroupAddMembersDialog(candidates.filterNot { it.member.id in currentIds }, editable, { action = null }) { added ->
            action = null
            onUpdate(profile.copy(members = profile.members + added))
        }
        EditGroup.CLEAR.name -> GroupConfirm(stringResource(R.string.group_clear), stringResource(R.string.group_clear_body, profile.title), editable,
            onClose = { action = null }, onConfirm = { action = null; onClear() })
        EditGroup.DELETE.name -> GroupConfirm(stringResource(R.string.group_delete), stringResource(R.string.group_delete_body, profile.title), editable,
            onClose = { action = null }, onConfirm = { action = null; onDelete() })
    }
    profile.members.singleOrNull { it.id == removeId }?.let { member ->
        val message = if (HostedId.parse(member.id) == null) R.string.group_remove_member_body else R.string.group_remove_remote_body
        GroupConfirm(stringResource(R.string.group_remove_member), stringResource(message, member.approvalLabel(profile.members)),
            editable && profile.members.size > 1, onClose = { removeId = null }) {
            removeId = null
            onUpdate(profile.copy(members = profile.members.filterNot { it.id == member.id }))
        }
    }
}

@Composable
private fun GroupDetailRow(title: String, detail: String, enabled: Boolean = true, action: Int = R.string.group_open, onClick: () -> Unit) {
    androidx.compose.material3.ListItem(
        headlineContent = { Text(title) }, supportingContent = { Text(detail) },
        trailingContent = { TextButton(enabled = enabled, onClick = onClick) { Text(stringResource(action)) } },
        colors = androidx.compose.material3.ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    )
}

@Composable
private fun GroupFieldDialog(label: Int, initial: String, enabled: Boolean, singleLine: Boolean, onClose: () -> Unit, onSave: (String) -> Unit) {
    var value by rememberSaveable(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onClose, title = { Text(stringResource(label)) },
        text = { OutlinedTextField(value, { value = it }, enabled = enabled, singleLine = singleLine,
            maxLines = if (singleLine) 1 else 5, label = { Text(stringResource(label)) }, modifier = Modifier.fillMaxWidth()) },
        confirmButton = { TextButton(enabled = enabled && (!singleLine || value.isNotBlank()), onClick = { onSave(value.trim()) }) {
            Text(stringResource(R.string.group_save))
        } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.group_cancel)) } },
    )
}

@Composable
internal fun GroupConfirm(title: String, body: String, enabled: Boolean, onClose: () -> Unit, destructive: Boolean = true, onConfirm: () -> Unit) {
    AlertDialog(onDismissRequest = onClose, title = { Text(title) }, text = {
        Column {
            Text(body)
            if (!enabled) Text(stringResource(R.string.group_edit_busy), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }, confirmButton = { TextButton(enabled = enabled, onClick = onConfirm) {
        Text(title, color = if (destructive && enabled) MaterialTheme.colorScheme.error else androidx.compose.ui.graphics.Color.Unspecified)
    } }, dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.group_cancel)) } })
}
