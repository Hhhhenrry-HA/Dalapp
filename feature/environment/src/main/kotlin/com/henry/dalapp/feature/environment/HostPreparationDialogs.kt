package com.henry.dalapp.feature.environment

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.henry.dalapp.env.DalappHostBlocker
import com.henry.dalapp.env.SshEnvironmentConfig

internal data class HostPreparationProposal(val fingerprint: String, val advice: HostPreparationAdvice)

@Composable
internal fun HostPreparationAssistantPicker(
    assistants: Map<String, String>,
    server: String,
    onDismiss: () -> Unit,
    onChoose: (String) -> Unit,
) {
    var selected by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.host_choose_phone_assistant)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HostMessage(R.string.host_assistance_review_scope, server)
                Column(Modifier.selectableGroup()) {
                    assistants.forEach { (id, _) ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                            selected = selected == id, role = Role.RadioButton, onClick = { selected = id },
                        ), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            RadioButton(selected = selected == id, onClick = null)
                            Text(assistantDeviceName(id, assistants))
                        }
                    }
                }
            }
        },
        confirmButton = {
            val choice = selected?.takeIf(assistants::containsKey)
            HostDialogButton(R.string.host_ask_assistant, { choice?.let(onChoose) }, choice != null)
        },
        dismissButton = { HostDialogButton(R.string.host_cancel, onDismiss) },
    )
}

@Composable
internal fun HostPreparationApproval(
    config: SshEnvironmentConfig,
    advice: HostPreparationAdvice,
    onDismiss: () -> Unit,
    onApprove: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.host_assistance_approve_title)) },
        text = {
            HostDialogContent(config) {
                Text(advice.advice)
                HostMessage(R.string.host_assistance_execute_scope)
                advice.actions.forEach { action ->
                    HostMessage(when (action) {
                        DalappHostBlocker.JAVA_17_REQUIRED -> R.string.host_assistance_install_java
                        DalappHostBlocker.REQUIRED_TOOLS_MISSING -> R.string.host_assistance_install_tools
                        DalappHostBlocker.LINGER_REQUIRED -> R.string.host_assistance_enable_linger
                        else -> error("Action unavailable for deployment assistance")
                    })
                }
            }
        },
        confirmButton = { HostDialogButton(R.string.host_assistance_approve, onApprove) },
        dismissButton = { HostDialogButton(R.string.host_cancel, onDismiss) },
    )
}
