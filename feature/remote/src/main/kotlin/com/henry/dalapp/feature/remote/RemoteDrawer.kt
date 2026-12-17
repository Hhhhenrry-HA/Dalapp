package com.henry.dalapp.feature.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.dsh.DshLinkStatus
import com.henry.dalapp.ui.components.DalappSpacing

/**
 * 侧栏顶部的模式切换：本机，或某台保存过的远程 AI（显示用户起的名字）。
 * 「本机」指 Dalapp 自己的 AI 在手机上运行；它在哪执行命令（本机 / SSH 服务器）是另一回事，见执行环境卡片。
 */
@Composable
fun ModeSwitcher(
    localName: String,
    connections: List<RemoteConnection>,
    activeId: String?,
    onSelect: (String?) -> Unit,
    onAddRemote: () -> Unit,
    onManageRemote: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    val active = connections.firstOrNull { it.id == activeId }
    Box(modifier) {
        Surface(
            onClick = { open = true },
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = DalappSpacing.TouchTarget)
                    .padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    if (active == null) Icons.Rounded.PhoneAndroid else Icons.Rounded.Computer,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = active?.name ?: "本机",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(Icons.Rounded.ExpandMore, contentDescription = "切换", modifier = Modifier.size(18.dp))
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            ModeItem(
                icon = Icons.Rounded.PhoneAndroid,
                title = "本机",
                subtitle = "$localName 在这台手机上运行",
                selected = active == null,
                onClick = { open = false; onSelect(null) },
            )
            connections.forEach { c ->
                ModeItem(
                    icon = Icons.Rounded.Computer,
                    title = c.name,
                    subtitle = null,
                    selected = c.id == activeId,
                    onClick = { open = false; onSelect(c.id) },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                leadingIcon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                text = { Text("连接远程 AI…") },
                onClick = { open = false; onAddRemote() },
            )
            if (connections.isNotEmpty()) {
                DropdownMenuItem(
                    leadingIcon = { Icon(Icons.Rounded.Settings, contentDescription = null) },
                    text = { Text("管理远程 AI") },
                    onClick = { open = false; onManageRemote() },
                )
            }
        }
    }
}

@Composable
private fun ModeItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        leadingIcon = { Icon(icon, contentDescription = null) },
        trailingIcon = { if (selected) Icon(Icons.Rounded.Check, contentDescription = "当前") },
        text = {
            Column {
                Text(title, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                if (subtitle != null) {
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        onClick = onClick,
    )
}

/** 远程模式下侧栏的会话列表（放进侧栏的 LazyColumn）。 */
fun LazyListScope.remoteSessionItems(
    state: RemoteConnectionState,
    onOpen: (String) -> Unit,
) {
    if (!state.sessionsLoaded) {
        item(key = "remote-loading") {
            Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                if (state.status == DshLinkStatus.Unauthorized) {
                    Text("登录已失效", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                } else {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            }
        }
        return
    }
    if (state.sessions.isEmpty()) {
        item(key = "remote-empty") {
            Text(
                "还没有会话",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(12.dp),
            )
        }
        return
    }
    items(state.sessions, key = { "remote-${it.id}" }) { session ->
        val selected = session.id == state.chat?.sessionId
        Row(
            modifier = Modifier
                .animateItem()
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                .selectable(selected = selected, role = Role.Tab, onClick = { onOpen(session.id) })
                .heightIn(min = DalappSpacing.TouchTarget)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = session.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            when {
                session.needsAttention -> Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.tertiaryContainer) {
                    Text(
                        "等你确认",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                session.running -> Box(
                    Modifier.size(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary),
                )
            }
        }
    }
}
