package com.henry.dalapp.feature.chat

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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
    val onOpenActivity: (() -> Unit)? = null,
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
    val onApproval: ((ApprovalMode) -> Unit)?,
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
private fun fullPermissionColor(): Color = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f)
    Color(0xFFE6B865) else Color(0xFF94600D)

@Composable
private fun PermissionButton(settings: ChatQuickSettings, target: Dp, unavailable: String?) {
    val mode = settings.approvalMode
    val full = mode == ApprovalMode.AUTO
    var confirm by remember(mode) { mutableStateOf(false) }
    val reason = if (settings.onApproval == null) unavailable else null
    val context = androidx.compose.ui.platform.LocalContext.current
    IconButton(
        onClick = {
            if (reason != null) {
                android.widget.Toast.makeText(context, reason, android.widget.Toast.LENGTH_SHORT).show()
            } else {
                settings.leaveEditing()
                if (full) settings.onApproval?.invoke(ApprovalMode.ASK) else confirm = true
            }
        },
        enabled = settings.onApproval != null || reason != null,
        modifier = Modifier.size(target).semantics { stateDescription = mode.labelZh },
    ) {
        val tint = if (full) fullPermissionColor() else MaterialTheme.colorScheme.onSurfaceVariant
        Icon(if (full) Icons.Rounded.Bolt else Icons.Rounded.Shield,
            contentDescription = reason ?: stringResource(if (full) R.string.assistant_permission_off else R.string.assistant_permission_on,
                ApprovalMode.AUTO.labelZh),
            tint = if (settings.onApproval != null) tint else tint.copy(alpha = 0.55f))
    }
    if (confirm && !full) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.composer_permission_confirm_title, ApprovalMode.AUTO.labelZh)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(settings.automaticDescription))
                settings.automaticWarning?.let { Text(stringResource(it)) }
                reason?.let { Text(it) }
            }
        },
        confirmButton = {
            TextButton(enabled = settings.onApproval != null, onClick = {
                confirm = false
                settings.onApproval?.invoke(ApprovalMode.AUTO)
            }) { Text(stringResource(R.string.composer_permission_confirm)) }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.context_cancel)) } },
    )
}

@Composable
internal fun AssistantTopBarRight(
    target: Dp,
    onWorkspace: (() -> Unit)?,
    onCommunications: (() -> Unit)?,
    actions: AssistantTopBarActions,
) {
    val settings = actions.settings
    val reason = actions.unavailable?.let { stringResource(it) }
    if (settings != null) PermissionButton(settings, target, reason)
    var reasoning by remember(settings?.model?.name) { mutableStateOf(false) }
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
            Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.assistant_menu_title))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val dismiss = { open = false }
            if (settings != null) {
                MenuEntry(if (model == null) stringResource(R.string.composer_choose_model) else
                    stringResource(R.string.chat_menu_model_value, model.name), settings.onModel, dismiss, reason)
                if (model?.supportsReasoning == true) MenuEntry(
                    stringResource(R.string.composer_reasoning_level, model.reasoning.labelZh),
                    if (settings.onReasoning != null) ({ reasoning = true }) else null, dismiss, reason)
                HorizontalDivider()
            }
            actions.onProfile?.let { MenuEntry(stringResource(R.string.chat_profile), it, dismiss) }
            MenuEntry(stringResource(R.string.assistant_menu_files), onWorkspace, dismiss, reason)
            actions.onOpenActivity?.let { MenuEntry(stringResource(R.string.local_tasks_open_result), it, dismiss) }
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
    alert: Boolean = false,
) {
    if (action == null && unavailable == null) return
    val colors = MaterialTheme.colorScheme
    DropdownMenuItem(
        text = {
            Column(Modifier.widthIn(max = 280.dp)) {
                Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = if (alert && action != null) colors.error else Color.Unspecified)
                if (action == null && unavailable != null) Text(unavailable, style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
            }
        },
        onClick = { dismiss(); action?.invoke() },
        enabled = action != null,
    )
}

/** Group rosters describe the member's permission; only their private chat can change it. */
@Composable
internal fun FullPermissionTag() {
    Text(ApprovalMode.AUTO.labelZh, style = MaterialTheme.typography.labelSmall,
        color = fullPermissionColor(), maxLines = 1)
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
