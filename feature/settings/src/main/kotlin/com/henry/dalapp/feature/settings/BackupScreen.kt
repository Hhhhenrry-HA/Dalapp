package com.henry.dalapp.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.henry.dalapp.ui.components.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale


private const val BACKUP_SCOPE = "备份本机助手的对话、现存附件和私有记忆，以及手机上的共享记忆、用户资料、模型服务、技能、MCP、SSH 设备和应用设置。"
private const val BACKUP_EXCLUSIONS = "不含任务日志、工作区、SSH 助手授权、服务器配对与未同步回手机的记忆、语音服务配置或音频缓存。"
private const val RESTORE_SCOPE = "同一助手的对话和同一模型服务的完整模型列表会被替换。同一条记忆、技能、MCP 和 SSH 设备资料会被覆盖；其他条目保留。应用设置和用户资料会更新。恢复的共享记忆也会同步给当前已授权的服务器。已恢复的 SSH 设备须重新授权给助手。"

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
    var pendingImport by remember { mutableStateOf<android.net.Uri?>(null) }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) pendingImport = uri
    }
    val stamp = remember { SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) }

    SubPageScaffold("备份与恢复", onBack) { padding ->
        LazyColumn(
            modifier = Modifier
                .dalappPageWidth()
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            item {
                SectionCard(
                    title = "导出备份",
                    subtitle = "$BACKUP_SCOPE $BACKUP_EXCLUSIONS",
                ) {
                    DalappSwitchRow(
                        title = "包含 API Key 与登录凭据",
                        subtitle = if (includeSecrets) "备份文件不加密，请妥善保管。" else "恢复时，只保留同一条目、连接目标未变的本机凭据。",
                        checked = includeSecrets,
                        onCheckedChange = { includeSecrets = it },
                        subtitleColor = if (includeSecrets) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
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
                    subtitle = "只支持当前格式的 Dalapp 备份。文件校验不通过或条目归属冲突时拒绝恢复。",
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

    pendingImport?.let { uri ->
        AlertDialog(
            onDismissRequest = { pendingImport = null },
            title = { Text("用此备份恢复？") },
            text = { Text(RESTORE_SCOPE) },
            confirmButton = {
                TextButton(onClick = { pendingImport = null; onImport(uri) }) {
                    Text("恢复", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { pendingImport = null }) { Text("取消") } },
        )
    }
}
