package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.R
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.feature.chat.ChatViewModel.Creation
import com.henry.dalapp.feature.chat.R as ChatR

@Composable
internal fun CreateAssistantDialog(
    submission: Creation,
    onDismiss: () -> Unit,
    fleet: com.henry.dalapp.storage.HostFleet,
    initialHost: String?,
    onHosted: (String) -> Unit,
    onCreate: (String, String, String) -> Unit,
    onInstallBackend: () -> Unit,
    visible: Boolean,
) {
    val devices by fleet.devices.collectAsStateWithLifecycle()
    val profiles by fleet.profiles.collectAsStateWithLifecycle()
    var hostId by rememberSaveable(initialHost) { mutableStateOf(initialHost) }
    val ready by fleet.storageReady.collectAsStateWithLifecycle()
    val storageFailed by fleet.storageFailed.collectAsStateWithLifecycle()
    val paired = devices.values.filter { it.paired }
    val host = paired.firstOrNull { it.sshId == hostId }
    var modelId by rememberSaveable(hostId) { mutableStateOf<String?>(null) }
    val models = host?.models(profiles).orEmpty()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val assistantId = rememberSaveable(hostId) { java.util.UUID.randomUUID().toString() }
    var sending by androidx.compose.runtime.remember { mutableStateOf(false) }
    var unknown by rememberSaveable(hostId) { mutableStateOf(false) }
    var error by rememberSaveable(hostId) { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    var identity by rememberSaveable { mutableStateOf("") }
    var soul by rememberSaveable { mutableStateOf("") }
    val submitted = sending || submission == Creation.SAVING || submission == Creation.COMPLETE
    val trimmedName = name.trim()
    val malformed = name.isNotEmpty() && !ResidentProfile.validName(name)
    val templateNames = AssistantTemplate.entries.associateWith { stringResource(it.label) }
    if (!visible) return // Keep this composition (and the draft) across the installation detour.
    AlertDialog(
        onDismissRequest = { if (!submitted) onDismiss() },
        title = { Text(stringResource(ChatR.string.assistant_create_action)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.host_location), style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = hostId == null, onClick = { hostId = null },
                        enabled = !submitted && !unknown, label = { Text(stringResource(R.string.host_phone)) })
                    if (paired.isEmpty()) {
                        FilterChip(selected = false, onClick = {}, enabled = false,
                            label = { Text(stringResource(R.string.host_vps)) })
                    }
                    for (device in paired) {
                        FilterChip(selected = device.sshId == hostId, enabled = !submitted && !unknown,
                            onClick = { hostId = device.sshId },
                            label = { Text(stringResource(R.string.host_vps_device, device.name)) })
                    }
                }
                Text(stringResource(R.string.host_location_fixed), style = MaterialTheme.typography.bodySmall)
                val hint = when {
                    storageFailed -> R.string.host_storage_issue
                    !ready -> R.string.host_vps_loading
                    paired.isEmpty() -> R.string.host_setup_select
                    hostId == null -> null
                    host?.outdated == true -> null
                    host?.online != true -> R.string.host_offline
                    models.isEmpty() -> R.string.host_no_model
                    else -> R.string.host_pick_model
                }
                if (hint != null) Text(stringResource(hint), style = MaterialTheme.typography.bodySmall)
                if (ready && !storageFailed) {
                    TextButton(onClick = onInstallBackend, enabled = !submitted && !unknown) {
                        Text(stringResource(com.henry.dalapp.feature.environment.R.string.host_setup))
                    }
                }
                if (host != null) com.henry.dalapp.feature.chat.HostedModelActions(fleet, host, !submitted)
                if (host?.online == true) {
                    for (model in models) FilterChip(selected = modelId == model.id,
                        enabled = !submitted && !unknown, onClick = { modelId = model.id },
                        label = { Text("${model.name} · ${model.service}") })
                }
                if (hostId == null) Text(stringResource(R.string.assistant_create_summary))
                Text(stringResource(R.string.assistant_template_title), style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (template in AssistantTemplate.entries) {
                        val templateName = stringResource(template.label)
                        val templateIdentity = stringResource(template.identity)
                        val templateSoul = stringResource(template.soul)
                        FilterChip(
                            selected = identity == templateIdentity && soul == templateSoul,
                            enabled = !submitted,
                            onClick = {
                                if (name.isBlank() || AssistantTemplate.entries.any { name == templateNames[it] }) name = templateName
                                identity = templateIdentity
                                soul = templateSoul
                            },
                            label = { Text(templateName) },
                        )
                    }
                }
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, enabled = !submitted, singleLine = true,
                    label = { Text(stringResource(R.string.assistant_create_name)) }, isError = malformed,
                    supportingText = if (malformed) ({ Text(stringResource(R.string.assistant_create_name_invalid, ResidentProfile.MAX_NAME_LENGTH)) }) else null,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = identity, onValueChange = { identity = it }, enabled = !submitted,
                    label = { Text(stringResource(R.string.assistant_create_identity)) },
                    minLines = 2, maxLines = 5, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = soul, onValueChange = { soul = it }, enabled = !submitted,
                    label = { Text(stringResource(R.string.assistant_create_soul)) },
                    minLines = 2, maxLines = 5, modifier = Modifier.fillMaxWidth(),
                )
                if (error || unknown) Text(stringResource(if (unknown) R.string.host_check_creation else R.string.assistant_create_failed), color = MaterialTheme.colorScheme.error)
                if (submission == Creation.FAILED) {
                    Text(stringResource(R.string.assistant_create_failed), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                if (hostId == null) onCreate(trimmedName, identity, soul)
                else if (host != null) {
                    sending = true
                    scope.launch {
                        try {
                            if (!unknown) {
                                unknown = true
                                fleet.request(host.sshId, HostRequest("create", host.serverId, assistantId = assistantId,
                                    name = trimmedName, identity = identity, soul = soul, modelId = checkNotNull(modelId)))
                            }
                            fleet.refresh(host.sshId)
                            val actual = fleet.devices.value[host.sshId]?.assistants?.any { it.id == assistantId } == true
                            if (actual) onHosted(HostedId(host.serverId, assistantId).key)
                            else { unknown = false; error = true }
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (_: Exception) { error = true }
                        finally { sending = false }
                    }
                }
            }, enabled = !submitted && (unknown || (trimmedName.isNotEmpty() && !malformed &&
                (hostId == null || (host?.online == true && models.any { it.id == modelId }))))) {
                Text(stringResource(when { submitted -> R.string.assistant_create_saving; unknown -> R.string.host_check; else -> R.string.assistant_create_submit }))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !submitted) { Text(stringResource(R.string.drawer_cancel)) }
        },
    )
}

/** 新建助手的起点：只预填名字、身份和性格，创建后与手写的助手没有区别。 */
private enum class AssistantTemplate(val label: Int, val identity: Int, val soul: Int) {
    GENERAL(R.string.assistant_template_general, R.string.assistant_template_general_identity, R.string.assistant_template_general_soul),
    CODER(R.string.assistant_template_coder, R.string.assistant_template_coder_identity, R.string.assistant_template_coder_soul),
    WRITER(R.string.assistant_template_writer, R.string.assistant_template_writer_identity, R.string.assistant_template_writer_soul),
    TUTOR(R.string.assistant_template_tutor, R.string.assistant_template_tutor_identity, R.string.assistant_template_tutor_soul),
}