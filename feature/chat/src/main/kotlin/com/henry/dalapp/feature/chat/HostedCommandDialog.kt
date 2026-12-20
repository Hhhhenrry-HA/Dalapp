package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.host.CommandScope
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostCommands
import com.henry.dalapp.ui.components.DalappDialogBody

internal val CommandScope.label get() = when (this) {
    CommandScope.OFF -> R.string.hosted_commands_off
    CommandScope.WORKSPACE -> R.string.hosted_commands_workspace
    CommandScope.ACCOUNT -> R.string.hosted_commands_account
}

@Composable
internal fun HostedCommandDialog(
    assistant: HostAssistant,
    account: String?,
    enabled: Boolean,
    working: Boolean,
    onSave: (HostCommands) -> Unit,
    onClose: () -> Unit,
    notice: @Composable () -> Unit,
) {
    val current = assistant.commands
    val busy = assistant.active != null
    var selected by remember(assistant.id, current, account, busy) { mutableStateOf(current) }
    val revoke = selected.scope == CommandScope.OFF
    val canGrant = enabled && !busy && account != null
    val canSave = current != selected && if (revoke) enabled else canGrant
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.hosted_commands_title, assistant.name)) },
        text = {
            DalappDialogBody {
                notice()
                if (account != null) Text(account, style = MaterialTheme.typography.titleSmall)
                if (selected != current) Text(stringResource(R.string.hosted_schedule_grant_change))
                if (busy) Text(stringResource(R.string.hosted_commands_busy))
                Text(stringResource(R.string.hosted_commands_scope))
                for (scope in CommandScope.entries) {
                    ApprovalChoice(scope.label, scope == selected.scope, if (scope == CommandScope.OFF) enabled else canGrant) {
                        if (scope != selected.scope) selected = current.copy(scope = scope, approval = ApprovalMode.ASK)
                    }
                }
                if (!revoke) {
                    val broad = selected.scope == CommandScope.ACCOUNT
                    Text(stringResource(if (broad) R.string.hosted_commands_account_detail else R.string.hosted_commands_workspace_detail),
                        color = if (broad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                    Text(stringResource(R.string.hosted_commands_approval))
                    for (approval in ApprovalMode.entries) {
                        ApprovalChoice(if (approval == ApprovalMode.ASK) R.string.hosted_commands_ask else R.string.hosted_commands_auto,
                            selected.approval == approval, canGrant) { selected = selected.copy(approval = approval) }
                    }
                    if (selected.approval == ApprovalMode.AUTO) {
                        Text(stringResource(R.string.hosted_commands_warning), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = canSave, onClick = { onSave(selected.copy(revision = current.revision + 1)) }) {
                Text(stringResource(when {
                    revoke && busy -> R.string.hosted_commands_stop_revoke
                    revoke -> R.string.hosted_commands_revoke
                    selected.scope == CommandScope.ACCOUNT -> R.string.hosted_commands_grant_account
                    else -> R.string.hosted_commands_grant_workspace
                }))
            }
        },
        dismissButton = { TextButton(enabled = !working, onClick = onClose) { Text(stringResource(R.string.hosted_chat_cancel)) } },
    )
}

@Composable
internal fun ApprovalChoice(label: Int, selected: Boolean, enabled: Boolean, choose: () -> Unit) {
    ListItem(headlineContent = { Text(stringResource(label)) },
        leadingContent = { RadioButton(selected, onClick = null, enabled = enabled) },
        modifier = Modifier.fillMaxWidth().selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = choose))
}
