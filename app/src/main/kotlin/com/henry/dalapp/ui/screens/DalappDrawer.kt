package com.henry.dalapp.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material.icons.rounded.EditNote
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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.IconButton
import com.henry.dalapp.storage.ConversationSummary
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
import com.henry.dalapp.env.EnvironmentKind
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
    remote: RemoteConnectionState?,
    remoteConnections: List<RemoteConnection>,
    updateAction: @Composable () -> Unit,
    remoteHint: String?,
    onSelectMode: (String?) -> Unit,
    onSelectConversation: (String) -> Unit,
    onNewChat: () -> Unit,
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
                        localName = state.settings.assistantName,
                        connections = remoteConnections,
                        activeId = remote?.connection?.id,
                        onSelect = onSelectMode,
                        onAddRemote = { onNavigate(Route.RemoteConnect) },
                        onManageRemote = { onNavigate(Route.RemoteConnect) },
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Text(
                        state.settings.assistantName,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    )
                }
                val newLabel = if (remote != null) "新建会话" else "新建对话"
                FilledTonalIconButton(
                    onClick = if (remote != null) onNewRemoteSession else onNewChat,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = drawerFill(), contentColor = colors.onSurface),
                    modifier = Modifier.size(DalappSpacing.TouchTarget),
                ) {
                    Icon(Icons.Rounded.EditNote, contentDescription = newLabel, modifier = Modifier.size(24.dp))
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
                LocalConversations(
                    state = state,
                    onSelectConversation = onSelectConversation,
                    onPinConversation = onPinConversation,
                    onRenameConversation = onRenameConversation,
                    onDeleteConversation = onDeleteConversation,
                    onNavigate = onNavigate,
                )
            }

            if (remote == null) {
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
private fun EnvironmentButton(state: ShellUiState, onClick: () -> Unit, modifier: Modifier) {
    val environment = state.workspaceStatus
    val colors = MaterialTheme.colorScheme
    val icon = when (environment.kind) {
        EnvironmentKind.LOCAL_WORKSPACE -> Icons.Rounded.PhoneAndroid
        EnvironmentKind.LOCAL_LINUX -> Icons.Rounded.Terminal
        EnvironmentKind.SSH_REMOTE -> Icons.Rounded.Dns
    }
    // Avoid "本机工作区 / 本机工作区" when the environment keeps its default name.
    val kind = environment.kind.labelZh.takeIf { it != environment.name }
    val status = if (environment.ready) kind else listOfNotNull(kind, "未就绪").joinToString(" · ")
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClickLabel = "打开执行环境", onClick = onClick, role = Role.Button)
            .heightIn(min = 56.dp)
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = listOfNotNull("执行环境", environment.name, status).joinToString("，")
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = if (environment.ready) colors.onSurfaceVariant else colors.error)
        Column(Modifier.weight(1f)) {
            Text(environment.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (status != null) {
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (environment.ready) colors.onSurfaceVariant else colors.error,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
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
private fun ColumnScope.LocalConversations(
    state: ShellUiState,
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

    val (pinned, regular) = remember(state.conversations) { state.conversations.partition { it.pinned } }
    val motion = MaterialTheme.motionScheme
    fun LazyListScope.conversationItems(rows: List<ConversationSummary>) {
        items(rows, key = { it.id }) { conv ->
            ConversationRow(
                title = conv.title,
                pinned = conv.pinned,
                selected = conv.id == state.currentConversation?.id,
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
    }

    BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
        // Keep the ordinary list reachable even when many conversations are pinned.
        val split = pinned.isNotEmpty() && regular.isNotEmpty() && maxHeight >= 200.dp
        val pinnedHeight = maxHeight * 0.45f
        Column(Modifier.fillMaxWidth()) {
            if (split) {
                Column(Modifier.fillMaxWidth().heightIn(max = pinnedHeight)) {
                    SectionLabel("置顶")
                    LazyColumn(Modifier.fillMaxWidth()) { conversationItems(pinned) }
                }
                SectionLabel("对话")
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                if (!split && pinned.isNotEmpty()) {
                    item { SectionLabel("置顶") }
                    conversationItems(pinned)
                }
                if (!split && (regular.isNotEmpty() || pinned.isEmpty())) {
                    item { SectionLabel("对话") }
                }
                conversationItems(regular)
                if (state.conversations.isEmpty()) {
                    item {
                        Text("还没有对话", style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(12.dp))
                    }
                }
            }
        }
    }

    val action = dialog
    val conversation = state.conversations.firstOrNull { it.id == action?.id }
    if (action != null && conversation != null) {
        when (action) {
            is ConversationDialog.Rename -> RenameConversationDialog(
                id = conversation.id,
                title = conversation.title,
                onDismiss = closeDialog,
                onRename = {
                    closeDialog()
                    onRenameConversation(conversation.id, it)
                },
            )
            is ConversationDialog.Delete -> AlertDialog(
                onDismissRequest = closeDialog,
                title = { Text(stringResource(R.string.drawer_conversation_delete_title)) },
                text = {
                    Text(
                        stringResource(R.string.drawer_conversation_delete_body, conversation.title),
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                    )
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
                        modifier = Modifier.heightIn(min = DalappSpacing.TouchTarget),
                    ) {
                        Text(stringResource(R.string.drawer_conversation_delete), color = MaterialTheme.colorScheme.error)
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
    val deleteLabel = stringResource(R.string.drawer_conversation_delete)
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
                    customActions = listOf(
                        CustomAccessibilityAction(pinLabel) { onPin(); true },
                        CustomAccessibilityAction(renameLabel) { onRename(); true },
                        CustomAccessibilityAction(deleteLabel) { onDelete(); true },
                    )
                }
                .heightIn(min = DalappSpacing.TouchTarget)
                .padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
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
                DropdownMenuItem(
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
private fun RenameConversationDialog(id: String, title: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var name by remember(id) { mutableStateOf(title) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.drawer_conversation_rename)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.drawer_conversation_name)) },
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
                enabled = name.isNotBlank() && name.trim() != title,
                modifier = Modifier.heightIn(min = DalappSpacing.TouchTarget),
            ) {
                Text(stringResource(R.string.drawer_save))
            }
        },
    )
}
