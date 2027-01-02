package com.henry.dalapp

import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import com.henry.dalapp.mobile.*
import com.henry.dalapp.network.DshPage
import com.henry.dalapp.contract.resident.WireDevice
import com.henry.dalapp.contract.resident.WireDshCommand
import com.henry.dalapp.contract.resident.WireDshDeviceReply
import com.henry.dalapp.contract.resident.WireDshDeviceStatus
import com.henry.dalapp.network.DshWindows
import kotlinx.coroutines.*

internal const val OPEN_DSH = "com.henry.dalapp.OPEN_DEVICES"

internal sealed class DeviceDialog(val entry: WireDevice? = null) {
    data object Add : DeviceDialog()
    class Login(val device: WireDevice) : DeviceDialog(device)
    class Rename(val device: WireDevice) : DeviceDialog(device)
    class Remove(val device: WireDevice) : DeviceDialog(device)

    fun command(name: String, input: String) = when (this) {
        Add -> WireDshCommand.Add(name, input)
        is Login -> WireDshCommand.Login(device.root, input)
        is Rename -> WireDshCommand.Rename(device.root, name)
        is Remove -> WireDshCommand.Remove(device.root)
    }
}

internal class DshLaunch(val device: WireDevice, private var initial: String?) {
    fun consume() = initial?.also { initial = null } ?: device.root
}

