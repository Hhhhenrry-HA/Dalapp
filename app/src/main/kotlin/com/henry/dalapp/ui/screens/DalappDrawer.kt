package com.henry.dalapp.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.runtime.saveable.rememberSaveable
import com.henry.dalapp.feature.chat.AssistantActivity
import com.henry.dalapp.feature.chat.AssistantWorkStatus
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.feature.chat.R as ChatR
import com.henry.dalapp.feature.remote.ModeSwitcher
import com.henry.dalapp.feature.remote.RemoteConnection
import com.henry.dalapp.feature.remote.RemoteConnectionState
import com.henry.dalapp.feature.remote.remoteSessionItems
import com.henry.dalapp.feature.shell.ShellUiState
import com.henry.dalapp.R
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.navigation.Route

/** Neutral fills keep the drawer calm under any wallpaper-derived palette. */
@Composable
private fun drawerSelected() = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)

@Composable
private fun drawerFill() = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)

@Composable
internal fun DalappDrawerContent(
    state: ShellUiState,
    activities: Map<String, AssistantActivity>,
    localReady: Boolean,
    hosts: Collection<com.henry.dalapp.storage.HostDevice>,
    selectedHost: String?,
    onOpenDsh: (() -> Unit)?,
    remote: RemoteConnectionState?,
    remoteConnections: List<RemoteConnection>,
    updateAction: @Composable () -> Unit,
    remoteHint: String?,
    onSelectMode: (String?) -> Unit,
    onSelectConversation: (String) -> Unit,
    onCreateAssistant: () -> Unit,
    onPinConversation: (String) -> Unit,
    onRenameConversation: (String, String) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onOpenRemoteSession: (String) -> Unit,
    onNewRemoteSession: () -> Unit,
    onNavigate: (Route) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    ModalDrawerSheet(
        modifier = Modifier.width(316.dp),
        drawerContainerColor = colors.surfaceContainerLowest,
        windowInsets = WindowInsets(0),
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 12.dp),
        ) {
            // One compact header row: who you are talking to, and a new-chat button.
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (remoteHint == null) {
                    ModeSwitcher(
                        localName = stringResource(R.string.assistant_drawer_title),
                        connections = remoteConnections,
                        activeId = remote?.connection?.id,
                        onSelect = onSelectMode,
                        onAddRemote = { onNavigate(Route.RemoteConnect) },
                        onManageRemote = { onNavigate(Route.RemoteConnect) },
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Text(
                        stringResource(R.string.assistant_drawer_title),
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp).semantics { heading() },
                    )
                }
                val newLabel = if (remote != null) "新建会话" else stringResource(ChatR.string.assistant_create_action)
                FilledTonalIconButton(
                    onClick = if (remote != null) onNewRemoteSession else onCreateAssistant,
                    enabled = remote != null || localReady,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = drawerFill(), contentColor = colors.onSurface),
                    modifier = Modifier.size(DalappSpacing.TouchTarget),
                ) {
                    Icon(if (remote != null) Icons.Rounded.EditNote else Icons.Rounded.Add,
                        contentDescription = newLabel, modifier = Modifier.size(24.dp))
                }
            }

            if (remote != null) {
                SectionLabel("会话")
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    remoteSessionItems(remote, onOpenRemoteSession)
                }
            } else {
                LocalAssistantList(
                    state = state,
                    activities = activities,
                    ready = localReady,
                    hosts = hosts.filter { it.paired }, selectedHost = selectedHost, onOpenDsh = onOpenDsh,
                    onSelectConversation = onSelectConversation,
                    onPinConversation = onPinConversation,
                    onRenameConversation = onRenameConversation,
                    onDeleteConversation = onDeleteConversation,
                    onNavigate = onNavigate,
                )
            }

            if (remote == null) {
                LocalTasksButton { onNavigate(Route.Tasks()) }
                EnvironmentButton(state, { onNavigate(Route.Environments) }, Modifier.fillMaxWidth())
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { onNavigate(Route.Settings) }, modifier = Modifier.heightIn(min = DalappSpacing.TouchTarget)) {
                    Icon(Icons.Rounded.Settings, null, Modifier.size(20.dp), tint = colors.onSurface)
                    Text("设置", Modifier.padding(start = 8.dp), color = colors.onSurface)
                }
                updateAction()
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 12.dp, top = 12.dp, bottom = 4.dp).semantics { heading() },
    )
}

