package com.henry.dalapp.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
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

internal fun deviceMessage(code: String?, files: Boolean = false) = when (code) {
    "login" -> R.string.ext_ssh_login
    "changed" -> R.string.ext_ssh_changed
    "connection" -> R.string.ext_ssh_connection
    "busy" -> if (files) R.string.remote_files_busy else R.string.ext_ssh_busy
    "runtime" -> R.string.ext_ssh_runtime
    "no_sftp" -> R.string.remote_files_sftp
    "invalid_root" -> R.string.ssh_root_invalid
    "root_missing" -> R.string.ssh_root_missing
    "write_unsupported" -> R.string.remote_files_unsupported
    "registry" -> R.string.ext_ssh_registry
    "entry" -> R.string.ext_ssh_entry
    "mismatch" -> R.string.ext_ssh_mismatch
    "folder" -> R.string.ext_ssh_folder
    "key" -> R.string.ext_ssh_key
    "empty" -> R.string.ext_ssh_empty
    "install" -> R.string.ext_ssh_install_failed
    "timeout", "unconfirmed" -> if (files) R.string.remote_files_unknown else R.string.ext_ssh_unknown
    "unavailable", "denied" -> R.string.ext_ssh_offline
    "stale" -> if (files) R.string.remote_files_changed else R.string.network_edit_stale
    "invalid" -> if (files) R.string.remote_files_invalid else R.string.ext_invalid
    "not_text", "not_regular" -> R.string.remote_files_text
    "read_only", "access" -> R.string.remote_files_access
    "large" -> R.string.remote_files_large
    "exists" -> R.string.remote_files_exists
    "missing", "conflict" -> if (files) R.string.remote_files_changed else R.string.ext_ssh_failed
    else -> if (files) R.string.remote_files_unknown else R.string.ext_ssh_failed
}

internal fun Context.localDevicesAllowed() = android.os.Build.VERSION.SDK_INT < 37 ||
    checkSelfPermission(android.Manifest.permission.ACCESS_LOCAL_NETWORK) == android.content.pm.PackageManager.PERMISSION_GRANTED

internal class DeviceList(private val resident: AndroidResident, private val scope: CoroutineScope, private val context: Context) {
    var permission by mutableStateOf<Pair<String, CompletableDeferred<Boolean>>?>(null)
        private set
    var accounts by mutableStateOf(emptyList<JsonObject>())
        private set
    var services by mutableStateOf(emptyList<JsonObject>())
        private set
    var issue by mutableIntStateOf(0)
    var busy by mutableStateOf(false)
        private set

    // Only retry the initial permission challenge. No bytes have been sent to the device.
    suspend fun connect(op: String, input: JsonObject, interactive: Boolean = true): JsonObject? {
        suspend fun send(): JsonObject {
            val fields = JsonObject(input + ("lan" to JsonPrimitive(context.localDevicesAllowed())))
            if (op == "vps") return resident.vps(context.assets, fields)
            return resident.deviceMcp(op) {
                fields.forEach { (key, value) -> put(key, value) }
            }
        }
        val reply = send()
        if (reply["status"] != JsonPrimitive("permission")) return reply
        if (!interactive) return null
        val answer = CompletableDeferred<Boolean>()
        permission = reply.string("host") to answer
        val allowed = try { answer.await() } finally { permission = null }
        return if (allowed) send() else null
    }

    suspend fun terminal(visit: String, method: String, input: String? = null) =
        resident.deviceMcp("terminal") {
            put("visit", visit)
            put("method", method)
            if (input != null) put("input", input)
        }

    fun request(op: String, fields: JsonObjectBuilder.() -> Unit = {}, done: (JsonObject) -> Unit = {}) {
        if (busy) return
        val input = buildJsonObject(fields)
        busy = true
        issue = 0
        scope.launch {
            try {
                val reply = connect(op, input) ?: return@launch
                if (op != "list") {
                    when (val code = reply.string("status")) {
                        "ok", "probe" -> done(reply)
                        else -> issue = deviceMessage(code, op == "files")
                    }
                }
                if (op == "files" || op == "test_account") return@launch
                val next = if (op == "list") reply else resident.deviceMcp("list")
                accounts = next.getValue("accounts").jsonArray.map { it.jsonObject }
                services = next.getValue("services").jsonArray.map { it.jsonObject }
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                issue = deviceMessage(failure.bindingCode(), op == "files")
                if (op == "install") {
                    try {
                        val next = resident.deviceMcp("list")
                        services = next.getValue("services").jsonArray.map { it.jsonObject }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (refreshFailure: Exception) { issue = deviceMessage(refreshFailure.bindingCode()) }
                }
            } finally { busy = false }
        }
    }

    @Composable
    fun Status() {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (issue != 0) Text(stringResource(issue), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
internal fun rememberDevices(resident: AndroidResident, load: Boolean = true): DeviceList {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val devices = remember(resident) { DeviceList(resident, scope, context) }
    devices.permission?.let { (host, answer) -> LocalDeviceAccess(host, answer) }
    LaunchedEffect(devices, load) { if (load) devices.request("list") }
    return devices
}

@Composable
internal fun LocalDeviceAccess(host: String, answer: CompletableDeferred<Boolean>) {
    val context = LocalContext.current
    var denied by remember(answer) { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) answer.complete(true) else denied = true
    }
    LifecycleResumeEffect(answer) {
        if (context.localDevicesAllowed()) answer.complete(true)
        onPauseOrDispose { }
    }
    AlertDialog(
        onDismissRequest = { answer.complete(false) },
        title = { Text(stringResource(R.string.devices_lan_title)) },
        text = { Text(stringResource(if (denied) R.string.devices_lan_denied else R.string.devices_lan_reason, host)) },
        confirmButton = { TextButton(onClick = {
            if (denied) context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)))
            else launcher.launch(android.Manifest.permission.ACCESS_LOCAL_NETWORK)
        }) { Text(stringResource(if (denied) R.string.devices_lan_settings else R.string.devices_lan_continue)) } },
        dismissButton = { TextButton(onClick = { answer.complete(false) }) { Text(stringResource(android.R.string.cancel)) } }
    )
}

