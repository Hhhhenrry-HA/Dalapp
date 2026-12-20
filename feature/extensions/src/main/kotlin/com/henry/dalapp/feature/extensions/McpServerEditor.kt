package com.henry.dalapp.feature.extensions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.McpToolDescriptor
import com.henry.dalapp.ui.components.DalappDialogBody
import com.henry.dalapp.ui.components.DalappIconButton
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private data class HeaderRow(val name: String = "", val value: String = "")

private sealed interface Probe {
    data object Idle : Probe
    data object Running : Probe
    data class Ok(val tools: List<McpToolDescriptor>) : Probe
    data class Failed(val reason: String) : Probe
}

/** 请求头名称：HTTP token 字符，不允许空格和冒号。 */
private val HEADER_NAME = Regex("""^[!#$%&'*+.^_`|~0-9A-Za-z-]+$""")

private fun HeaderRow.isBlank() = name.isBlank() && value.isBlank()
private fun HeaderRow.isValid() = isBlank() || HEADER_NAME.matches(name.trim())

@Composable
internal fun McpServerEditor(
    initial: McpServerConfig,
    onSave: (McpServerConfig) -> Unit,
    onTest: suspend (McpServerConfig) -> Result<List<McpToolDescriptor>>,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val initialRows = remember(initial) { initial.headers.map { (k, v) -> HeaderRow(k, v) } }
    var name by remember(initial) { mutableStateOf(initial.name) }
    var url by remember(initial) { mutableStateOf(initial.url) }
    val rows = remember(initial) { mutableStateListOf<HeaderRow>().apply { addAll(initialRows) } }
    var confirmDiscard by remember(initial) { mutableStateOf(false) }
    var probe by remember(initial) { mutableStateOf<Probe>(Probe.Idle) }
    var probeJob by remember { mutableStateOf<Job?>(null) }

    val filled = rows.filterNot { it.isBlank() }
    val duplicate = filled.groupBy { it.name.trim().lowercase() }.any { it.value.size > 1 }
    val headersValid = rows.all { it.isValid() } && !duplicate
    val dirty = name != initial.name || url != initial.url || filled != initialRows
    val canSubmit = name.isNotBlank() && url.isNotBlank() && headersValid

    fun draft() = initial.copy(
        name = name.trim(),
        url = url.trim(),
        headers = filled.associate { it.name.trim() to it.value.trim() },
    )

    fun invalidateProbe() {
        probeJob?.cancel()
        probe = Probe.Idle
    }

    AlertDialog(
        // 有改动时点外部不关闭（见 properties）；返回键走这里，先确认再放弃。
        onDismissRequest = { if (dirty) confirmDiscard = true else onClose() },
        properties = DialogProperties(dismissOnClickOutside = !dirty),
        title = { Text("配置 MCP 服务") },
        text = {
            DalappDialogBody {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it; invalidateProbe() },
                    label = { Text("服务地址") },
                    supportingText = { Text("支持 Streamable HTTP 和 SSE") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("请求头（可选，加密保存）", style = MaterialTheme.typography.titleSmall)
                rows.forEachIndexed { index, row ->
                    val nameError = !row.isValid() ||
                        (row.name.isNotBlank() && filled.count { it.name.trim().equals(row.name.trim(), ignoreCase = true) } > 1)
                    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = row.name,
                            onValueChange = { rows[index] = row.copy(name = it); invalidateProbe() },
                            label = { Text("名称") },
                            placeholder = { Text("Authorization") },
                            singleLine = true,
                            isError = nameError,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = row.value,
                            onValueChange = { rows[index] = row.copy(value = it); invalidateProbe() },
                            label = { Text("值") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.weight(1.4f),
                        )
                        DalappIconButton(Icons.Rounded.Close, "删除这个请求头", { rows.removeAt(index); invalidateProbe() })
                    }
                }
                if (!headersValid) {
                    Text(
                        if (duplicate) "请求头名称不能重复。" else "请求头名称只能包含字母、数字和 - _ 等符号，不能有空格或冒号。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                TextButton(onClick = { rows.add(HeaderRow()) }) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("添加请求头")
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = canSubmit && probe != Probe.Running,
                        onClick = {
                            val target = draft()
                            probe = Probe.Running
                            probeJob = scope.launch {
                                probe = onTest(target).fold(
                                    onSuccess = { Probe.Ok(it) },
                                    onFailure = { Probe.Failed(it.message ?: it.javaClass.simpleName) },
                                )
                            }
                        },
                    ) { Text("测试连接") }
                    if (probe == Probe.Running) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                }
                when (val p = probe) {
                    is Probe.Ok -> Text(
                        if (p.tools.isEmpty()) "已连接，但这个服务没有提供工具。"
                        else "已连接，发现 ${p.tools.size} 个工具：${p.tools.take(5).joinToString("、") { it.remoteName }}" +
                            if (p.tools.size > 5) " 等" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )

                    is Probe.Failed -> Text(
                        "连接失败：${p.reason}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )

                    else -> Unit
                }
            }
        },
        confirmButton = {
            Button(enabled = canSubmit, onClick = { probeJob?.cancel(); onSave(draft()); onClose() }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = { probeJob?.cancel(); onClose() }) { Text("取消") }
        },
    )

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("放弃更改？") },
            text = { Text("名称、地址和请求头的修改不会保存。") },
            confirmButton = {
                TextButton(onClick = { confirmDiscard = false; probeJob?.cancel(); onClose() }) {
                    Text("放弃", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) { Text("继续编辑") }
            },
        )
    }
}
