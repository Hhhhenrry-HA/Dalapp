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
import com.henry.dalapp.agent.DeliverResponseConfig
import com.henry.dalapp.agent.DeliverResponseProtocol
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

@Composable
fun DeliverResponseSettingsScreen(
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

    SubPageScaffold("答复交付", leave) { padding ->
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
                    title = "本机答复交付",
                    subtitle = "开启后，支持工具调用的模型会先审阅工作要求并取得交付许可，再以 Markdown 交付最终答复。关闭后，历史已交付正文仍正常展示。",
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = DalappSpacing.TouchTarget)
                            .toggleable(value = saved.enabled, enabled = canWrite, role = Role.Switch) { enabled ->
                                submit(DeliverResponseWrite.TOGGLE) { it.copy(enabled = enabled) }
                            },
                        horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("启用答复交付", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "仅对支持工具调用的模型生效；不影响远程设备的「回复交付」扩展。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = saved.enabled, onCheckedChange = null, enabled = canWrite)
                    }
                    if (switchFailed) WriteFeedback(DeliverResponseWrite.TOGGLE.failure, isError = true)
                }
            }

            item {
                SectionCard(
                    title = "额外工作要求",
                    subtitle = "每轮对话开始前会向模型挂载这份要求，可随时编辑并保存，或一键恢复默认。",
                ) {
                    Text(
                        text = when {
                            dirty -> "有未保存的修改"
                            saved.isOverridden -> "当前状态：已自定义"
                            else -> "当前状态：使用默认"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = if (saved.isOverridden) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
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
                                val stored = draft?.takeUnless { it == DeliverResponseProtocol.DEFAULT_WORK_REQUIREMENTS }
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
