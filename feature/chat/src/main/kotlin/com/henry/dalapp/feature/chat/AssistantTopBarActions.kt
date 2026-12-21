package com.henry.dalapp.feature.chat

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.henry.dalapp.ui.components.DalappSpacing

/** The same affordances for every assistant. Availability comes from the owner of the action. */
internal class AssistantTopBarActions(
    val onEdit: (() -> Unit)? = null,
    val onMemory: (() -> Unit)? = null,
    val onTasks: (() -> Unit)? = null,
    val onSearch: (() -> Unit)? = null,
    val onRefresh: (() -> Unit)? = null,
    val onDelete: (() -> Unit)? = null,
    @StringRes val refreshUnavailableReason: Int? = null,
)

@Composable
internal fun AssistantTopBarRight(
    title: String,
    target: Dp,
    onWorkspace: (() -> Unit)?,
    actions: AssistantTopBarActions,
) {
    IconButton(onClick = { onWorkspace?.invoke() }, enabled = onWorkspace != null, modifier = Modifier.size(target)) {
        Icon(Icons.Rounded.FolderOpen, contentDescription = stringResource(R.string.assistant_open_files, title))
    }
    Box {
        var open by remember { mutableStateOf(false) }
        IconButton(onClick = { open = true }, modifier = Modifier.size(target)) {
            Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.assistant_menu_title))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val dismiss = { open = false }
            AssistantMenuItem(R.string.assistant_menu_edit, actions.onEdit, dismiss)
            AssistantMenuItem(R.string.assistant_menu_memory, actions.onMemory, dismiss)
            AssistantMenuItem(R.string.assistant_menu_tasks, actions.onTasks, dismiss)
            AssistantMenuItem(R.string.assistant_menu_search, actions.onSearch, dismiss)
            AssistantMenuItem(R.string.assistant_menu_refresh, actions.onRefresh, dismiss, actions.refreshUnavailableReason)
            AssistantMenuItem(R.string.assistant_menu_delete, actions.onDelete, dismiss, destructive = true)
        }
    }
}

@Composable
private fun AssistantMenuItem(
    @StringRes label: Int,
    action: (() -> Unit)?,
    dismiss: () -> Unit,
    @StringRes unavailableReason: Int? = null,
    destructive: Boolean = false,
) {
    DropdownMenuItem(
        text = {
            Column {
                if (destructive && action != null) Text(stringResource(label), color = MaterialTheme.colorScheme.error)
                else Text(stringResource(label))
                if (action == null && unavailableReason != null) {
                    Text(stringResource(unavailableReason), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        onClick = { dismiss(); action?.invoke() },
        enabled = action != null,
    )
}

@Composable
internal fun DeletePhoneAssistantDialog(title: String, blocked: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.assistant_menu_delete)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.assistant_delete_body, title))
                if (blocked) Text(stringResource(R.string.assistant_delete_busy), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = DalappSpacing.TouchTarget)) {
                Text(stringResource(R.string.assistant_dialog_cancel))
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = !blocked, modifier = Modifier.heightIn(min = DalappSpacing.TouchTarget)) {
                if (blocked) Text(stringResource(R.string.assistant_delete_confirm))
                else Text(stringResource(R.string.assistant_delete_confirm), color = MaterialTheme.colorScheme.error)
            }
        },
    )
}
