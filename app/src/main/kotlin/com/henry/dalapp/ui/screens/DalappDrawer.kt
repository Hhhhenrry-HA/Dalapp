package com.henry.dalapp.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.feature.remote.ModeSwitcher
import com.henry.dalapp.feature.remote.RemoteConnection
import com.henry.dalapp.feature.remote.RemoteConnectionState
import com.henry.dalapp.feature.remote.remoteSessionItems
import com.henry.dalapp.feature.shell.ShellUiState
import com.henry.dalapp.ui.navigation.Route
import com.henry.dalapp.update.DrawerUpdateFooter
import com.henry.dalapp.update.UpdateCheckState
import com.henry.dalapp.update.UpdateDownload
import com.henry.dalapp.update.UpdateInstallState
import java.io.File

@Composable
fun DalappDrawerContent(
    state: ShellUiState,
    remote: RemoteConnectionState?,
    remoteConnections: List<RemoteConnection>,
    updateCheckState: UpdateCheckState,
    updateInstallState: UpdateInstallState,
    onCheckUpdate: () -> Unit,
    onStartUpdate: (UpdateDownload) -> Unit,
    onInstallUpdate: (File) -> Unit,
    onCancelUpdateDownload: () -> Unit,
    onOpenDevices: (() -> Unit)?,
    onSelectMode: (String?) -> Unit,
    onSelectConversation: (String) -> Unit,
    onNewChat: () -> Unit,
    onPinConversation: (String) -> Unit,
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
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            // 顶部：模式切换（本机 / 远程）与新建按钮
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onOpenDevices != null) {
                    androidx.compose.material3.TextButton(onClick = onOpenDevices, modifier = Modifier.weight(1f)) {
                        Text("本机 · 切换设备", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Icon(Icons.Rounded.KeyboardArrowDown, null)
                    }
                } else ModeSwitcher(
                    localName = state.settings.assistantName,
                    connections = remoteConnections,
                    activeId = remote?.connection?.id,
                    onSelect = onSelectMode,
                    onAddRemote = { onNavigate(Route.RemoteConnect) },
                    onManageRemote = { onNavigate(Route.RemoteConnect) },
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    onClick = if (remote != null) onNewRemoteSession else onNewChat,
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (remote != null) "新会话" else "新对话", style = MaterialTheme.typography.labelMedium)
                    }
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
                LocalConversations(state, onSelectConversation, onPinConversation, onDeleteConversation, onNavigate)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DrawerUpdateFooter(
                    checkState = updateCheckState,
                    installState = updateInstallState,
                    onCheckUpdate = onCheckUpdate,
                    onStartUpdate = onStartUpdate,
                    onInstallReady = onInstallUpdate,
                    onCancelDownload = onCancelUpdateDownload,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { onNavigate(Route.Settings) }) {
                    Icon(Icons.Rounded.Settings, contentDescription = "设置")
                }
            }
        }
    }
}

/** 本机模式：搜索、本机对话列表、执行环境卡片。 */
@Composable
private fun ColumnScope.LocalConversations(
    state: ShellUiState,
    onSelectConversation: (String) -> Unit,
    onPinConversation: (String) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onNavigate: (Route) -> Unit,
) {
    // 搜索入口：进全文搜索页。抽屉里不放输入框——抽屉打开时会把焦点移进来，输入框会抢到焦点弹出键盘。
    Surface(
        onClick = { onNavigate(Route.Search) },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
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
                text = "搜索聊天记录",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    Spacer(Modifier.height(8.dp))

    LazyColumn(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(state.conversations, key = { it.id }) { conv ->
            val selected = conv.id == state.currentConversation?.id
            Row(
                modifier = Modifier
                    .animateItem()
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(
                        if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                    )
                    .clickable { onSelectConversation(conv.id) }
                    .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = conv.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { onPinConversation(conv.id) }, modifier = Modifier.size(28.dp)) {
                    Icon(
                        Icons.Rounded.PushPin,
                        contentDescription = "置顶",
                        tint = if (conv.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                        modifier = Modifier.size(15.dp),
                    )
                }
                IconButton(onClick = { onDeleteConversation(conv.id) }, modifier = Modifier.size(28.dp)) {
                    Icon(
                        Icons.Rounded.DeleteOutline,
                        contentDescription = "删除",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        }
    }

    // 当前执行环境：一眼看到在哪儿跑，点进去切换
    Surface(
        onClick = { onNavigate(Route.Environments) },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                Icons.Rounded.Terminal,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "执行环境",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = if (state.workspaceStatus.kind == EnvironmentKind.SSH_REMOTE) "SSH 服务器 · ${state.workspaceStatus.name}" else "本机",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        if (state.workspaceStatus.ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    ),
            )
        }
    }
}
