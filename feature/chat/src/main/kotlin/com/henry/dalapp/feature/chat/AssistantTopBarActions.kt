package com.henry.dalapp.feature.chat

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.ui.text.style.TextOverflow
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ReasoningLevel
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
    val onTasks: (() -> Unit)? = null,
    val onSearch: (() -> Unit)? = null,
    val onRefresh: (() -> Unit)? = null,
    val onDelete: (() -> Unit)? = null,
    val onProfile: (() -> Unit)? = null,
    val settings: ChatQuickSettings? = null,
    /** Why a supported action is unavailable right now. Without one, a missing action is not offered here. */
    @StringRes val unavailable: Int? = null,
)

internal class ChatQuickSettings(
    val model: ComposerModel?,
    val onModel: (() -> Unit)?,
    val onReasoning: ((ReasoningLevel) -> Unit)? = null,
    val approvalMode: ApprovalMode,
    val onApproval: (() -> Unit)?,
    val leaveEditing: () -> Unit,
    @StringRes val automaticDescription: Int = R.string.composer_permission_confirm_text,
    @StringRes val automaticWarning: Int? = null,
)

@Composable
internal fun ChatBackButton(onBack: () -> Unit, unread: Int, target: Dp = DalappSpacing.TouchTarget) {
    val label = if (unread > 0) stringResource(R.string.chat_back_unread, unread) else
        stringResource(R.string.task_journal_back)
    IconButton(onClick = onBack, modifier = Modifier.size(target)) {
        BadgedBox(badge = {
            if (unread > 0) Badge { Text(if (unread > 99) "99+" else unread.toString()) }
        }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = label) }
    }
}

@Composable
internal fun AssistantTopBarRight(
    title: String,
    target: Dp,
    onWorkspace: (() -> Unit)?,
    onCommunications: (() -> Unit)?,
    actions: AssistantTopBarActions,
) {
    IconButton(onClick = { onWorkspace?.invoke() }, enabled = onWorkspace != null, modifier = Modifier.size(target)) {
        Icon(Icons.Rounded.FolderOpen, contentDescription = stringResource(R.string.assistant_open_files, title))
    }
    val settings = actions.settings
    var automatic by remember(settings?.approvalMode) { mutableStateOf(false) }
    var reasoning by remember(settings?.model?.name) { mutableStateOf(false) }
    if (automatic && settings?.approvalMode == ApprovalMode.ASK) {
        AlertDialog(
            onDismissRequest = { automatic = false },
            title = { Text(stringResource(R.string.composer_permission_confirm_title, ApprovalMode.AUTO.labelZh)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(settings.automaticDescription))
                    settings.automaticWarning?.let { Text(stringResource(it)) }
                }
            },
            confirmButton = {
                TextButton(enabled = settings.onApproval != null, onClick = { automatic = false; settings.onApproval?.invoke() }) {
                    Text(stringResource(R.string.composer_permission_confirm))
                }
            },
            dismissButton = { TextButton(onClick = { automatic = false }) { Text(stringResource(R.string.context_cancel)) } },
        )
    }
    val model = settings?.model
    val changeReasoning = settings?.onReasoning
    if (reasoning && model?.supportsReasoning == true && changeReasoning != null) {
        AlertDialog(onDismissRequest = { reasoning = false },
            text = { ComposerReasoningSlider(model.reasoning, changeReasoning) },
            confirmButton = { TextButton(onClick = { reasoning = false }) { Text(stringResource(R.string.chat_settings_done)) } },
        )
    }
    Box {
        var open by remember { mutableStateOf(false) }
        IconButton(onClick = { settings?.leaveEditing?.invoke(); open = true }, modifier = Modifier.size(target)) {
            // The dot repeats the persistent tag beside the name; the menu row below explains it.
            BadgedBox(badge = { if (settings?.approvalMode == ApprovalMode.AUTO) Badge() }) {
                Icon(Icons.Rounded.MoreVert, contentDescription = if (settings?.approvalMode == ApprovalMode.AUTO)
                    stringResource(R.string.assistant_menu_full, ApprovalMode.AUTO.labelZh) else stringResource(R.string.assistant_menu_title))
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val dismiss = { open = false }
            val reason = actions.unavailable?.let { stringResource(it) }
            if (settings != null) {
                MenuEntry(if (model == null) stringResource(R.string.composer_choose_model) else
                    stringResource(R.string.chat_menu_model_value, model.name), settings.onModel, dismiss, reason)
                if (model?.supportsReasoning == true) MenuEntry(
                    stringResource(R.string.composer_reasoning_level, model.reasoning.labelZh),
                    if (settings.onReasoning != null) ({ reasoning = true }) else null, dismiss, reason)
                val full = settings.approvalMode == ApprovalMode.AUTO
                MenuEntry(stringResource(R.string.chat_menu_approval_value, settings.approvalMode.labelZh),
                    settings.onApproval?.let { change ->
                        { if (settings.approvalMode == ApprovalMode.ASK) automatic = true else change() }
                    }, dismiss, reason, detail = settings.approvalMode.descZh, alert = full, badge = full)
                HorizontalDivider()
            }
            actions.onProfile?.let { MenuEntry(stringResource(R.string.chat_profile), it, dismiss) }
            MenuEntry(stringResource(R.string.assistant_menu_tasks), actions.onTasks, dismiss, reason)
            MenuEntry(stringResource(R.string.assistant_menu_search), actions.onSearch, dismiss, reason)
            onCommunications?.let { MenuEntry(stringResource(R.string.communication_title), it, dismiss) }
            actions.onRefresh?.let { MenuEntry(stringResource(R.string.assistant_menu_refresh), it, dismiss) }
            MenuEntry(stringResource(R.string.assistant_menu_delete), actions.onDelete, dismiss, reason, alert = true)
        }
    }
}

