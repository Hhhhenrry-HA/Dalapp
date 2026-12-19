package com.henry.dalapp

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.DalappSwitchRow
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth

@Composable
internal fun TaskNotificationSettings(notifications: TaskNotifications, onBack: () -> Unit) {
    val context = LocalContext.current
    val enabled by notifications.enabled.collectAsStateWithLifecycle()
    val permitted by notifications.permission.collectAsStateWithLifecycle()
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notifications.refreshPermission()
    }
    var restricted by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    LifecycleResumeEffect(notifications) {
        notifications.refreshPermission()
        restricted = Build.VERSION.SDK_INT >= 28 &&
            context.getSystemService(android.app.ActivityManager::class.java).isBackgroundRestricted
        onPauseOrDispose { }
    }
    SubPageScaffold(stringResource(R.string.task_notifications_title), onBack) { padding ->
        Column(
            modifier = Modifier.dalappPageWidth().fillMaxSize().padding(padding)
                .verticalScroll(rememberScrollState()).padding(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            DalappSwitchRow(
                title = stringResource(R.string.task_notifications_switch),
                subtitle = stringResource(R.string.task_notifications_note),
                checked = enabled,
                onCheckedChange = { requested ->
                    notifications.setEnabled(requested)
                    if (requested && !notifications.permitted() && Build.VERSION.SDK_INT >= 33) {
                        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                },
            )
            if (enabled && !permitted) {
                Text(stringResource(R.string.task_notifications_blocked), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = {
                    context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                }) { Text(stringResource(R.string.task_notifications_system)) }
            }
            if (enabled && permitted) {
                TextButton(onClick = {
                    notifications.ensureChannels()
                    context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                }) { Text(stringResource(R.string.task_notifications_channels)) }
            }
            if (restricted) {
                Text(stringResource(R.string.task_notifications_background), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.fromParts("package", context.packageName, null)))
                }) { Text(stringResource(R.string.task_notifications_info)) }
            }
            Text(stringResource(R.string.task_notifications_limit), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
