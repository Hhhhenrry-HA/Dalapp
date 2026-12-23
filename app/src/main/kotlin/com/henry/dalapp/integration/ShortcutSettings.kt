package com.henry.dalapp.integration

import android.content.pm.ShortcutManager
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R

@Composable
internal fun ShortcutSettings(targets: List<SystemTarget>) {
    val context = LocalContext.current
    val directShare = rememberDirectShareEnabled()
    val manager = context.getSystemService(ShortcutManager::class.java)
    val pinSupported = withSystemShortcutService { manager?.isRequestPinShortcutSupported } == true
    var picking by rememberSaveable { mutableStateOf(false) }
    val priority = rememberShortcutPriority()
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        if (Build.VERSION.SDK_INT >= 29) {
            Row(
                Modifier.fillMaxWidth().toggleable(directShare, role = Role.Switch) {
                    setDirectShareEnabled(context, it)
                }.padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(stringResource(R.string.system_shortcut_direct_share), style = MaterialTheme.typography.titleMedium)
                    IntegrationHint(R.string.system_shortcut_direct_share_summary)
                }
                Switch(directShare, onCheckedChange = null)
            }
        }
        IntegrationHint(R.string.system_shortcut_pin_help)
        OutlinedButton(onClick = { picking = true }, enabled = pinSupported && targets.isNotEmpty()) {
            Text(stringResource(R.string.system_shortcut_pin))
        }
        if (!pinSupported) IntegrationHint(R.string.system_shortcut_pin_unsupported)
        else if (targets.isEmpty()) IntegrationHint(R.string.system_shortcut_no_targets)

        if (directShare && targets.isNotEmpty()) {
            Text(stringResource(R.string.system_shortcut_priority_title), style = MaterialTheme.typography.titleMedium)
            IntegrationHint(R.string.system_shortcut_priority_help)
            targets.distinctBy { it.id }.forEach { target ->
                val checked = target.id in priority
                Row(
                    Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) {
                        val next = if (checked) priority.filterNot { it == target.id }
                        else priority + target.id
                        setShortcutPriority(context, next)
                    }.padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(target.displayName)
                        Text(target.device, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked, onCheckedChange = null)
                }
            }
        }

        IntegrationHint(R.string.system_shortcut_tile_help)
        if (Build.VERSION.SDK_INT >= 33) {
            OutlinedButton(onClick = { requestDalappTile(context) }) {
                Text(stringResource(R.string.system_shortcut_add_tile))
            }
        }
        IntegrationHint(R.string.system_shortcut_widget_help)
    }
    if (picking) {
        AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text(stringResource(R.string.system_shortcut_pin)) },
            text = {
                if (targets.isEmpty()) IntegrationHint(R.string.system_shortcut_no_targets)
                else LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(targets.distinctBy { it.id }, key = { it.id }) { target ->
                        ListItem(
                            headlineContent = { Text(target.displayName) },
                            supportingContent = { Text(target.device) },
                            modifier = Modifier.clickable {
                                picking = false
                                val accepted = withSystemShortcutService {
                                    manager?.requestPinShortcut(SystemShortcutSpec(target).build(context), null)
                                }
                                if (accepted != true) {
                                    Toast.makeText(context, R.string.system_shortcut_pin_rejected, Toast.LENGTH_SHORT).show()
                                }
                            },
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { picking = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

@Composable
private fun IntegrationHint(res: Int) {
    Text(stringResource(res), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
