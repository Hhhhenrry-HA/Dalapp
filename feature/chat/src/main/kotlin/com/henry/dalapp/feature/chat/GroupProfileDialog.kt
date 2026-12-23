package com.henry.dalapp.feature.chat

import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.nameIn
import com.henry.dalapp.agent.GroupProfile
import com.henry.dalapp.host.HostedId

/** An offline entry is still selectable; its stable identity is never inferred from its display name. */
data class GroupCandidate(val member: GroupMember, val available: Boolean, val fullPermission: Boolean = false)

@Composable
fun GroupProfileDialog(
    candidates: List<GroupCandidate>,
    initial: GroupProfile?,
    onClose: () -> Unit,
    onSave: (GroupProfile) -> Unit,
    onDelete: (() -> Unit)? = null,
    editable: Boolean = true,
) {
    var title by rememberSaveable { mutableStateOf(initial?.title.orEmpty()) }
    var announcement by rememberSaveable { mutableStateOf(initial?.announcement.orEmpty()) }
    var selected by rememberSaveable { mutableStateOf(ArrayList(initial?.members.orEmpty().map { it.id })) }
    val choices = remember(candidates, initial) {
        val ids = candidates.mapTo(mutableSetOf()) { it.member.id }
        candidates + initial?.members.orEmpty().filterNot { it.id in ids }.map { GroupCandidate(it, false) }
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(if (initial == null) R.string.group_create else R.string.group_details)) },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!editable) Text(stringResource(R.string.group_edit_busy), color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(title, { title = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = editable,
                    label = { Text(stringResource(R.string.group_title)) })
                OutlinedTextField(announcement, { announcement = it }, modifier = Modifier.fillMaxWidth(), maxLines = 5, enabled = editable,
                    label = { Text(stringResource(R.string.group_announcement)) })
                Text(stringResource(R.string.group_members), style = MaterialTheme.typography.titleSmall)
                if (choices.isEmpty()) Text(stringResource(R.string.group_no_members), color = MaterialTheme.colorScheme.onSurfaceVariant)
                GroupRemoteHistoryNotice(selected)
                GroupCandidateChoices(choices, selected, editable) { id, next ->
                    selected = ArrayList(selected.toSet().let { if (next) it + id else it - id })
                }
                if (onDelete != null) TextButton(onClick = onDelete, enabled = editable) {
                    Text(stringResource(R.string.group_delete), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            val members = choices.map { it.member }.filter { it.id in selected }
            TextButton(enabled = editable && title.isNotBlank() && members.isNotEmpty(), onClick = {
                onSave(GroupProfile(title.trim(), members, announcement.trim()))
            }) { Text(stringResource(if (initial == null) R.string.group_create_action else R.string.group_save)) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.group_cancel)) } },
    )
}

@Composable
internal fun GroupAddMembersDialog(
    candidates: List<GroupCandidate>,
    enabled: Boolean,
    onClose: () -> Unit,
    onAdd: (List<GroupMember>) -> Unit,
) {
    var selected by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.group_add_members)) },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.group_members_history_notice))
                GroupRemoteHistoryNotice(selected)
                if (!enabled) Text(stringResource(R.string.group_edit_busy))
                if (candidates.isEmpty()) Text(stringResource(R.string.group_no_candidates))
                GroupCandidateChoices(candidates, selected, enabled) { id, checked ->
                    selected = ArrayList(if (checked) selected + id else selected - id)
                }
            }
        },
        confirmButton = {
            val added = candidates.map { it.member }.filter { it.id in selected }
            TextButton(enabled = enabled && added.isNotEmpty(), onClick = { onAdd(added) }) {
                Text(stringResource(R.string.group_add_members))
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.group_cancel)) } },
    )
}

@Composable
private fun GroupRemoteHistoryNotice(selected: List<String>) {
    if (selected.any { HostedId.parse(it) != null }) {
        Text(stringResource(R.string.group_remote_history_notice), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun GroupCandidateChoices(
    choices: List<GroupCandidate>,
    selected: List<String>,
    enabled: Boolean,
    onToggle: (String, Boolean) -> Unit,
) {
    val roster = choices.map { it.member }
    for ((device, entries) in choices.groupBy { it.member.device }) {
        Text(device, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for ((member, available) in entries) {
            val checked = member.id in selected
            Row(
                Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Checkbox) { onToggle(member.id, it) }
                    .heightIn(min = 48.dp).padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
                Column(Modifier.weight(1f)) {
                    Text(member.nameIn(roster))
                    if (!available) Text(stringResource(R.string.group_unavailable), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