/**
 * An action that is supported but unavailable stays visible, disabled, with [unavailable] saying why.
 * An action with neither a handler nor a reason does not apply to this chat and is not shown.
 */
@Composable
private fun MenuEntry(
    label: String,
    action: (() -> Unit)?,
    dismiss: () -> Unit,
    unavailable: String? = null,
    detail: String? = null,
    alert: Boolean = false,
    badge: Boolean = false,
) {
    if (action == null && unavailable == null) return
    val colors = MaterialTheme.colorScheme
    DropdownMenuItem(
        text = {
            Column(Modifier.widthIn(max = 280.dp)) {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (badge) Badge()
                    Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = if (alert && action != null) colors.error else Color.Unspecified)
                }
                val note = if (action == null) unavailable else detail
                if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        },
        onClick = { dismiss(); action?.invoke() },
        enabled = action != null,
    )
}

/** Persistent reminder beside the name while the assistant runs without per-step confirmation. */
@Composable
internal fun FullPermissionTag(actions: AssistantTopBarActions? = null) {
    var show by remember { mutableStateOf(false) }
    val settings = actions?.settings
    val modifier = if (settings == null) Modifier else Modifier.clickable(role = androidx.compose.ui.semantics.Role.Button) { show = true }
    if (show && settings != null) AlertDialog(
        onDismissRequest = { show = false },
        title = { Text(ApprovalMode.AUTO.labelZh) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(settings.automaticDescription))
                settings.automaticWarning?.let { Text(stringResource(it)) }
                if (settings.onApproval == null) actions.unavailable?.let { Text(stringResource(it)) }
            }
        },
        confirmButton = {
            TextButton(enabled = settings.onApproval != null, onClick = {
                show = false
                settings.onApproval?.invoke()
            }) { Text(stringResource(R.string.assistant_permission_off, ApprovalMode.AUTO.labelZh)) }
        },
        dismissButton = { TextButton(onClick = { show = false }) { Text(stringResource(R.string.context_cancel)) } },
    )
    Text(ApprovalMode.AUTO.labelZh, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onError,
        maxLines = 1, modifier = modifier.background(MaterialTheme.colorScheme.error, RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp))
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
