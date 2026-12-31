package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import com.henry.dalapp.ui.navigation.Route

@Composable
internal fun DevicesScreen(resident: AndroidResident, inbox: Inbox, navigate: (Route) -> Unit, back: () -> Unit) {
    var local by remember { mutableStateOf<JsonObject?>(null) }
    var pending by remember { mutableStateOf<JsonObject?>(null) }
    local?.let { account ->
        SshTerminal(rememberDevices(resident, load = false), account) { local = null }
        return
    }
    pending?.let { account ->
        AlertDialog(onDismissRequest = { pending = null },
            title = { Text(stringResource(R.string.terminal_local_title, account.string("id"))) },
            text = { Text(stringResource(R.string.terminal_local_info)) },
            confirmButton = { TextButton({ pending = null; local = account }) {
                Text(stringResource(R.string.terminal_local_open))
            } },
            dismissButton = { TextButton({ pending = null }) { Text(stringResource(android.R.string.cancel)) } })
    }
    SubPageScaffold(stringResource(R.string.assistant_drawer_devices), back) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding)
            .verticalScroll(rememberScrollState()).padding(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page)) {
            PreferenceBlock {
                LinkRow(Icons.Rounded.Dns, R.string.ext_ssh_accounts, stringResource(R.string.ext_ssh_scope)) { navigate(Route.Ssh) }
                LinkRow(Icons.Rounded.Extension, R.string.settings_mcp) { navigate(Route.Mcp) }
                LinkRow(Icons.Rounded.Web, R.string.home_dsh) { navigate(Route.Dsh) }
            }
            SectionCard(stringResource(R.string.web_local)) {
                PhoneHostEntry(resident, inbox)
                inbox.friends.forEach { friend ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { navigate(Route.Workspace(friend.key)) }, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.workspace_title_for_assistant, friend.name))
                        }
                        FilledTonalButton(onClick = {
                            pending = buildJsonObject { put("id", friend.name); put("assistant", friend.key) }
                        }) {
                            Icon(Icons.Rounded.Terminal, null, Modifier.padding(end = 6.dp).size(20.dp))
                            Text(stringResource(R.string.devices_terminal))
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SshAccountsScreen(resident: AndroidResident, inbox: Inbox, back: () -> Unit) {
    val devices = rememberDevices(resident)
    val context = LocalContext.current
    var files by remember { mutableStateOf<JsonObject?>(null) }
    var terminal by remember { mutableStateOf<JsonObject?>(null) }
    var vps by remember { mutableStateOf<JsonObject?>(null) }
    vps?.let { account ->
        VpsScreen(devices, account) { vps = null }
        return
    }
    terminal?.let { server ->
        SshTerminal(devices, server) { terminal = null }
        return
    }
    files?.let { server ->
        RemoteFiles(devices, server) { files = null; devices.issue = 0 }
        return
    }
    var editing by remember { mutableStateOf<JsonObject?>(null) }
    var removing by remember { mutableStateOf<JsonObject?>(null) }
    var granting by remember { mutableStateOf<JsonObject?>(null) }
    SubPageScaffold(stringResource(R.string.ext_ssh_accounts), back) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding)
            .verticalScroll(rememberScrollState()).padding(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page)) {
            SectionCard(stringResource(R.string.ext_ssh_accounts), stringResource(R.string.ext_ssh_scope)) {
                OutlinedButton(enabled = !devices.busy, onClick = { devices.issue = 0; editing = buildJsonObject {} }) {
                    Text(stringResource(R.string.ext_ssh_new))
                }
                devices.Status()
                if (devices.issue != 0 && !devices.busy) {
                    TextButton(onClick = { devices.request("list") }) {
                        Text(stringResource(R.string.ext_ssh_refresh))
                    }
                }
            }
            devices.accounts.forEach { row ->
                val name = row.string("name")
                SectionCard(name.ifBlank { row.string("id") },
                    listOf(row.string("id").takeIf { name.isNotBlank() }, row.string("pin").takeIf { it.isNotBlank() })
                        .filterNotNull().joinToString("\n")) {
                    if (!row.flag("ready")) {
                        Text(stringResource(when {
                            row.flag("invalid_root") -> R.string.ssh_root_invalid
                            row.flag("stored") -> R.string.ext_ssh_pending
                            else -> R.string.ext_ssh_missing_secret
                        }))
                    } else {
                        val count = row.getValue("shell").jsonObject.getValue("grant").jsonArray.size
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !devices.busy,
                            onClick = { devices.issue = 0; granting = row },
                        ) {
                            val summary = if (count == 0) stringResource(R.string.ext_none)
                                else stringResource(R.string.ext_authorized, count)
                            Text(stringResource(R.string.ext_ssh_shell_summary, summary))
                        }
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(enabled = !devices.busy, onClick = { vps = row }) {
                                Icon(Icons.Rounded.Dns, null, Modifier.padding(end = 6.dp).size(20.dp))
                                Text(stringResource(R.string.vps_manage))
                            }
                            FilledTonalButton(enabled = !devices.busy, onClick = { files = row }) {
                                Text(stringResource(R.string.devices_files))
                            }
                            FilledTonalButton(enabled = !devices.busy, onClick = { devices.issue = 0; terminal = row }) {
                                Icon(Icons.Rounded.Terminal, null, Modifier.padding(end = 6.dp).size(20.dp))
                                Text(stringResource(R.string.devices_terminal))
                            }
                            TextButton(enabled = !devices.busy, onClick = {
                                devices.request("test_account", { put("account", row.string("id")); put("pin", row.string("pin")) }) {
                                    android.widget.Toast.makeText(context,
                                        context.getString(R.string.devices_ssh_test_success, row.string("id")),
                                        android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }) { Text(stringResource(R.string.devices_ssh_test)) }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(enabled = !devices.busy, onClick = { removing = row }) {
                            Text(stringResource(R.string.ext_ssh_remove))
                        }
                        TextButton(enabled = !devices.busy, onClick = { devices.issue = 0; editing = row }) {
                            Text(stringResource(if (row.flag("ready")) R.string.host_edit_connection else R.string.ext_ssh_check_host))
                        }
                    }
                }
            }
        }
    }
    granting?.let { ShellGrantDialog(devices, inbox, it) { granting = null } }
    editing?.let { LoginDialog(devices, it.takeIf { row -> row.isNotEmpty() }, { editing = null }) { editing = null } }
    removing?.let { row ->
        AlertDialog(onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.ext_ssh_remove_confirm, row.string("id"))) },
            confirmButton = { TextButton(onClick = {
                removing = null
                devices.request("forget_account", { put("account", row.string("id")); put("pin", row.string("pin")) })
            }) { Text(stringResource(R.string.ext_ssh_remove)) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(android.R.string.cancel)) } })
    }
}

