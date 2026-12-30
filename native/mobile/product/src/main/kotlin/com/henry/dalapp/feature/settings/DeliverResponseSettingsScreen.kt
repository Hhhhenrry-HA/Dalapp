package com.henry.dalapp.feature.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.AndroidResident
import androidx.compose.ui.res.stringResource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SectionCard
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class DeliverResponseWrite(val success: String?, val failure: String) {
    TOGGLE(null, "未能更新开关，请重试。"),
    SAVE("已保存", "未能保存工作要求，草稿已保留，请重试。"),
    RESTORE("已恢复默认要求", "未能恢复默认要求，当前内容未更改，请重试。"),
}

@Serializable
private data class DeliverResponseConfig(
    val revision: Long, val enabled: Boolean, val workRequirements: String?, val defaults: String,
) {
    val effectiveWorkRequirements get() = workRequirements ?: defaults
    val isOverridden get() = workRequirements != null
}

@Composable
internal fun DeliveryPage(resident: AndroidResident, back: () -> Unit) {
    var current by remember { mutableStateOf<DeliverResponseConfig?>(null) }
    var failed by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }
    LaunchedEffect(resident, reload) {
        failed = false
        try {
            current = resident.read { Json.decodeFromJsonElement<DeliverResponseConfig>(command("reply_settings")) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val shown = current
    if (shown == null) {
        SubPageScaffold(stringResource(R.string.settings_delivery), back) { padding ->
            if (failed) TextButton({ reload++ }, Modifier.padding(padding)) {
                Text(stringResource(R.string.resident_failed))
            } else androidx.compose.material3.CircularProgressIndicator(Modifier.padding(padding))
        }
    } else DeliverResponseSettingsScreen(shown, { change ->
        val next = change(shown)
        current = resident.change {
            Json.decodeFromJsonElement<DeliverResponseConfig>(command("set_reply_settings") {
                put("revision", shown.revision)
                put("enabled", next.enabled)
                put("requirements", next.workRequirements)
            })
        }
    }, back)
}

@Composable
private fun DeliverResponseSettingsScreen(
    config: DeliverResponseConfig,
    onUpdate: suspend ((DeliverResponseConfig) -> DeliverResponseConfig) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    // No draft means the editor follows the stored requirements without copying each flow emission.
    var draft by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmLeave by rememberSaveable { mutableStateOf(false) }
    var writing by remember { mutableStateOf<DeliverResponseWrite?>(null) }
    var switchFailed by remember { mutableStateOf(false) }
    var requirementsResult by remember { mutableStateOf<Pair<DeliverResponseWrite, Boolean>?>(null) }
    // A completed write can return before the settings flow reaches this screen. Keep just its field
    // visible, and serialize writes through that acknowledgement so an older value cannot reappear.
    var waitingForEcho by remember { mutableStateOf<((DeliverResponseConfig) -> DeliverResponseConfig)?>(null) }
    fun currentSettings() = waitingForEcho?.invoke(config) ?: config

    val echo = waitingForEcho
    val saved = currentSettings()
    val text = draft ?: saved.effectiveWorkRequirements
    val dirty = text != saved.effectiveWorkRequirements
    val canWrite = writing == null && echo == null && !confirmLeave

    LaunchedEffect(config, echo) {
        if (echo != null && waitingForEcho === echo && echo(config) == config) waitingForEcho = null
    }

    fun submit(kind: DeliverResponseWrite, change: (DeliverResponseConfig) -> DeliverResponseConfig) {
        if (writing != null || waitingForEcho != null || confirmLeave) return
        writing = kind
        if (kind == DeliverResponseWrite.TOGGLE) switchFailed = false else requirementsResult = null
        scope.launch {
            try {
                onUpdate(change)
                waitingForEcho = change
                if (kind != DeliverResponseWrite.TOGGLE) {
                    draft = null
                    requirementsResult = kind to true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (kind == DeliverResponseWrite.TOGGLE) switchFailed = true else requirementsResult = kind to false
            } finally {
                writing = null
            }
        }
    }

    val leave: () -> Unit = {
        if (writing == null && !confirmLeave) {
            val current = currentSettings().effectiveWorkRequirements
            if (draft?.let { it != current } == true) confirmLeave = true else onBack()
        }
    }
    BackHandler(onBack = leave)

    SubPageScaffold(stringResource(R.string.settings_delivery), leave) { padding ->
        LazyColumn(
            modifier = Modifier
                .dalappPageWidth()
                .fillMaxSize()
                .padding(padding)
                .imePadding(),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            item {
                SectionCard(
                    title = androidx.compose.ui.res.stringResource(R.string.delivery_scope_title),
                    subtitle = androidx.compose.ui.res.stringResource(R.string.delivery_scope),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = DalappSpacing.TouchTarget)
                            .toggleable(value = saved.enabled, enabled = canWrite, role = Role.Switch) { enabled ->
                                submit(DeliverResponseWrite.TOGGLE) { it.copy(enabled = enabled) }
                            },
                        horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(androidx.compose.ui.res.stringResource(R.string.delivery_enable), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        Switch(checked = saved.enabled, onCheckedChange = null, enabled = canWrite)
                    }
                    if (switchFailed) WriteFeedback(DeliverResponseWrite.TOGGLE.failure, isError = true)
                }
            }

            item {
                SectionCard(
                    title = "额外工作要求",
                ) {
                    if (dirty) Text(androidx.compose.ui.res.stringResource(R.string.delivery_unsaved), style = MaterialTheme.typography.labelMedium)
                    OutlinedTextField(
                        value = text,
                        onValueChange = { value ->
                            if (writing == null && !confirmLeave) {
                                val current = currentSettings().effectiveWorkRequirements
                                draft = value.takeUnless { it == current }
                                requirementsResult = null
                            }
                        },
                        readOnly = writing != null,
                        label = { Text("工作要求内容") },
                        placeholder = { Text("输入希望模型在交付前审阅的额外工作要求…") },
                        minLines = 8,
                        maxLines = 18,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium, Alignment.End),
                    ) {
                        FilledTonalButton(
                            onClick = { submit(DeliverResponseWrite.RESTORE) { it.copy(workRequirements = null) } },
                            enabled = canWrite && (saved.isOverridden || dirty),
                        ) {
                            Text(if (writing == DeliverResponseWrite.RESTORE) "恢复中…" else "恢复默认")
                        }
                        Button(
                            onClick = {
                                val stored = draft?.takeUnless { it == saved.defaults }
                                submit(DeliverResponseWrite.SAVE) { it.copy(workRequirements = stored) }
                            },
                            enabled = canWrite && dirty,
                        ) {
                            Text(if (writing == DeliverResponseWrite.SAVE) "保存中…" else "保存")
                        }
                    }
                    requirementsResult?.let { (kind, succeeded) ->
                        val message = if (succeeded) kind.success else kind.failure
                        if (message != null) WriteFeedback(message, isError = !succeeded)
                    }
                }
            }
        }
    }

    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text("放弃未保存的修改？") },
            confirmButton = {
                TextButton(onClick = {
                    draft = null
                    confirmLeave = false
                    onBack()
                }) { Text("放弃修改") }
            },
            dismissButton = {
                TextButton(onClick = { confirmLeave = false }) { Text("继续编辑") }
            },
        )
    }
}

@Composable
private fun WriteFeedback(message: String, isError: Boolean) {
    Text(
        text = message,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.labelMedium,
        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
    )
}
