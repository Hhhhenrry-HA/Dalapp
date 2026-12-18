package com.henry.dalapp.feature.memory

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.MemoryDocEntity
import com.henry.dalapp.ui.components.*


// -----------------------------------------------------------------------------
// 1. 记忆与人设页（纯文本 Markdown + SQLite 全文索引）
// -----------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryAndPersonaScreen(
    settings: AppSettings,
    memories: List<MemoryDocEntity>,
    onSearchMemories: suspend (String) -> List<MemoryDocEntity>,
    onSavePersona: (String, String) -> Unit,
    onSaveMemory: suspend (String, String, String?) -> Boolean,
    onDeleteMemory: (MemoryDocEntity) -> Unit,
    onBack: () -> Unit,
) {
    var nameDraft by remember { mutableStateOf(settings.assistantName) }
    var personaDraft by remember { mutableStateOf(settings.personaPrompt) }
    // 草稿最近一次同步时的设置值，用来判断草稿是否被手动编辑过。
    var baseName by remember { mutableStateOf(settings.assistantName) }
    var basePersona by remember { mutableStateOf(settings.personaPrompt) }
    var searchQuery by remember { mutableStateOf("") }
    var displayedMemories by remember(memories) { mutableStateOf(memories) }
    var editingDoc by remember { mutableStateOf<MemoryEdit?>(null) }
    var pendingDelete by remember { mutableStateOf<MemoryDocEntity?>(null) }
    var discardPersona by remember { mutableStateOf(false) }
    // 与 MemoryViewModel.savePersona 的规范化保持一致，保存后不会因首尾空白仍显示“未保存”。
    val personaDirty = nameDraft.trim().ifBlank { "Dalapp" } != settings.assistantName ||
        personaDraft.trim() != settings.personaPrompt
    val leave: () -> Unit = { if (personaDirty) discardPersona = true else onBack() }
    val newMemory: () -> Unit = { editingDoc = MemoryEdit("notes/preference.md", "# 我的偏好\n", isNew = true) }
    BackHandler(enabled = personaDirty, onBack = leave)

    // 外部设置变化时只同步未编辑的草稿，正在编辑的内容不被覆盖。
    LaunchedEffect(settings.assistantName, settings.personaPrompt) {
        val untouched = nameDraft == baseName && personaDraft == basePersona
        if (untouched || !personaDirty) {
            nameDraft = settings.assistantName
            personaDraft = settings.personaPrompt
        }
        baseName = settings.assistantName
        basePersona = settings.personaPrompt
    }

    LaunchedEffect(searchQuery, memories) {
        displayedMemories = onSearchMemories(searchQuery)
    }

    SubPageScaffold(
        title = "记忆与人设",
        onBack = leave,
        actions = {
            DalappIconButton(Icons.Rounded.Add, "新建记忆", newMemory)
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .dalappPageWidth()
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                        OutlinedTextField(
                            value = nameDraft,
                            onValueChange = { nameDraft = it },
                            label = { Text("助手名称") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = personaDraft,
                            onValueChange = { personaDraft = it },
                            label = { Text("长期人设与回复风格（留空则采用默认风格）") },
                            minLines = 3,
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
                        ) {
                            Button(enabled = personaDirty, onClick = { onSavePersona(nameDraft, personaDraft) }) {
                                Text("保存身份设置")
                            }
                            if (personaDirty) {
                                Text(
                                    "未保存",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            item {
                Text("长期记忆", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    label = { Text("搜索记忆") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (displayedMemories.isEmpty()) {
                item {
                    if (searchQuery.isBlank()) {
                        Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                            Text(
                                text = "还没有记忆文件。可以把偏好、常用信息记成 Markdown。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FilledTonalButton(onClick = newMemory) { Text("新建记忆") }
                        }
                    } else {
                        Text(
                            text = "没有匹配的记忆。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                items(displayedMemories, key = { it.path }) { doc ->
                    Surface(
                        onClick = { editingDoc = MemoryEdit(doc.path, doc.body, isNew = false) },
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(doc.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                                Text(
                                    doc.path,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    doc.body.take(120).replace('\n', ' '),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            DalappIconButton(Icons.Rounded.DeleteOutline, "删除记忆 ${doc.title}", { pendingDelete = doc })
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { doc ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除记忆？") },
            text = { Text("将删除 ${doc.path}，无法恢复。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteMemory(doc)
                        pendingDelete = null
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
        )
    }

    if (discardPersona) {
        AlertDialog(
            onDismissRequest = { discardPersona = false },
            title = { Text("身份设置未保存") },
            text = { Text("助手名称或人设的改动还没保存，离开后会丢失。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        discardPersona = false
                        onBack()
                    },
                ) { Text("放弃更改") }
            },
            dismissButton = {
                TextButton(onClick = { discardPersona = false }) { Text("继续编辑") }
            },
        )
    }

    editingDoc?.let { edit ->
        var pathDraft by remember(edit) { mutableStateOf(edit.path) }
        var bodyDraft by remember(edit) { mutableStateOf(edit.body) }
        var discardEdit by remember(edit) { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        var saving by remember(edit) { mutableStateOf(false) }
        var failed by remember(edit) { mutableStateOf(false) }
        val editDirty = pathDraft != edit.path || bodyDraft != edit.body
        val closeEdit: () -> Unit = {
            if (!saving) {
                if (editDirty) discardEdit = true else editingDoc = null
            }
        }
        AlertDialog(
            onDismissRequest = closeEdit,
            properties = DialogProperties(dismissOnClickOutside = !editDirty),
            title = { Text(if (edit.isNew) "新建 Markdown 记忆" else "编辑 Markdown 记忆") },
            text = {
                DalappDialogBody {
                    OutlinedTextField(
                        value = pathDraft,
                        onValueChange = { pathDraft = it; failed = false },
                        label = { Text("相对路径 (.md)") },
                        supportingText = if (!edit.isNew) { { Text("已有记忆不能改路径") } } else null,
                        readOnly = !edit.isNew || saving,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = bodyDraft,
                        onValueChange = { bodyDraft = it },
                        readOnly = saving,
                        label = { Text("Markdown 内容") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (failed) {
                        Text(if (edit.isNew) "未保存，请检查路径或换一个未使用的文件名。"
                            else "未保存，原文可能已更新。请先复制草稿，再重新打开核对。",
                            color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !saving && pathDraft.isNotBlank(),
                    onClick = {
                        saving = true
                        scope.launch {
                            try {
                                failed = !onSaveMemory(pathDraft, bodyDraft, if (edit.isNew) null else edit.body)
                                if (!failed) editingDoc = null
                            } finally {
                                saving = false
                            }
                        }
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = closeEdit, enabled = !saving) { Text("取消") }
            },
        )
        if (discardEdit) {
            AlertDialog(
                onDismissRequest = { discardEdit = false },
                title = { Text("放弃对记忆的修改？") },
                text = { Text("${pathDraft.ifBlank { edit.path }} 的改动尚未保存。") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            discardEdit = false
                            editingDoc = null
                        },
                    ) { Text("放弃更改") }
                },
                dismissButton = {
                    TextButton(onClick = { discardEdit = false }) { Text("继续编辑") }
                },
            )
        }
    }
}

/** 记忆编辑对话框的初始内容；只有新建时允许填写路径。 */
private data class MemoryEdit(val path: String, val body: String, val isNew: Boolean)

