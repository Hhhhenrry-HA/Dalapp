package com.henry.dalapp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun DeviceList(
    devices: List<WebDevice>, imports: List<WebDevice>, retained: String?, pin: (() -> Unit)?,
    onLocal: () -> Unit, onOpen: (WebDevice) -> Unit, onDialog: (DeviceDialog) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxSize()) {
        Box(contentAlignment = Alignment.TopCenter) {
            LazyColumn(Modifier.widthIn(max = 640.dp).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 12.dp)) {
                        Text(stringResource(R.string.web_title), Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
                        if (pin != null) IconButton(onClick = pin) {
                            Icon(Icons.Rounded.AddToHomeScreen, stringResource(R.string.web_pin))
                        }
                    }
                }
                item {
                    Surface(onClick = onLocal, shape = RoundedCornerShape(24.dp), color = colors.surfaceContainer,
                        modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Surface(shape = CircleShape, color = colors.surfaceContainerHighest) {
                                Icon(Icons.Rounded.Smartphone, null, Modifier.size(44.dp).padding(10.dp))
                            }
                            Text(stringResource(R.string.web_local), Modifier.weight(1f).padding(horizontal = 12.dp),
                                style = MaterialTheme.typography.titleMedium)
                            Icon(Icons.Rounded.ChevronRight, null)
                        }
                    }
                }
                if (devices.isEmpty() && imports.isEmpty()) item {
                    Column(Modifier.fillMaxWidth().padding(top = 60.dp, bottom = 20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Surface(shape = RoundedCornerShape(32.dp), color = colors.secondaryContainer) {
                            Icon(Icons.Rounded.Devices, null, Modifier.padding(24.dp).size(48.dp))
                        }
                        Spacer(Modifier.height(24.dp))
                        Text(stringResource(R.string.web_first), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                        Text(stringResource(R.string.web_intro), Modifier.padding(top = 8.dp), color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                    }
                }
                items(devices, key = { it.root }) { device ->
                    DeviceRow(device, device.root == retained, { onOpen(device) }, onDialog)
                }
                item {
                    Button(onClick = { onDialog(DeviceDialog.Add) },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 56.dp)) {
                        Icon(Icons.Rounded.Add, null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.web_add), style = MaterialTheme.typography.titleMedium)
                    }
                }
                if (imports.isNotEmpty()) {
                    item { Text(stringResource(R.string.web_import), Modifier.padding(top = 20.dp), color = colors.onSurfaceVariant) }
                    items(imports) { DeviceRow(it, false, { onOpen(it) }, null) }
                }
            }
        }
    }
}

@Composable
private fun DeviceRow(device: WebDevice, retained: Boolean, open: () -> Unit, onDialog: ((DeviceDialog) -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    val host = device.root.substringAfter("://").removeSuffix("/")
    Surface(onClick = open, shape = RoundedCornerShape(24.dp),
        color = if (retained) colors.secondaryContainer else colors.surfaceContainer,
        modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = CircleShape, color = if (retained) colors.primary else colors.surfaceContainerHighest) {
                Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                    Icon(if (retained) Icons.Rounded.Forum else Icons.Rounded.Computer, null)
                }
            }
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(device.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (device.name != host) Text(host, style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (retained) Text(stringResource(R.string.web_continue), color = colors.primary, style = MaterialTheme.typography.labelLarge)
            if (onDialog != null) {
                var expanded by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { expanded = true }) {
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
            } else Icon(Icons.Rounded.ChevronRight, null, Modifier.padding(12.dp))
        }
    }
}