@Composable
private fun Choice(label: String, selected: Boolean, enabled: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected, enabled, Role.RadioButton, onClick = choose).padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun InstallDeviceMcp(devices: DeviceList, source: JsonObject, cancel: () -> Unit, installed: () -> Unit) {
    var adding by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(source["account"]?.jsonPrimitive?.content) }
    var args by remember { mutableStateOf(source.getValue("arguments").toString()) }
    var inspection by remember { mutableStateOf<JsonObject?>(null) }
    var entry by remember { mutableStateOf<String?>(null) }
    var accepted by remember { mutableStateOf(false) }
    val account = devices.accounts.singleOrNull { it.flag("ready") && it.string("id") == selected }
    val checked = inspection
    val plan = checked?.getValue("plan")?.jsonObject
    val current = source["installed"]?.jsonPrimitive?.content
    val same = current != null && current == plan?.string("version")
    val enabled = !devices.busy
    fun reset() { inspection = null; entry = null; accepted = false; devices.issue = 0 }
    if (adding) {
        LoginDialog(devices, null, { adding = false }) { selected = it; adding = false; reset() }
        return
    }
    AlertDialog(
        onDismissRequest = { if (enabled) cancel() },
        title = { Text(stringResource(when {
            current != null -> R.string.ext_ssh_update
            plan == null -> R.string.ext_ssh_choose
            else -> R.string.ext_ssh_install_confirm
        })) },
        text = {
            DalappDialogBody {
                Text(source.string("package") + "@" + source.string("version"), style = MaterialTheme.typography.titleSmall)
                if (current != null) Text(stringResource(R.string.ext_ssh_current, current))
                devices.accounts.filter { it.flag("ready") && (current == null || it.string("id") == selected) }.forEach { row ->
                    val id = row.string("id")
                    Choice(id, id == selected, enabled) { selected = id; reset() }
                }
                if (current == null) TextButton(enabled = enabled, onClick = { adding = true }) {
                    Text(stringResource(R.string.ext_ssh_new))
                }
                if (account != null) Text(account.string("pin"), style = MaterialTheme.typography.labelSmall)
                OutlinedTextField(args, { args = it; reset() }, Modifier.fillMaxWidth(), enabled = enabled,
                    label = { Text(stringResource(R.string.ext_ssh_args)) }, maxLines = 5,
                    supportingText = { Text(stringResource(R.string.ext_ssh_args_hint)) })
                if (checked == null || plan == null) {
                    Text(stringResource(R.string.ext_ssh_check))
                    Text(stringResource(R.string.ext_ssh_low), color = MaterialTheme.colorScheme.error)
                } else if (same) {
                    Text(stringResource(R.string.ext_ssh_latest))
                } else {
                    val details = checked.getValue("details").jsonObject
                    Text(stringResource(R.string.ext_ssh_details, plan.string("version"), details.string("node"), details.string("npm")))
                    if (details.string("engine").isNotEmpty()) Text(stringResource(R.string.ext_ssh_engine, details.string("engine")))
                    Text(stringResource(R.string.ext_ssh_bin))
                    plan.getValue("entries").jsonArray.forEach {
                        val name = it.jsonPrimitive.content
                        Choice(name, name == entry, enabled) { entry = name; accepted = false }
                    }
                    Text(stringResource(R.string.ext_ssh_place))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(accepted, { accepted = it }, enabled = enabled && entry != null)
                        Text(stringResource(R.string.ext_ssh_approve))
                    }
                }
                devices.Status()
            }
        },
        confirmButton = {
            if (checked == null) {
                TextButton(enabled = enabled && account != null, onClick = {
                    val login = account ?: return@TextButton
                    devices.request("inspect", {
                        put("account", login.string("id")); put("pin", login.string("pin"))
                        put("package", source.string("package")); put("version", source.string("version"))
                        put("args", args)
                    }) {
                        inspection = it
                        entry = it.getValue("plan").jsonObject.getValue("entries").jsonArray.singleOrNull()?.jsonPrimitive?.content
                    }
                }) { Text(stringResource(R.string.ext_ssh_inspect)) }
            } else if (!same) TextButton(enabled = enabled && accepted && entry != null, onClick = {
                val bin = entry ?: return@TextButton
                reset()
                devices.request("install", { put("nonce", checked.number("nonce")); put("entry", bin) }) {
                    installed()
                }
            }) { Text(stringResource(R.string.ext_ssh_confirm)) }
        },
        dismissButton = { TextButton(enabled = enabled, onClick = cancel) { Text(stringResource(android.R.string.cancel)) } }
    )
}
