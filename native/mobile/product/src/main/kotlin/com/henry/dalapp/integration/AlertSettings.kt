package com.henry.dalapp.integration

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Intent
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.henry.dalapp.R
import com.henry.dalapp.mobile.AndroidResident
import com.henry.dalapp.mobile.flag
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.JsonPrimitive

@Composable
internal fun AlertSettings(resident: AndroidResident, back: () -> Unit) {
    val context = LocalContext.current
    val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
    val controls = rememberPhoneControls(resident)
    var permitted by remember { mutableStateOf(manager.areNotificationsEnabled()) }
    var restricted by remember { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        permitted = manager.areNotificationsEnabled()
    }
    LifecycleResumeEffect(manager) {
        permitted = manager.areNotificationsEnabled()
        restricted = Build.VERSION.SDK_INT >= 28 &&
            context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
        onPauseOrDispose { }
    }
    fun open(intent: Intent) {
        try { context.startActivity(intent) }
        catch (_: ActivityNotFoundException) {
            Toast.makeText(context, R.string.settings_system_unavailable, Toast.LENGTH_LONG).show()
        }
    }
    SubPageScaffold(stringResource(R.string.task_notifications_title), back) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding)
            .verticalScroll(rememberScrollState()).padding(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
            controls.Status()
            val enabled = controls.prefs?.flag("alerts")
            if (enabled != null && !controls.failed) DalappSwitchRow(
                title = stringResource(R.string.task_notifications_switch),
                subtitle = stringResource(R.string.task_notifications_note),
                checked = enabled,
                onCheckedChange = { on ->
                    if (!controls.busy) {
                        controls.load("alerts", JsonPrimitive(on))
                        if (on && !permitted && Build.VERSION.SDK_INT >= 33)
                            request.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                },
            )
            if (enabled == true) {
                if (!permitted) Text(stringResource(R.string.task_notifications_blocked),
                    color = MaterialTheme.colorScheme.error)
                TextButton({
                    if (permitted) manager.createNotificationChannels(
                        (taskChannels.values + listOf(chatReview, chatResult)).map { it.channel(context) }
                    )
                    open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                }) { Text(stringResource(if (permitted) R.string.task_notifications_channels else R.string.task_notifications_system)) }
            }
            if (restricted) {
                Text(stringResource(R.string.task_notifications_background), color = MaterialTheme.colorScheme.error)
                TextButton({
                    open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null)))
                }) { Text(stringResource(R.string.task_notifications_info)) }
            }
            Text(stringResource(R.string.task_notifications_limit), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
