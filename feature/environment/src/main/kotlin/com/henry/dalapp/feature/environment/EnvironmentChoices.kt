package com.henry.dalapp.feature.environment

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.ui.components.DalappSpacing

/** 远程助手自行管理会话。宿主负责登录和设备选择，不经过本机工作区的切换逻辑。 */
data class RemoteAssistantEntry(val action: String, val name: String, val open: () -> Unit)

@Composable
internal fun EnvironmentChoices(
    phoneSelected: Boolean,
    selectedServer: String?,
    serverCount: Int,
    remoteAssistants: List<RemoteAssistantEntry>,
    onPhone: () -> Unit,
    onSsh: () -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenFiles: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(DalappSpacing.Page),
        verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
    ) {
        item {
            SectionTitle(stringResource(R.string.workspace_default_title), stringResource(R.string.workspace_default_note))
        }
        item {
            WorkspaceChoice(
                title = "本机工作区", icon = Icons.Rounded.Smartphone, active = phoneSelected,
                onClick = onPhone, onOpenTerminal = onOpenTerminal, onOpenFiles = onOpenFiles,
            )
        }
        item {
            WorkspaceChoice(
                title = "SSH 工作区", icon = Icons.Rounded.Dns, active = selectedServer != null,
                detail = selectedServer ?: if (serverCount == 0) "添加 SSH 服务器" else "选择服务器（$serverCount 台）",
                trailing = if (serverCount == 0) Icons.Rounded.Add else Icons.Rounded.ChevronRight,
                onClick = onSsh, onOpenTerminal = onOpenTerminal, onOpenFiles = onOpenFiles,
            )
        }
        if (remoteAssistants.isNotEmpty()) {
            item {
                Column(Modifier.padding(top = 12.dp)) {
                    SectionTitle("远程助手", "打开远程对话和任务。")
                }
            }
            for (entry in remoteAssistants) {
                item {
                    Surface(
                        onClick = entry.open,
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        ChoiceLabel(Icons.Rounded.Computer, entry.action, entry.name, Icons.Rounded.ChevronRight)
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(title: String, detail: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary)
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkspaceChoice(
    title: String, icon: ImageVector, active: Boolean, detail: String? = null, trailing: ImageVector? = null,
    onClick: () -> Unit, onOpenTerminal: () -> Unit, onOpenFiles: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().semantics { selected = active },
        shape = RoundedCornerShape(20.dp),
        color = if (active) colors.secondaryContainer else colors.surfaceContainerLow,
    ) {
        Column {
            ChoiceLabel(icon, title, detail, trailing, active)
            if (active) {
                val actionColors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = colors.surface, contentColor = colors.primary,
                )
                FlowRow(
                    modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(onClick = onOpenTerminal, colors = actionColors) {
                        Icon(Icons.Rounded.Terminal, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("打开终端")
                    }
                    FilledTonalButton(onClick = onOpenFiles, colors = actionColors) {
                        Icon(Icons.Rounded.FolderOpen, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("浏览文件")
                    }
                }
            }
        }
    }
}

@Composable
private fun ChoiceLabel(icon: ImageVector, title: String, detail: String?, trailing: ImageVector?, active: Boolean = false) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (detail != null) {
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (active) Icon(Icons.Rounded.CheckCircle, stringResource(R.string.workspace_default_title), tint = MaterialTheme.colorScheme.primary)
        if (trailing != null) Icon(trailing, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
