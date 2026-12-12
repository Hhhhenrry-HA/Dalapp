package com.henry.dalapp.feature.settings

import com.henry.dalapp.ui.components.*import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale


// ---------- 备份与恢复 ----------

@Composable
fun BackupScreen(
    busy: Boolean,
    onExport: (android.net.Uri, Boolean) -> Unit,
    onImport: (android.net.Uri) -> Unit,
    onBack: () -> Unit,
) {
    var includeSecrets by remember { mutableStateOf(false) }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) onExport(uri, includeSecrets)
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImport(uri)
    }
    val stamp = remember { SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) }

    SubPageScaffold("备份与恢复", onBack) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SectionCard(
                    title = "导出备份",
                    subtitle = "把对话、附件、模型预设、记忆、技能、MCP 与 SSH 配置，以及外观、联网、生图与语音设置打包成一个 ZIP 文件。",
                ) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .toggleable(value = includeSecrets, role = Role.Switch, onValueChange = { includeSecrets = it }),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("包含 API Key 与登录凭据", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                if (includeSecrets) "备份文件将以明文保存这些密钥，请妥善保管。" else "不包含时，恢复后需要重新填写密钥。",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (includeSecrets) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(checked = includeSecrets, onCheckedChange = null)
                    }
                    Button(
                        onClick = { exportLauncher.launch("dalapp-backup-$stamp.zip") },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (busy) "处理中…" else "选择保存位置并导出") }
                }
            }
            item {
                SectionCard(
                    title = "从备份恢复",
                    subtitle = "恢复前会先完整校验文件，损坏或被改动的备份会被拒绝；恢复中途出错会整体撤回，现有数据不受影响。" +
                        "校验通过后，备份中的条目会覆盖同一条目、设置整体替换，本机其他数据保留。",
                ) {
                    FilledTonalButton(
                        onClick = { importLauncher.launch(arrayOf("application/zip", "application/octet-stream")) },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (busy) "处理中…" else "选择备份文件") }
                }
            }
        }
    }
}
