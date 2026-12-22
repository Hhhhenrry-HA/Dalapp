package com.henry.dalapp.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material.icons.rounded.Add
import com.henry.dalapp.feature.chat.AssistantActivity
import com.henry.dalapp.feature.chat.AssistantPresence
import com.henry.dalapp.feature.chat.PresenceLabel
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.ui.semantics.semantics
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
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
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.storage.AssistantSidebarOrder
import com.henry.dalapp.feature.chat.R as ChatR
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
    updateAction: @Composable () -> Unit,
    onSelectConversation: (String) -> Unit,
    groups: List<GroupThread>,
    selectedGroup: String?,
    onSelectGroup: (String) -> Unit,
    onCreateGroup: () -> Unit,
    onCreateAssistant: () -> Unit,
    onMoveAssistant: (id: String, upward: Boolean, visible: List<String>) -> Unit,
    onDeleteConversation: (String) -> Unit,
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
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.assistant_drawer_title),
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp).semantics { heading() },
                    )
                }
                var createMenu by remember { mutableStateOf(false) }
                Box {
                    FilledTonalIconButton(
                        onClick = { createMenu = true }, enabled = localReady,
                        colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = drawerFill(), contentColor = colors.onSurface),
                        modifier = Modifier.size(DalappSpacing.TouchTarget),
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.drawer_new), modifier = Modifier.size(24.dp))
                    }
                    DropdownMenu(expanded = createMenu, onDismissRequest = { createMenu = false }) {
                        DropdownMenuItem(text = { Text(stringResource(ChatR.string.assistant_create_action)) },
                            onClick = { createMenu = false; onCreateAssistant() })
                        DropdownMenuItem(text = { Text(stringResource(ChatR.string.group_create)) },
                            onClick = { createMenu = false; onCreateGroup() })
                    }
                }
            }

            AssistantList(
                state = state,
                activities = activities,
                ready = localReady,
                hosts = hosts.filter { it.paired }, selectedHost = selectedHost,
                groups = groups, selectedGroup = selectedGroup, onSelectGroup = onSelectGroup,
                onSelectConversation = onSelectConversation,
                onMoveAssistant = onMoveAssistant,
                onDeleteConversation = onDeleteConversation,
                onNavigate = onNavigate,
            )
            LocalTasksButton { onNavigate(Route.Tasks()) }
            DevicesButton { onNavigate(Route.Environments) }
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { onNavigate(Route.Settings) }, modifier = Modifier.heightIn(min = DalappSpacing.TouchTarget)) {
                    Icon(Icons.Rounded.Settings, null, Modifier.size(20.dp), tint = colors.onSurface)
                    Text(stringResource(R.string.assistant_drawer_settings), Modifier.padding(start = 8.dp), color = colors.onSurface)
                }
                updateAction()
            }
        }
    }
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
private fun DevicesButton(onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = DalappSpacing.TouchTarget).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Rounded.Dns, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
        Text(stringResource(R.string.assistant_drawer_devices), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Icon(Icons.Rounded.ChevronRight, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ColumnScope.AssistantList(
    state: ShellUiState,
    activities: Map<String, AssistantActivity>,
    ready: Boolean,
    hosts: List<com.henry.dalapp.storage.HostDevice>,
    groups: List<GroupThread>,
    selectedGroup: String?,
    onSelectGroup: (String) -> Unit,
    selectedHost: String?,
    onSelectConversation: (String) -> Unit,
    onMoveAssistant: (id: String, upward: Boolean, visible: List<String>) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onNavigate: (Route) -> Unit,
) {
    var deleteId by remember { mutableStateOf<String?>(null) }
    val closeDialog = { deleteId = null }

    // 搜索入口：进全文搜索页。抽屉里不放输入框——抽屉打开时会把焦点移进来，输入框会抢到焦点弹出键盘。
    Row(
        modifier = Modifier
            .padding(top = 4.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(drawerFill())
            .clickable(onClick = { onNavigate(Route.Search()) }, role = Role.Button)
            .heightIn(min = 44.dp)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(R.string.assistant_drawer_search), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }

    val local = remember(state.conversations) { state.conversations.associateBy { it.id } }
    val hosted = remember(hosts) { buildMap {
        for (host in hosts) for (assistant in host.assistants) {
            put(HostedId(host.serverId, assistant.id).key, host to assistant)
        }
    } }
    val ordered = remember(local, hosted, state.settings.assistantSidebarOrder) {
        val fallback = local.values.sortedWith(compareBy({ it.createdAt }, { it.id })).map { it.id } + hosted.keys
        AssistantSidebarOrder.reconcile(state.settings.assistantSidebarOrder.orEmpty(), fallback)
    }
    val current = state.currentConversation.takeIf { selectedHost == null && selectedGroup == null }
    val motion = MaterialTheme.motionScheme
    LazyColumn(
        modifier = Modifier.weight(1f).padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (ready && ordered.isEmpty() && groups.isEmpty()) {
            item(key = "assistant-list-empty") {
                Text(stringResource(R.string.assistant_drawer_empty), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(12.dp))
            }
        }
        items(groups, key = { "group:${it.id}" }) { group ->
            val profile = group.profile
            if (profile != null) {
                val selected = group.id == selectedGroup
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(if (selected) drawerSelected() else Color.Transparent)
                        .clickable(role = Role.Tab) { onSelectGroup(group.id) }.semantics { this.selected = selected }
                        .heightIn(min = DalappSpacing.TouchTarget).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Rounded.Forum, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Column(Modifier.weight(1f)) {
                        Text(profile.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(stringResource(ChatR.string.group_member_count, profile.members.size),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        itemsIndexed(ordered, key = { _, id -> if (id in local) "assistant:$id" else id }) { index, id ->
            val phone = local[id]
            val remote = hosted[id]
            val title = remote?.second?.name ?: checkNotNull(phone).title
            val location = remote?.first?.name ?: if (hosts.isEmpty()) null else stringResource(R.string.host_phone)
            val presence = when {
                remote == null -> AssistantPresence.local(activities[id])
                remote.first.outdated -> AssistantPresence.UPGRADE
                !remote.first.online && !remote.first.connectionChecked -> AssistantPresence.CONNECTING
                !remote.first.online -> AssistantPresence.OFFLINE
                else -> AssistantPresence.hosted(remote.second.active)
            }
            AssistantRow(
                title = title,
                selected = id == (if (remote == null) current?.id else selectedHost),
                modifier = Modifier.animateItem(
                    fadeInSpec = motion.fastEffectsSpec(),
                    fadeOutSpec = motion.fastEffectsSpec(),
                    placementSpec = motion.defaultSpatialSpec(),
                ),
                onOpen = { onSelectConversation(id) },
                canMoveUp = ready && index > 0,
                canMoveDown = ready && index < ordered.lastIndex,
                onMove = { upward -> onMoveAssistant(id, upward, ordered) },
                onDelete = if (phone == null) null else ({ deleteId = id }),
                status = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PresenceLabel(presence)
                        if (location != null) Text(location, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
            )
        }
    }

    val assistant = deleteId?.let(local::get)
    if (assistant != null) {
        val blocked = assistant.id in activities || activities.values.any { it.issuerId == assistant.id }
        AlertDialog(
            onDismissRequest = closeDialog,
            title = { Text(stringResource(R.string.assistant_drawer_delete_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.assistant_drawer_delete_body, assistant.title))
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
                    onClick = { closeDialog(); onDeleteConversation(assistant.id) },
                    enabled = !blocked,
                    modifier = Modifier.heightIn(min = DalappSpacing.TouchTarget),
                ) {
                    Text(stringResource(R.string.assistant_drawer_delete),
                        color = if (blocked) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                }
            },
        )
    }
}
/** Keep the menu independent of the title so a menu tap cannot open the chat. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AssistantRow(
    title: String,
    selected: Boolean,
    modifier: Modifier,
    onOpen: () -> Unit,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onMove: (Boolean) -> Unit,
    onDelete: (() -> Unit)?,
    status: @Composable () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val upLabel = stringResource(R.string.drawer_assistant_move_up)
    val downLabel = stringResource(R.string.drawer_assistant_move_down)
    val deleteLabel = stringResource(R.string.assistant_drawer_delete)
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
                    customActions = buildList {
                        if (canMoveUp) add(CustomAccessibilityAction(upLabel) { onMove(true); true })
                        if (canMoveDown) add(CustomAccessibilityAction(downLabel) { onMove(false); true })
                        if (onDelete != null) add(CustomAccessibilityAction(deleteLabel) { onDelete(); true })
                    }
                }
                .heightIn(min = DalappSpacing.TouchTarget)
                .padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                status()
            }
        }
        Box {
            IconButton(onClick = { expanded = true }, modifier = Modifier.size(DalappSpacing.TouchTarget)) {
                Icon(Icons.Rounded.MoreHoriz, stringResource(R.string.drawer_conversation_actions, title),
                    Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(
                    text = { Text(upLabel) },
                    leadingIcon = { Icon(Icons.Rounded.ArrowUpward, contentDescription = null) },
                    enabled = canMoveUp,
                    onClick = { expanded = false; onMove(true) },
                )
                DropdownMenuItem(
                    text = { Text(downLabel) },
                    leadingIcon = { Icon(Icons.Rounded.ArrowDownward, contentDescription = null) },
                    enabled = canMoveDown,
                    onClick = { expanded = false; onMove(false) },
                )
                if (onDelete != null) DropdownMenuItem(
                    text = { Text(deleteLabel, color = MaterialTheme.colorScheme.error) },
                    leadingIcon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                    onClick = { expanded = false; onDelete() },
                )
            }
        }
    }
}