@Composable
internal fun DshDevices(resident: AndroidResident, back: () -> Unit, deviceKey: String? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val shortcuts = remember { context.getSystemService(ShortcutManager::class.java) }
    var devices by remember { mutableStateOf<List<WireDevice>?>(null) }
    val windows = remember(resident) { DshWindows() }
    val pages = remember(resident) { mutableStateListOf<DshLaunch>() }
    var replace by remember { mutableStateOf<DshLaunch?>(null) }
    var showList by remember { mutableStateOf(true) }
    var editor by remember { mutableStateOf<DeviceDialog?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableIntStateOf(0) }
    fun edit(action: DeviceDialog?) { if (!busy) { error = 0; editor = action } }
    fun activate(next: DshLaunch) {
        pages.removeAll { it.device.root == next.device.root }
        pages.add(next)
        showList = false
        replace = null
    }
    fun display(target: WireDevice, initial: String?) {
        val existing = pages.find { it.device.root == target.root }
        val next = DshLaunch(target, initial)
        when {
            existing != null && initial == null -> activate(existing)
            existing == null && pages.size == 2 -> replace = next
            else -> activate(next)
        }
    }
    fun request(op: WireDshCommand) {
        if (busy) return
        busy = true
        error = 0
        scope.launch {
            try {
                val response = WireDshDeviceReply.read(resident.dsh(op))
                error = when (response.status) {
                    WireDshDeviceStatus.Ok -> 0
                    WireDshDeviceStatus.Token -> R.string.web_token_required
                    WireDshDeviceStatus.Mismatch -> R.string.web_mismatch
                    WireDshDeviceStatus.Name -> R.string.web_name_error
                }
                if (error != 0) return@launch
                val rows = checkNotNull(response.devices)
                devices = rows
                editor = null
                when (op) {
                    WireDshCommand.List -> if (rows.isEmpty()) editor = DeviceDialog.Add
                    is WireDshCommand.Notice -> {
                        val selected = response.selected
                        if (selected == null) error = R.string.task_notice_device_missing
                        else {
                            display(selected, null)
                            Toast.makeText(context, R.string.task_notice_choose_session, Toast.LENGTH_LONG).show()
                        }
                    }
                    is WireDshCommand.Remove -> pages.removeAll { it.device.root == op.root }
                    is WireDshCommand.Open, is WireDshCommand.Login, is WireDshCommand.Add -> {
                        display(rows.first(), response.initial)
                    }
                    is WireDshCommand.Rename -> Unit
                    else -> error("Unexpected device response")
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = when {
                    op == WireDshCommand.List -> R.string.web_load_failed
                    e.bindingCode() == "invalid" -> R.string.web_invalid
                    else -> R.string.web_store_failed
                }
            } finally { busy = false }
        }
    }
    fun load() = request(if (deviceKey == null) WireDshCommand.List else WireDshCommand.Notice(deviceKey))
    LaunchedEffect(resident, deviceKey) { load() }
    val current = pages.lastOrNull()
    val entries = devices
    if (entries == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (error == 0) CircularProgressIndicator()
            else Column(Modifier.padding(24.dp)) {
                Text(stringResource(error))
                TextButton({ load() }) { Text(stringResource(R.string.web_reload_devices)) }
            }
        }
        return
    }
    pages.forEach { page -> key(page) {
        val active = entries.first { it.root == page.device.root }
        DshPage(resident, page, active.name, windows, visible = page === current && !showList,
            devices = { showList = true }, login = { edit(DeviceDialog.Login(active)) }, back = back,
            cancelPage = { pages.remove(page); showList = true },
            closeOthers = { pages.removeAll { it !== page } })
    } }
    replace?.let { next ->
        val first = entries.first { it.root == pages.first().device.root }
        AlertDialog(onDismissRequest = { replace = null },
            title = { Text(stringResource(R.string.web_replace_title, next.device.name)) },
            text = { Text(stringResource(R.string.web_replace_note, first.name)) },
            confirmButton = { TextButton({ pages.removeAt(0); activate(next) }) { Text(stringResource(R.string.web_open)) } },
            dismissButton = { TextButton({ replace = null }) { Text(stringResource(R.string.web_cancel)) } })
    }
    if (showList) {
        BackHandler(current != null) { showList = false }
        DeviceList(entries, current?.device?.root, pages.map { it.device.root }.toSet(),
            pin = if (shortcuts?.isRequestPinShortcutSupported == true) ({
                val info = ShortcutInfo.Builder(context, OPEN_DSH)
                    .setShortLabel(context.getString(R.string.web_pinned_label))
                    .setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
                    .setIntent(Intent(context, MainActivity::class.java).setAction(OPEN_DSH)).build()
                if (!shortcuts.requestPinShortcut(info, null)) Toast.makeText(context, R.string.web_pin_error, Toast.LENGTH_SHORT).show()
            }) else null,
            onLocal = back, onOpen = { request(WireDshCommand.Open(it.root)) }, onDialog = ::edit)
        if (error != 0 && editor == null) LaunchedEffect(error) {
            Toast.makeText(context, error, Toast.LENGTH_LONG).show()
            error = 0
        }
    }
    editor?.let { dialog ->
        DshEditor(dialog, busy, error, { edit(null) }) { name, input -> request(dialog.command(name, input)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DshEditor(dialog: DeviceDialog, busy: Boolean, issue: Int, dismiss: () -> Unit, send: (String, String) -> Unit) {
    val device = dialog.entry
    if (dialog is DeviceDialog.Remove) {
        AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.web_confirm, checkNotNull(device).name)) },
            text = { Text(stringResource(if (issue != 0) issue else R.string.web_remove_note)) },
            confirmButton = { TextButton({ send("", "") }, enabled = !busy) { Text(stringResource(R.string.web_remove)) } },
            dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.web_cancel)) } })
        return
    }
    var label by remember(dialog) { mutableStateOf(device?.name.orEmpty()) }
    var input by remember(dialog) { mutableStateOf("") }
    val rename = dialog is DeviceDialog.Rename
    val login = dialog is DeviceDialog.Login
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Column(Modifier.fillMaxWidth().padding(20.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(when { rename -> R.string.web_rename; login -> R.string.web_login; else -> R.string.web_sign_in_dsh }),
                style = MaterialTheme.typography.headlineSmall)
            Text(device?.root ?: stringResource(R.string.web_first_setup))
            if (!rename) {
                if (login) Text(stringResource(R.string.web_login_reload_note))
                OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                    label = { Text(stringResource(if (login) R.string.web_login_link else R.string.web_address)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password))
                Text(stringResource(R.string.web_lan_http), style = MaterialTheme.typography.bodySmall)
            }
            if (!login) OutlinedTextField(label, { label = it }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                label = { Text(stringResource(if (rename) R.string.web_name else R.string.web_name_optional)) })
            if (issue != 0) Text(stringResource(issue, device?.name.orEmpty()), color = MaterialTheme.colorScheme.error)
            Button({ send(label, input) }, Modifier.fillMaxWidth(), enabled = !busy && (if (rename) label.isNotBlank() else input.isNotBlank())) {
                Text(stringResource(when { rename -> R.string.web_save; login -> R.string.web_login; else -> R.string.web_connect }))
            }
        }
    }
}