@Composable
private fun LocalTasksButton(onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = DalappSpacing.TouchTarget).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Rounded.Schedule, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
        Text(stringResource(ChatR.string.local_tasks_title), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Icon(Icons.Rounded.ChevronRight, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
    }
}

@Composable
private fun EnvironmentButton(state: ShellUiState, onClick: () -> Unit, modifier: Modifier) {
    val environment = state.workspaceStatus
    val colors = MaterialTheme.colorScheme
    val icon = when (environment.kind) {
        EnvironmentKind.LOCAL_WORKSPACE -> Icons.Rounded.PhoneAndroid
        EnvironmentKind.LOCAL_LINUX -> Icons.Rounded.Terminal
        EnvironmentKind.SSH_REMOTE -> Icons.Rounded.Dns
    }
    val defaultLabel = stringResource(R.string.drawer_workspace_default)
    val openLabel = stringResource(R.string.drawer_workspace_open)
    val status = if (environment.ready) defaultLabel else stringResource(R.string.drawer_workspace_assistant_unavailable)
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClickLabel = openLabel, onClick = onClick, role = Role.Button)
            .heightIn(min = 56.dp)
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = "${environment.name}，$status"
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = if (environment.ready) colors.onSurfaceVariant else colors.error)
        Column(Modifier.weight(1f)) {
            Text(environment.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                status,
                style = MaterialTheme.typography.bodySmall,
                color = if (environment.ready) colors.onSurfaceVariant else colors.error,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(Icons.Rounded.ChevronRight, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
    }
}

private sealed interface ConversationDialog {
    val id: String

    data class Rename(override val id: String) : ConversationDialog
    data class Delete(override val id: String) : ConversationDialog
}

/** 本机对话搜索与列表。 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ColumnScope.LocalAssistantList(
    state: ShellUiState,
    activities: Map<String, AssistantActivity>,
    ready: Boolean,
    hosts: List<com.henry.dalapp.storage.HostDevice>,
    selectedHost: String?,
    onOpenDsh: (() -> Unit)?,
    onSelectConversation: (String) -> Unit,
    onPinConversation: (String) -> Unit,
    onRenameConversation: (String, String) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onNavigate: (Route) -> Unit,
) {
    var dialog by remember { mutableStateOf<ConversationDialog?>(null) }
    val closeDialog = { dialog = null }

    // 搜索入口：进全文搜索页。抽屉里不放输入框——抽屉打开时会把焦点移进来，输入框会抢到焦点弹出键盘。
    Row(
        modifier = Modifier
            .padding(top = 4.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(drawerFill())
            .clickable(onClick = { onNavigate(Route.Search) }, role = Role.Button)
            .heightIn(min = 44.dp)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("搜索", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }

    val assistants = remember(state.conversations) {
        state.conversations.filter { it.isAssistant }.sortedWith(
            compareByDescending<com.henry.dalapp.storage.ConversationSummary> { it.pinned }.thenBy { it.title }.thenBy { it.id },
        )
    }
    val history = remember(state.conversations) { state.conversations.filterNot { it.isAssistant } }
    val current = state.currentConversation.takeIf { selectedHost == null }
    var showHistory by rememberSaveable(current?.id) { mutableStateOf(current?.isAssistant == false) }
    val motion = MaterialTheme.motionScheme
    LazyColumn(
        modifier = Modifier.weight(1f).padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (ready && assistants.isEmpty() && hosts.none { it.assistants.isNotEmpty() }) {
            item(key = "assistant-list-empty") {
                Text(stringResource(R.string.assistant_drawer_empty), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(12.dp))
            }
        }
        items(assistants, key = { "assistant:${it.id}" }) { conv ->
            ConversationRow(
                title = if (hosts.isEmpty()) conv.title else stringResource(R.string.host_lives_on, conv.title, stringResource(R.string.host_phone)),
                pinned = conv.pinned,
                selected = conv.id == current?.id,
                isAssistant = true,
                activity = activities[conv.id],
                modifier = Modifier.animateItem(
                    fadeInSpec = motion.fastEffectsSpec(),
                    fadeOutSpec = motion.fastEffectsSpec(),
                    placementSpec = motion.defaultSpatialSpec(),
                ),
                onOpen = { onSelectConversation(conv.id) },
                onPin = { onPinConversation(conv.id) },
                onRename = { dialog = ConversationDialog.Rename(conv.id) },
                onDelete = { dialog = ConversationDialog.Delete(conv.id) },
            )
        }
        for (host in hosts) {
            items(host.assistants, key = { "host:${host.serverId}:${it.id}" }) { assistant ->
                val id = com.henry.dalapp.host.HostedId(host.serverId, assistant.id).key
                val run = assistant.active
                val status = stringResource(when {
                    !host.online -> R.string.host_offline
                    run == null -> ChatR.string.assistant_idle
                    run.status == "APPROVAL" -> ChatR.string.assistant_delegate_approval
                    else -> R.string.host_busy
                })
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(if (id == selectedHost) drawerSelected() else Color.Transparent)
                    .clickable(role = Role.Tab) { onSelectConversation(id) }.semantics { selected = id == selectedHost }
                    .heightIn(min = DalappSpacing.TouchTarget).padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Text(stringResource(R.string.host_lives_on, assistant.name, host.name), style = MaterialTheme.typography.titleMedium)
                    Text(if (run != null && run.issuer.isNotBlank()) stringResource(R.string.host_delegated, status, run.issuer) else status,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (onOpenDsh != null) item(key = "dsh-web") {
            TextButton(onClick = onOpenDsh) { Text(stringResource(R.string.host_open_dsh)) }
        }
        if (history.isNotEmpty()) {
            item(key = "assistant-list-history-header") {
                val toggle = stringResource(if (showHistory) R.string.assistant_drawer_history_collapse else R.string.assistant_drawer_history_expand)
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .clickable(role = Role.Button, onClickLabel = toggle) { showHistory = !showHistory }
                        .heightIn(min = DalappSpacing.TouchTarget).padding(horizontal = 12.dp)
                        .semantics { heading() },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.assistant_drawer_history), Modifier.weight(1f),
                        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Icon(if (showHistory) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (showHistory) items(history, key = { "history:${it.id}" }) { conv ->
                ConversationRow(
                    title = conv.title, pinned = conv.pinned, selected = conv.id == current?.id,
                    isAssistant = false, activity = activities[conv.id], modifier = Modifier,
                    onOpen = { onSelectConversation(conv.id) },
                    onPin = { onPinConversation(conv.id) },
                    onRename = { dialog = ConversationDialog.Rename(conv.id) },
                    onDelete = { dialog = ConversationDialog.Delete(conv.id) },
                )
            }
        }
    }

    val action = dialog
    val conversation = state.conversations.firstOrNull { it.id == action?.id }
    if (action != null && conversation != null) {
        val isAssistant = conversation.isAssistant
        val blocked = conversation.id in activities || activities.values.any { it.issuerId == conversation.id }
        when (action) {
            is ConversationDialog.Rename -> RenameConversationDialog(
                id = conversation.id,
                isAssistant = isAssistant,
                title = conversation.title,
                onDismiss = closeDialog,
                onRename = {
                    closeDialog()
                    onRenameConversation(conversation.id, it)
                },
            )
            is ConversationDialog.Delete -> AlertDialog(
                onDismissRequest = closeDialog,
                title = { Text(stringResource(if (isAssistant) R.string.assistant_drawer_delete_title else R.string.drawer_conversation_delete_title)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(if (isAssistant) R.string.assistant_drawer_delete_body else R.string.drawer_conversation_delete_body, conversation.title))
                        if (blocked) Text(stringResource(R.string.assistant_drawer_delete_busy), color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = closeDialog, modifier = Modifier.heightIn(min = DalappSpacing.TouchTarget)) {
                        Text(stringResource(R.string.drawer_cancel))
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            closeDialog()
                            onDeleteConversation(conversation.id)
                        },
                        enabled = !blocked,
                        modifier = Modifier.heightIn(min = DalappSpacing.TouchTarget),
                    ) {
                        Text(stringResource(if (isAssistant) R.string.assistant_drawer_delete else R.string.drawer_conversation_delete),
                            color = if (blocked) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                    }
                },
            )
        }
    }
}

/** Keep the menu independent of the title so a menu tap cannot open the chat. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationRow(
    title: String,
    pinned: Boolean,
    selected: Boolean,
    isAssistant: Boolean,
    activity: AssistantActivity?,
    modifier: Modifier,
    onOpen: () -> Unit,
    onPin: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val pinLabel = stringResource(if (pinned) R.string.drawer_conversation_unpin else R.string.drawer_conversation_pin)
    val renameLabel = stringResource(R.string.drawer_conversation_rename)
    val deleteLabel = stringResource(if (isAssistant) R.string.assistant_drawer_delete else R.string.drawer_conversation_delete)
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(if (selected) drawerSelected() else Color.Transparent),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f)
                .combinedClickable(
                    role = Role.Tab,
                    onClick = onOpen,
                    onLongClickLabel = stringResource(R.string.drawer_conversation_actions, title),
                    onLongClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); expanded = true },
                )
                .semantics {
                    this.selected = selected
                    customActions = listOfNotNull(
                        CustomAccessibilityAction(pinLabel) { onPin(); true },
                        CustomAccessibilityAction(renameLabel) { onRename(); true }.takeUnless { isAssistant },
                        CustomAccessibilityAction(deleteLabel) { onDelete(); true },
                    )
                }
                .heightIn(min = DalappSpacing.TouchTarget)
                .padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = title,
                    style = if (isAssistant) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (isAssistant || activity != null) AssistantWorkStatus(activity)
            }
            if (pinned) {
                Icon(
                    Icons.Rounded.PushPin,
                    contentDescription = stringResource(R.string.drawer_conversation_pinned),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        Box {
            IconButton(onClick = { expanded = true }, modifier = Modifier.size(DalappSpacing.TouchTarget)) {
                Icon(Icons.Rounded.MoreHoriz, stringResource(R.string.drawer_conversation_actions, title),
                    Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(
                    text = { Text(pinLabel) },
                    leadingIcon = { Icon(Icons.Rounded.PushPin, contentDescription = null) },
                    onClick = { expanded = false; onPin() },
                )
                if (!isAssistant) DropdownMenuItem(
                    text = { Text(renameLabel) },
                    leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                    onClick = { expanded = false; onRename() },
                )
                DropdownMenuItem(
                    text = { Text(deleteLabel, color = MaterialTheme.colorScheme.error) },
                    leadingIcon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                    onClick = { expanded = false; onDelete() },
                )
            }
        }
    }
}

@Composable
private fun RenameConversationDialog(id: String, isAssistant: Boolean, title: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var name by remember(id) { mutableStateOf(title) }
    val malformed = isAssistant && !ResidentProfile.validName(name)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.drawer_conversation_rename)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(if (isAssistant) R.string.assistant_create_name else R.string.drawer_conversation_name)) },
                isError = malformed,
                supportingText = if (malformed) ({ Text(stringResource(R.string.assistant_create_name_invalid, ResidentProfile.MAX_NAME_LENGTH)) }) else null,
                singleLine = true,
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = DalappSpacing.TouchTarget)) {
                Text(stringResource(R.string.drawer_cancel))
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onRename(name.trim()) },
                enabled = !malformed && name.isNotBlank() && name.trim() != title,
                modifier = Modifier.heightIn(min = DalappSpacing.TouchTarget),
            ) {
                Text(stringResource(R.string.drawer_save))
            }
        },
    )
}