@Composable
private fun ShellGrantDialog(devices: DeviceList, inbox: Inbox, row: JsonObject, dismiss: () -> Unit) {
    val seen = row.getValue("shell").jsonObject
    val granted = remember(seen) { seen.getValue("grant").jsonArray.map { it.jsonPrimitive.content }.toSet() }
    var selection by remember(seen) { mutableStateOf(granted) }
    val adding = selection.any { it !in granted }
    val ready = !devices.busy && !inbox.loading && !inbox.failed
    AlertDialog(
        onDismissRequest = { if (!devices.busy) dismiss() },
        title = { Text(stringResource(R.string.ext_ssh_shell_title)) },
        text = {
            DalappDialogBody {
                Text(row.string("id"))
                Text(row.string("pin"), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.ext_ssh_shell_warning), color = MaterialTheme.colorScheme.error)
                Text(stringResource(R.string.ext_ssh_shell_scope))
                when {
                    inbox.failed -> TextButton(onClick = inbox.retry) { Text(stringResource(R.string.inbox_load_failed)) }
                    inbox.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    inbox.friends.isEmpty() -> Text(stringResource(R.string.ext_ssh_empty_contacts))
                    else -> inbox.friends.forEach { friend ->
                        val checked = friend.key in selection
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .toggleable(checked, role = Role.Checkbox, enabled = ready) { allow ->
                                    selection = if (allow) selection + friend.key else selection - friend.key
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(friend.name + " · " + friend.key.takeLast(6), Modifier.weight(1f))
                            Checkbox(checked, null)
                        }
                    }
                }
                devices.Status()
            }
        },
        confirmButton = {
            TextButton(enabled = ready && selection != granted, onClick = {
                devices.request("ssh_grant", {
                    put("account", row.string("id"))
                    put("pin", row.string("pin"))
                    put("seen", seen)
                    putJsonArray("grant") { selection.forEach { add(it) } }
                }) { dismiss() }
            }) {
                val label = when {
                    adding || granted.isEmpty() -> R.string.ext_ssh_shell_allow
                    selection.isEmpty() -> R.string.ext_ssh_shell_revoke
                    else -> R.string.ext_save
                }
                Text(stringResource(label))
            }
        },
        dismissButton = {
            TextButton(enabled = !devices.busy, onClick = dismiss) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

@Composable
internal fun LoginDialog(devices: DeviceList, previous: JsonObject?, cancel: () -> Unit, saved: (String) -> Unit) {
    var name by remember { mutableStateOf(previous?.string("name").orEmpty()) }
    var host by remember { mutableStateOf(previous?.string("host").orEmpty()) }
    var port by remember { mutableStateOf(previous?.string("port") ?: "22") }
    var user by remember { mutableStateOf(previous?.string("user") ?: "root") }
    var root by remember { mutableStateOf(previous?.string("root").orEmpty()) }
    val canReuse = previous != null && previous.flag("stored") && host == previous.string("host") &&
        port == previous.string("port") && user == previous.string("user")
    var keepSecret by remember { mutableStateOf(canReuse) }
    val reuse = keepSecret && canReuse
    var probe by remember { mutableStateOf<JsonObject?>(null) }
    var password by remember { mutableStateOf("") }
    var privateKey by remember { mutableStateOf("") }
    var useKey by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            reading = true
            privateKey = ""
            devices.issue = 0
            scope.launch {
                try {
                    val bytes = withContext(Dispatchers.IO) {
                        val buffer = ByteArray(256 * 1024 + 1)
                        try {
                            val size = checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                                var count = 0
                                while (count < buffer.size) {
                                    val n = input.read(buffer, count, buffer.size - count)
                                    if (n < 0) break
                                    check(n > 0)
                                    count += n
                                }
                                count
                            }
                            if (size == buffer.size) null else buffer.decodeToString(0, size, throwOnInvalidSequence = true)
                        } finally { buffer.fill(0) }
                    }
                    when {
                        bytes == null -> devices.issue = R.string.ssh_key_large
                        bytes.isBlank() -> devices.issue = R.string.ssh_key_invalid
                        else -> privateKey = bytes
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { devices.issue = R.string.ssh_key_read_failed }
                finally { reading = false }
            }
        }
    }
    val checked = probe
    val enabled = !devices.busy && !reading
    val validPort = (port.toIntOrNull() ?: 0) in 1..65535
    AlertDialog(onDismissRequest = { if (enabled) cancel() },
        title = { Text(stringResource(if (checked == null) R.string.ext_ssh_accounts else R.string.workspace_ssh_verify_title)) },
        text = {
            DalappDialogBody {
                if (checked == null) {
                    previous?.let { Text(it.string("id"), style = MaterialTheme.typography.titleSmall) }
                    PlainField(stringResource(R.string.ext_ssh_name), name) { if (enabled) name = it }
                    Text(stringResource(R.string.ext_ssh_hint), style = MaterialTheme.typography.bodySmall)
                    PlainField(stringResource(R.string.ext_ssh_host), host) { if (enabled) host = it }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PlainField(stringResource(R.string.ext_ssh_port), port, Modifier.weight(2f)) { if (enabled) port = it }
                        PlainField(stringResource(R.string.ext_ssh_user), user, Modifier.weight(3f)) { if (enabled) user = it }
                    }
                    if (!validPort) {
                        Text(stringResource(R.string.ext_ssh_bad_port), color = MaterialTheme.colorScheme.error)
                    }
                    PlainField(stringResource(R.string.ssh_root), root) { if (enabled) root = it }
                    Text(stringResource(R.string.ssh_root_help), style = MaterialTheme.typography.bodySmall)
                    if (canReuse) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(reuse, { keepSecret = it }, enabled = enabled)
                            Text(stringResource(R.string.ext_ssh_previous))
                        }
                    }
                    if (!reuse) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(!useKey, { useKey = false; password = ""; privateKey = "" },
                                { Text(stringResource(R.string.ext_ssh_password_mode)) }, enabled = enabled)
                            FilterChip(useKey, { useKey = true; password = "" },
                                { Text(stringResource(R.string.ext_ssh_key_mode)) }, enabled = enabled)
                        }
                        if (useKey) {
                            Text(stringResource(if (privateKey.isEmpty()) R.string.ssh_key_hint else R.string.ssh_key_imported))
                            TextButton(enabled = enabled, onClick = {
                                try { picker.launch(arrayOf("*/*")) }
                                catch (_: android.content.ActivityNotFoundException) { devices.issue = R.string.ssh_key_picker_missing }
                            }) { Text(stringResource(if (privateKey.isEmpty()) R.string.ssh_key_import else R.string.ssh_key_replace)) }
                            SecretField(stringResource(R.string.ssh_key_paste), privateKey) { if (enabled) privateKey = it }
                        }
                        SecretField(stringResource(if (useKey) R.string.ext_ssh_passphrase else R.string.ext_ssh_password), password) {
                            if (enabled) password = it
                        }
                    }
                } else {
                    val account = checked.getValue("account").jsonObject
                    Text(account.string("id"))
                    Text(account.string("pin"), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.workspace_ssh_verify_note))
                    if (checked.flag("replace") && (!reuse || checked.flag("scope_changed"))) {
                        Text(stringResource(R.string.ext_ssh_reset))
                    }
                    if (checked.flag("paired") && checked.flag("moved")) Text(stringResource(R.string.ssh_move_paired))
                }
                devices.Status()
            }
        },
        confirmButton = {
            if (checked == null) {
                val hasSecret = reuse || (if (useKey) privateKey.isNotBlank() else password.isNotEmpty())
                TextButton(enabled = enabled && host.isNotBlank() && user.isNotBlank() && validPort && hasSecret,
                    onClick = {
                        devices.request("probe", {
                            put("name", name); put("host", host); put("port", port); put("user", user)
                            put("root", root)
                            if (previous != null) {
                                put("previous", previous.string("id"))
                                put("previous_pin", previous.string("pin"))
                            }
                        }) { probe = it }
                    }) { Text(stringResource(R.string.ext_ssh_check_host)) }
            } else {
                TextButton(enabled = enabled, onClick = {
                    devices.request("login", {
                        put("nonce", checked.number("nonce")); put("reuse", reuse)
                        if (!reuse) {
                            put("password", password)
                            put("key", if (useKey) privateKey else "")
                        }
                    }) { saved(it.string("account")) }
                }) { Text(stringResource(R.string.ext_ssh_connect_save)) }
            }
        },
        dismissButton = {
            TextButton(enabled = enabled, onClick = {
                if (checked == null) cancel() else { devices.issue = 0; probe = null }
            }) { Text(stringResource(if (checked == null) android.R.string.cancel else R.string.ext_ssh_back)) }
        })
}
