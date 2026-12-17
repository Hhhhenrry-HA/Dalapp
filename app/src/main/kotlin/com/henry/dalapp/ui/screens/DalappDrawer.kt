package com.henry.dalapp.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import com.henry.dalapp.ui.components.DalappIconButton
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.navigation.Route

@Composable
internal fun DalappDrawerContent(
    state: ShellUiState,
    remote: RemoteConnectionState?,
    remoteConnections: List<RemoteConnection>,
    updateAvailable: Boolean,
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
    ModalDrawerSheet(
        modifier = Modifier.width(316.dp),
        drawerContainerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = DalappSpacing.Page, vertical = DalappSpacing.Medium),
        ) {
            if (remoteHint == null) {
                ModeSwitcher(
                    localName = state.settings.assistantName,
                    connections = remoteConnections,
                    activeId = remote?.connection?.id,
                    onSelect = onSelectMode,
                    onAddRemote = { onNavigate(Route.RemoteConnect) },
                    onManageRemote = { onNavigate(Route.RemoteConnect) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Surface(
                onClick = if (remote != null) onNewRemoteSession else onNewChat,
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.fillMaxWidth().heightIn(min = DalappSpacing.TouchTarget),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(Icons.Rounded.Add, null, Modifier.size(22.dp))
                    Text(if (remote != null) "新建会话" else "新建对话", style = MaterialTheme.typography.titleMedium)
                }
            }

            Spacer(Modifier.height(12.dp))

            if (remote != null) {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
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

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (remote == null) {
                    EnvironmentButton(state, { onNavigate(Route.Environments) }, Modifier.weight(1f))
                } else {
                    Spacer(Modifier.weight(1f))
                }
                BadgedBox(badge = { if (updateAvailable) Badge() }) {
                    DalappIconButton(Icons.Rounded.Settings, if (updateAvailable) "设置，有新版本" else "设置",
                        { onNavigate(Route.Settings) })
                }
            }
        }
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
    // Avoid "本机工作区 / 本机工作区" when the environment keeps its default name.
    val kind = environment.kind.labelZh.takeIf { it != environment.name }
    val status = if (environment.ready) kind ?: "已就绪" else listOfNotNull(kind, "未就绪").joinToString(" · ")
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainerLow,
        modifier = modifier.heightIn(min = DalappSpacing.TouchTarget)
            .semantics(mergeDescendants = true) { contentDescription = "执行环境：${environment.name}，$status" },
    ) {
        Row(
            Modifier.padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(icon, null, Modifier.size(22.dp), tint = if (environment.ready) colors.primary else colors.error)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    environment.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (environment.ready) colors.onSurfaceVariant else colors.error,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(Icons.Rounded.ChevronRight, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
        }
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
    Surface(
        onClick = { onNavigate(Route.Search) },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().heightIn(min = DalappSpacing.TouchTarget),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = DalappSpacing.Page, vertical = DalappSpacing.Medium),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                Icons.Rounded.Search,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "搜索本机对话",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    Spacer(Modifier.height(8.dp))

    val motion = MaterialTheme.motionScheme
    LazyColumn(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(state.conversations, key = { it.id }) { conv ->
            val selected = conv.id == state.currentConversation?.id
            Row(
                modifier = Modifier
                    .animateItem(
                        fadeInSpec = motion.fastEffectsSpec(),
                        fadeOutSpec = motion.fastEffectsSpec(),
                        placementSpec = motion.defaultSpatialSpec(),
                    )
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .selectable(selected = selected, role = Role.Tab, onClick = { onSelectConversation(conv.id) })
                        .heightIn(min = DalappSpacing.TouchTarget)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (conv.pinned) {
                        Icon(
                            Icons.Rounded.PushPin,
                            contentDescription = stringResource(R.string.drawer_conversation_pinned),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text = conv.title,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                ConversationActions(
                    title = conv.title,
                    pinned = conv.pinned,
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

@Composable
private fun ConversationActions(
    title: String,
    pinned: Boolean,
    onPin: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        DalappIconButton(Icons.Rounded.MoreVert, stringResource(R.string.drawer_conversation_actions, title), { expanded = true })
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(if (pinned) R.string.drawer_conversation_unpin else R.string.drawer_conversation_pin)) },
                leadingIcon = { Icon(Icons.Rounded.PushPin, contentDescription = null) },
                onClick = { expanded = false; onPin() },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.drawer_conversation_rename)) },
                leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                onClick = { expanded = false; onRename() },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.drawer_conversation_delete), color = MaterialTheme.colorScheme.error) },
                leadingIcon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                onClick = { expanded = false; onDelete() },
            )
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
