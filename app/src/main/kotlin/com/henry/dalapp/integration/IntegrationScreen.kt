package com.henry.dalapp.integration

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.henry.dalapp.ui.components.SubPageScaffold

/** PROCESS_TEXT needs its own standard activity: singleTask cannot return an edited selection. */
class SelectedTextActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action != Intent.ACTION_PROCESS_TEXT) return finish()
        val selection = runCatching { intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString() }.getOrNull()
        if (selection.isNullOrBlank() || selection.length > SYSTEM_DRAFT_TEXT_LIMIT) return finish()
        val editable = !intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        setContent {
            MaterialTheme {
                var text by rememberSaveable { mutableStateOf<String>(selection) }
                AlertDialog(onDismissRequest = ::finish, title = { Text("选中文字") }, text = {
                    OutlinedTextField(text, { if (it.length <= SYSTEM_DRAFT_TEXT_LIMIT) text = it }, minLines = 3, maxLines = 8,
                        label = { Text("可补充问题或编辑原文") })
                }, confirmButton = {
                    TextButton(enabled = text.isNotBlank(), onClick = {
                        startActivity(systemIntent(this@SelectedTextActivity, action = "choose").putExtra(Intent.EXTRA_TEXT, text))
                        finish()
                    }) { Text("带到 Dalapp") }
                }, dismissButton = {
                    if (editable) TextButton(onClick = {
                        setResult(RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, text)); finish()
                    }) { Text("替换选中文字") }
                    else TextButton(onClick = ::finish) { Text("取消") }
                })
            }
        }
    }
}

@Composable
internal fun IncomingDialog(entry: Incoming, targets: List<SystemTarget>, ready: Boolean,
                            dismiss: () -> Unit, skill: (android.net.Uri) -> Unit, backup: (android.net.Uri) -> Unit,
                            device: () -> Unit, open: (SystemTarget) -> Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val names by produceState<List<String>?>(if (entry.files.isEmpty()) emptyList() else null, entry) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            entry.files.map { uri ->
                runCatching {
                    context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }
                }.getOrNull()?.take(200) ?: uri.lastPathSegment.orEmpty().take(200)
            }
        }
    }
    val key = names.orEmpty().any { it.lowercase() in setOf("id_rsa", "id_ed25519", "id_ecdsa", "id_dsa") ||
        it.substringAfterLast(".").lowercase() in setOf("pem", "key", "p12", "pfx", "jks") }
    val archive = names.orEmpty().any { it.startsWith("dalapp-backup-", true) && it.endsWith(".zip", true) }
    val protected = key || archive
    val direct = targets.firstOrNull { it.id == entry.target && entry.accepts(it) }
    var rejected by remember(entry) { mutableStateOf(false) }
    fun choose(item: SystemTarget) { if (open(item)) dismiss() else rejected = true }
    // A shortcut may be invoked by another app. Opening a microphone or camera requires a tap.
    LaunchedEffect(direct, ready, names) {
        if (names != null && !protected && ready && direct != null && entry.mode == "compose" && !rejected) choose(direct)
    }
    AlertDialog(onDismissRequest = dismiss, title = {
        Text(when (entry.mode) { "voice" -> "选择助手并开始语音输入"; "camera" -> "选择助手并拍照"; else -> "打开到…" })
    }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (entry.text.isNotBlank()) Text(entry.text.take(180), maxLines = 4)
            if (entry.files.isNotEmpty()) {
                Text("${entry.files.size} 个文件 · 服务器私聊仅支持文字")
                names.orEmpty().forEach { Text(it, maxLines = 2) }
                if (names != null && !protected && entry.text.isBlank()) {
                    if (names?.singleOrNull()?.endsWith(".md", true) == true) {
                        TextButton(onClick = { skill(entry.files.single()); dismiss() }) { Text("作为技能草稿打开") }
                    }
                    WorkspaceImport(entry.files, dismiss)
                }
            }
            if (protected) {
                Text("请单独处理私钥和备份，不放入聊天。")
                if (entry.files.size == 1 && entry.text.isBlank()) {
                    if (archive) TextButton(onClick = { backup(entry.files.single()); dismiss() }) { Text("前往备份恢复确认") }
                    if (key) TextButton(onClick = { device(); dismiss() }) { Text("到设备管理选择 SSH 连接并导入私钥") }
                }
                return@Column
            }
            if (entry.text.isNotBlank() || entry.files.isNotEmpty()) Text("放入草稿，确认后才发送。", style = MaterialTheme.typography.bodySmall)
            if (!ready || names == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else {
                if (rejected) Text("暂时无法添加，请检查原草稿或选择其他目标。", color = MaterialTheme.colorScheme.error)
                val items = targets.filter(entry::accepts).sortedByDescending { it == direct }
                if (items.isEmpty()) Text("没有可用的聊天目标，请先创建手机助手。")
                for (item in items) OutlinedButton(onClick = { choose(item) }, modifier = Modifier.fillMaxWidth()) {
                    Text("${item.name} · ${item.device}")
                }
            }
        }
    }, confirmButton = { TextButton(onClick = dismiss) { Text("取消") } })
}

@Composable
internal fun SystemIntegrationScreen(targets: List<SystemTarget>, back: () -> Unit) {
    SubPageScaffold("系统集成", back) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("从其他应用带入", style = MaterialTheme.typography.titleMedium)
            Text("分享文字、链接或文件，或在选中文字后点 Dalapp。每次最多 10 个文件。收到的内容不会自动发送。")
            HorizontalDivider()
            ShortcutSettings(targets)
            HorizontalDivider()
            ReplySettings()
            HorizontalDivider()
            AssistantSettings(targets)
            HorizontalDivider()
            WorkspaceAccessSettings()
        }
    }
}
