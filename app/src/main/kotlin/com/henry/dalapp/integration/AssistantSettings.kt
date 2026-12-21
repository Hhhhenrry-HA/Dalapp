package com.henry.dalapp.integration

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.R

private fun holdsAssistantRole(context: Context): Boolean = Build.VERSION.SDK_INT >= 29 &&
    context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true

private fun assistantRoleIntent(context: Context): Intent? {
    if (Build.VERSION.SDK_INT < 29) return Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
    val roles = context.getSystemService(RoleManager::class.java) ?: return null
    return if (roles.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
        roles.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)
    } else Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
}

@Composable
internal fun AssistantSettings(targets: List<SystemTarget>) {
    val context = LocalContext.current
    var systemEnabled by remember(context) { mutableStateOf(AssistantPreferences.systemEnabled(context)) }
    var hasRole by remember(context) { mutableStateOf(holdsAssistantRole(context)) }
    val floating by FloatingAssistantService.state.collectAsStateWithLifecycle()
    var roleError by remember { mutableStateOf<Int?>(null) }
    var overlayError by remember { mutableStateOf<Int?>(null) }
    val roleLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        hasRole = holdsAssistantRole(context)
        roleError = if (Build.VERSION.SDK_INT >= 29 && !hasRole) R.string.quick_assistant_role_denied else null
    }
    val overlayLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Settings.canDrawOverlays(context)) {
            FloatingAssistantService.start(context)
        } else overlayError = R.string.quick_assistant_overlay_permission
    }
    LifecycleResumeEffect(context) {
        hasRole = holdsAssistantRole(context)
        onPauseOrDispose { }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AssistantSwitch(R.string.quick_assistant_system, R.string.quick_assistant_system_description, systemEnabled) {
            roleError = null
            AssistantPreferences.setSystemEnabled(context, it)
            systemEnabled = it
        }
        if (systemEnabled) {
            if (hasRole) Text(stringResource(R.string.quick_assistant_default_set), style = MaterialTheme.typography.bodySmall)
            else TextButton(onClick = {
                roleError = null
                try {
                    val request = assistantRoleIntent(context)
                    if (request == null) roleError = R.string.quick_assistant_role_unavailable else roleLauncher.launch(request)
                } catch (_: Exception) {
                    roleError = R.string.quick_assistant_role_unavailable
                }
            }) { Text(stringResource(R.string.quick_assistant_default)) }
        }
        roleError?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        AssistantSwitch(
            R.string.quick_assistant_floating,
            R.string.quick_assistant_floating_description,
            floating == FloatingAssistantState.Running || floating == FloatingAssistantState.Starting,
        ) { enable ->
            overlayError = null
            when {
                !enable -> FloatingAssistantService.stop(context)
                Settings.canDrawOverlays(context) -> FloatingAssistantService.start(context)
                else -> try {
                    overlayLauncher.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
                } catch (_: Exception) {
                    overlayError = R.string.quick_assistant_overlay_unavailable
                }
            }
        }
        (overlayError ?: (if (floating == FloatingAssistantState.Failed) R.string.quick_assistant_overlay_unavailable else null))?.let {
            Text(stringResource(it), color = MaterialTheme.colorScheme.error)
        }
        if (targets.isEmpty() && (systemEnabled || floating == FloatingAssistantState.Running)) {
            Text(stringResource(R.string.quick_assistant_no_targets), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun AssistantSwitch(title: Int, description: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    val label = stringResource(title)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
            Text(stringResource(description), style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked, onChange, modifier = Modifier.semantics { contentDescription = label })
    }
}
