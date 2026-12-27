package com.henry.dalapp.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.saveable.rememberSaveable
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


private const val BACKUP_SCOPE = "备份本机好友的设定（含音色绑定和已保存的外貌参考图）、对话、现存附件和私有记忆，以及手机上的共享记忆、用户资料、模型服务、技能、MCP、SSH 设备和应用设置。"
private const val BACKUP_EXCLUSIONS = "不含任务日志、工作区、好友的媒体权限、SSH 好友授权、服务器好友设定和配对信息、未同步回手机的记忆、语音服务配置及其凭据、音色收藏或音频缓存。"
private const val RESTORE_SCOPE = "同一好友的对话和同一模型服务的完整模型列表会被替换。同一条记忆、技能、MCP 和 SSH 设备资料会被覆盖；其他条目保留。应用设置和用户资料会更新。恢复的配置、密钥和共享记忆也会同步到已开启自动同步的设备。已恢复的 SSH 设备须重新授权给好友。"
private const val RESTORE_VALIDATION = "仅支持可恢复的 Dalapp 备份。文件校验不通过或条目归属冲突时不会写入。"
private const val RESTORE_FRIEND_SCOPE = "备份中的性别、外貌、参考图和音色绑定会替换同一好友的对应设定；不含这些设定的旧备份不会清除它们。已有好友保留本机图片和语音权限，新恢复的好友使用时会先询问。"

@Composable
fun BackupScreen(
    busy: Boolean,
    onExport: (android.net.Uri, Boolean, String?) -> Unit,
    onImport: (android.net.Uri, String) -> Unit,
    onBack: () -> Unit,
    incoming: android.net.Uri? = null, consumed: () -> Unit = {},
) {
    var includeSecrets by rememberSaveable { mutableStateOf(false) }
    var encryptBackup by rememberSaveable { mutableStateOf(false) }
    val encrypted = includeSecrets || encryptBackup
    // Passwords never enter saved instance state. If Android recreates the picker, fail closed.
    var password by remember { mutableStateOf("") }
    var repeatPassword by remember { mutableStateOf("") }
    val ready = !encrypted || (password.trim().length >= 12 && repeatPassword == password)
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) {
            onExport(uri, includeSecrets, if (!ready) null else if (encrypted) password else "")
            password = ""
            repeatPassword = ""
        }
    }
    var pendingImport by remember { mutableStateOf<android.net.Uri?>(null) }
    androidx.compose.runtime.LaunchedEffect(incoming, busy, pendingImport) {
        if (incoming != null && !busy && pendingImport == null) {
            pendingImport = incoming
            consumed()
        }
    }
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
                        subtitle = if (includeSecrets) "包含凭据时必须加密。" else "不导出单独保存的 API Key、密码和私钥。",
                        checked = includeSecrets,
                        onCheckedChange = { includeSecrets = it; password = ""; repeatPassword = "" },
                        subtitleColor = if (includeSecrets) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!includeSecrets) DalappSwitchRow(
                        title = "加密备份",
                        subtitle = "聊天、附件和服务地址也可能含有敏感内容。",
                        checked = encryptBackup,
                        onCheckedChange = { encryptBackup = it; password = ""; repeatPassword = "" },
                    )
                    if (encrypted) {
                        Text("密码至少 12 位，恢复时需要它，忘记后无法找回。ZIP 内的文件名仍可见。", style = MaterialTheme.typography.bodySmall)
                        SecretField("设置备份密码", password) { password = it }
                        SecretField("再次输入密码", repeatPassword) { repeatPassword = it }
                        if (repeatPassword.isNotEmpty() && repeatPassword != password) {
                            Text("两次密码不一致", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    Button(
                        onClick = { exportLauncher.launch("dalapp-backup-$stamp.zip") },
                        enabled = !busy && ready,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (busy) "处理中…" else "选择保存位置并导出") }
                }
            }
            item {
                SectionCard(
                    title = "从备份恢复",
                    subtitle = RESTORE_VALIDATION,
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
        var restorePassword by remember(uri) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { pendingImport = null },
            title = { Text("用此备份恢复？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                    Text(RESTORE_SCOPE)
                    Text(RESTORE_FRIEND_SCOPE)
                    SecretField("备份密码（未加密请留空）", restorePassword) { restorePassword = it }
                }
            },
            confirmButton = {
                TextButton(onClick = { pendingImport = null; onImport(uri, restorePassword) }) {
                    Text("恢复", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { pendingImport = null }) { Text("取消") } },
        )
    }
}
