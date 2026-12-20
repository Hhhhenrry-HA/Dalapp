package com.henry.dalapp.feature.environment

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.henry.dalapp.ui.components.DalappSpacing

/** DSH 网页连接由宿主管理，不参与 Dalapp 助手或 SSH 设备的选择。 */
data class DshWebEntry(val action: String, val open: () -> Unit)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EnvironmentChoices(
    localAssistants: Map<String, String>,
    dsh: DshWebEntry,
    onAddServer: () -> Unit,
    onOpenLocalTerminal: (String) -> Unit,
    onOpenLocalFiles: (String) -> Unit,
    modifier: Modifier = Modifier,
    servers: LazyListScope.() -> Unit,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(DalappSpacing.Page),
        verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
    ) {
        item("local_devices") { DeviceSectionTitle(stringResource(R.string.devices_local)) }
        if (localAssistants.isEmpty()) item("no_local_assistants") {
            Text(stringResource(R.string.devices_local_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(localAssistants.orderedEntries(), key = { "local:${it.key}" }) { (id, _) ->
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(assistantDeviceName(id, localAssistants), style = MaterialTheme.typography.titleMedium)
                    DeviceFileTerminalActions(
                        onOpenFiles = { onOpenLocalFiles(id) },
                        onOpenTerminal = { onOpenLocalTerminal(id) },
                    )
                }
            }
        }
        item("ssh_devices") {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically) {
                DeviceSectionTitle(stringResource(R.string.devices_ssh))
                TextButton(onClick = onAddServer) {
                    Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                    Text(stringResource(R.string.devices_add_ssh))
                }
            }
        }
        servers()
        item("dsh_web") {
            DeviceSectionTitle(stringResource(R.string.devices_dsh))
            TextButton(onClick = dsh.open) {
                Icon(Icons.Rounded.Computer, null, Modifier.padding(end = 8.dp).size(20.dp))
                Text(dsh.action)
            }
        }
    }
}

@Composable
private fun DeviceSectionTitle(title: String) {
    Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DeviceFileTerminalActions(onOpenFiles: () -> Unit, onOpenTerminal: () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        FilledTonalButton(onClick = onOpenFiles) {
            Icon(Icons.Rounded.FolderOpen, null, Modifier.padding(end = 6.dp).size(20.dp))
            Text(stringResource(R.string.devices_files))
        }
        FilledTonalButton(onClick = onOpenTerminal) {
            Icon(Icons.Rounded.Terminal, null, Modifier.padding(end = 6.dp).size(20.dp))
            Text(stringResource(R.string.devices_terminal))
        }
    }
}

internal fun Map<String, String>.orderedEntries() = entries.sortedWith(compareBy({ it.value }, { it.key }))

@Composable
internal fun assistantDeviceName(id: String, localAssistants: Map<String, String>): String {
    val name = localAssistants.getValue(id)
    return if (localAssistants.values.count { it == name } > 1) {
        stringResource(R.string.devices_assistant_same_name, name, id)
    } else name
}
