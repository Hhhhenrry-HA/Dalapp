package com.henry.dalapp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun DeviceList(
    devices: List<WebDevice>, imports: List<WebDevice>, active: String?, retained: Set<String>, pin: (() -> Unit)?,
    onLocal: () -> Unit, onOpen: (WebDevice) -> Unit, onDialog: (DeviceDialog) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(Modifier.widthIn(max = 640.dp).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 56.dp)) {
                        Text(stringResource(R.string.web_title), Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
                        if (pin != null) IconButton(onClick = pin, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Rounded.AddToHomeScreen, stringResource(R.string.web_pin))
                        }
                    }
                }
                item {
                    DeviceCard(Icons.Rounded.Smartphone, stringResource(R.string.web_local), stringResource(R.string.web_local_summary),
                        active == null, false, onLocal)
                }
                if (devices.isEmpty() && imports.isEmpty()) {
                    item {
                        Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.secondaryContainer) {
                            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Icon(Icons.Rounded.Devices, null, Modifier.size(32.dp))
                                Text(stringResource(R.string.web_first), style = MaterialTheme.typography.titleLarge)
                                Text(stringResource(R.string.web_intro), style = MaterialTheme.typography.bodyMedium)
                                AddDeviceButton { onDialog(DeviceDialog.Add) }
                            }
                        }
                    }
                } else {
                    item {
                        Text(stringResource(R.string.web_remote_section), Modifier.padding(top = 12.dp, bottom = 4.dp),
                            color = colors.onSurfaceVariant, style = MaterialTheme.typography.titleSmall)
                    }
                    items(devices, key = { it.root }) { device ->
                        DeviceCard(Icons.Rounded.Computer, device.name, device.root.substringAfter("://").removeSuffix("/"),
                            active == device.root, device.root in retained, { onOpen(device) }) {
                            DeviceActions(device, onDialog)
                        }
                    }
                    item { AddDeviceButton { onDialog(DeviceDialog.Add) } }
                    if (imports.isNotEmpty()) {
                        item {
                            Text(stringResource(R.string.web_import), Modifier.padding(top = 12.dp, bottom = 4.dp),
                                color = colors.onSurfaceVariant, style = MaterialTheme.typography.titleSmall)
                        }
                        items(imports, key = { it.root }) { device ->
                            DeviceCard(Icons.Rounded.Computer, device.name, device.root.substringAfter("://").removeSuffix("/"),
                                false, false, { onOpen(device) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AddDeviceButton(onClick: () -> Unit) {
    Button(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Icon(Icons.Rounded.Add, null)
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.web_add))
    }
}

@Composable
private fun DeviceCard(icon: ImageVector, name: String, detail: String, active: Boolean, retained: Boolean,
    open: () -> Unit, actions: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.large, color = if (active) colors.secondaryContainer else colors.surfaceContainer) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Surface(onClick = open, color = androidx.compose.ui.graphics.Color.Transparent, modifier = Modifier.weight(1f)) {
                Row(Modifier.heightIn(min = 64.dp).padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(icon, null, Modifier.size(24.dp))
                    Column(Modifier.weight(1f)) {
                        Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (name != detail) Text(detail, style = MaterialTheme.typography.bodyMedium,
                            color = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (active || retained) Text(stringResource(if (retained) R.string.web_continue else R.string.web_current),
                            color = if (active) colors.onSecondaryContainer else colors.primary,
                            style = MaterialTheme.typography.labelLarge)
                    }
                    if (active || actions == null) Icon(if (active) Icons.Rounded.Check else Icons.Rounded.ChevronRight, null)
                }
            }
            if (actions != null) Box(Modifier.padding(end = 4.dp)) { actions() }
        }
    }
}

@Composable
private fun DeviceActions(device: WebDevice, onDialog: (DeviceDialog) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }
    IconButton(onClick = { expanded = true }, modifier = Modifier.size(48.dp)) {
        Icon(Icons.Rounded.MoreVert, stringResource(R.string.web_manage, device.name))
    }
    DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
        @Composable fun Entry(label: Int, icon: ImageVector, action: DeviceDialog) {
            val color = if (action is DeviceDialog.Remove) colors.error else colors.onSurface
            DropdownMenuItem(text = { Text(stringResource(label), color = color) },
                leadingIcon = { Icon(icon, null, tint = color) },
                onClick = { expanded = false; onDialog(action) })
        }
        Entry(R.string.web_rename, Icons.Rounded.Edit, DeviceDialog.Rename(device))
        Entry(R.string.web_login, Icons.Rounded.Key, DeviceDialog.Login(device))
        Entry(R.string.web_remove, Icons.Rounded.DeleteOutline, DeviceDialog.Remove(device))
    }
}
