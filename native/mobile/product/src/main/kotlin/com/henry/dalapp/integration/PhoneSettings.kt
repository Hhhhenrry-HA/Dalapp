package com.henry.dalapp.integration

import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.*
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.screens.InboxRow
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal class PhoneControls(private val resident: AndroidResident, private val scope: CoroutineScope) {
    var prefs by mutableStateOf<JsonObject?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    fun load(field: String? = null, value: JsonElement = JsonNull) {
        if (busy) return
        val seen = prefs
        busy = true
        scope.launch {
            try {
                prefs = if (field == null) resident.read { command("phone_controls").jsonObject }
                else resident.change {
                    command("phone_controls") {
                        putJsonArray("edit") {
                            val before = checkNotNull(seen)
                            add(before)
                            add(JsonObject(before + (field to value)))
                        }
                    }.jsonObject
                }
                failed = false
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }
    @Composable fun Status() {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (failed) {
            Text(stringResource(R.string.settings_controls_error), color = MaterialTheme.colorScheme.error)
            TextButton({ load() }, enabled = !busy) { Text(stringResource(R.string.integration_capture_retry)) }
        }
    }
}

@Composable
internal fun rememberPhoneControls(resident: AndroidResident): PhoneControls {
    val scope = rememberCoroutineScope()
    val controls = remember(resident) { PhoneControls(resident, scope) }
    LaunchedEffect(controls) { controls.load() }
    return controls
}

@Composable
internal fun PhoneSettings(resident: AndroidResident, rows: List<InboxRow>, back: () -> Unit, alerts: () -> Unit) {
    val context = LocalContext.current
    val controls = rememberPhoneControls(resident)
    val current = controls.prefs
    val enabled = current != null && !controls.busy && !controls.failed
    var pin by remember { mutableStateOf(false) }
    val overlay by FloatingAssistantService.state.collectAsState()
    fun hint(id: Int) = Toast.makeText(context, id, Toast.LENGTH_LONG).show()
    LaunchedEffect(overlay) {
        if (overlay == FloatingAssistantState.Failed) hint(R.string.quick_assistant_overlay_unavailable)
    }
    val floatAccess = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Settings.canDrawOverlays(context)) FloatingAssistantService.start(context)
        else hint(R.string.quick_assistant_overlay_permission)
    }
    val shortcuts = context.getSystemService(ShortcutManager::class.java)
    @Composable fun Toggle(field: String, title: Int, info: Int, allowed: Boolean = true) {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(stringResource(title))
                Text(stringResource(info), style = MaterialTheme.typography.bodySmall)
            }
            Switch(current?.flag(field) == true, { controls.load(field, JsonPrimitive(it)) }, enabled = enabled && allowed)
        }
    }
    SubPageScaffold(stringResource(R.string.integration_screen_title), back) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
            .padding(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            controls.Status()
            SectionCard(stringResource(R.string.task_notifications_title)) {
                Toggle("inline_reply", R.string.notification_reply_setting, R.string.notification_reply_setting_note,
                    current?.flag("alerts") == true)
                TextButton(alerts, enabled = !controls.busy) { Text(stringResource(R.string.local_tasks_notifications)) }
            }
            SectionCard(stringResource(R.string.quick_assistant_title)) {
                Toggle("assistant", R.string.quick_assistant_system, R.string.quick_assistant_system_description)
                if (current?.flag("assistant") == true) TextButton({
                    try {
                        val role = if (Build.VERSION.SDK_INT >= 29) context.getSystemService(RoleManager::class.java) else null
                        if (Build.VERSION.SDK_INT >= 29 && role?.isRoleAvailable(RoleManager.ROLE_ASSISTANT) == true)
                            context.startActivity(role.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT))
                        else context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
                    } catch (_: android.content.ActivityNotFoundException) { hint(R.string.quick_assistant_role_unavailable) }
                }) { Text(stringResource(R.string.quick_assistant_default)) }
                Text(stringResource(R.string.quick_assistant_floating_description), style = MaterialTheme.typography.bodySmall)
                val active = overlay == FloatingAssistantState.Running
                TextButton({
                    if (active) FloatingAssistantService.stop(context)
                    else if (Settings.canDrawOverlays(context)) FloatingAssistantService.start(context)
                    else try {
                        floatAccess.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.packageName)))
                    } catch (_: android.content.ActivityNotFoundException) { hint(R.string.quick_assistant_overlay_unavailable) }
                }) { Text(stringResource(if (active) R.string.quick_assistant_close else R.string.quick_assistant_floating)) }
            }
            SectionCard(stringResource(R.string.system_shortcut_widget), stringResource(R.string.system_shortcut_widget_help)) {
                TextButton({ pin = true }) { Text(stringResource(R.string.system_shortcut_pin)) }
                if (Build.VERSION.SDK_INT >= 33) TextButton({ requestDalappTile(context) }) {
                    Text(stringResource(R.string.system_shortcut_add_tile))
                } else Text(stringResource(R.string.system_shortcut_tile_help))
            }
            SectionCard(stringResource(R.string.integration_screen_intro_title), stringResource(R.string.integration_screen_intro)) {}
            WorkspaceAccessSettings(resident, rows)
            if (Build.VERSION.SDK_INT >= 29 && current != null) {
                SectionCard(stringResource(R.string.system_shortcut_direct_share),
                    stringResource(R.string.system_shortcut_direct_share_summary)) {
                    val selected = current.shareTargets()
                    Text(stringResource(R.string.share_target_order), style = MaterialTheme.typography.bodySmall)
                    if (rows.isEmpty()) Text(stringResource(R.string.system_shortcut_no_targets))
                    for (row in rows) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(row.displayName(rows), Modifier.weight(1f))
                        Checkbox(row.key in selected, enabled = enabled, onCheckedChange = { on ->
                            val next = if (on) selected + row.key else selected - row.key
                            controls.load("share", JsonArray(next.map { JsonPrimitive(it) }))
                        })
                    }
                }
            }
        }
    }
    if (pin) PickDestination(rows, { pin = false }) { row, title ->
        pin = false
        if (shortcuts?.isRequestPinShortcutSupported != true) hint(R.string.system_shortcut_pin_unsupported)
        else {
            val link = ShortcutInfo.Builder(context, row.key).setShortLabel(title)
                .setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
                .setIntent(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(chatLocation(row.key))).build()
            if (!shortcuts.requestPinShortcut(link, null)) hint(R.string.system_shortcut_pin_rejected)
        }
    }
}
