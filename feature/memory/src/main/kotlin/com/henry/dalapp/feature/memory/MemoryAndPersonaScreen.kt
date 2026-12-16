package com.henry.dalapp.feature.memory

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
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
    onSaveMemory: (String, String) -> Unit,
    onDeleteMemory: (String) -> Unit,
    onBack: () -> Unit,
) {
    var nameDraft by remember(settings.assistantName) { mutableStateOf(settings.assistantName) }
    var personaDraft by remember(settings.personaPrompt) { mutableStateOf(settings.personaPrompt) }
    var searchQuery by remember { mutableStateOf("") }
    var displayedMemories by remember(memories) { mutableStateOf(memories) }
    var editingDoc by remember { mutableStateOf<Pair<String, String>?>(null) }

    LaunchedEffect(searchQuery, memories) {
        displayedMemories = onSearchMemories(searchQuery)
    }

    SubPageScaffold(
        title = "记忆与人设",
        onBack = onBack,
        actions = {
            DalappIconButton(Icons.Rounded.Add, "新建记忆", { editingDoc = "notes/preference.md" to "# 我的偏好\n" })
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
                        Text("身份与交流风格", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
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
                        Button(onClick = { onSavePersona(nameDraft, personaDraft) }) {
                            Text("保存身份设置")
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
                    Text(
                        text = "暂无记忆文件。你可以点右上角 + 手动新建，或在对话中直接让 Dalapp 帮你记住。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(displayedMemories, key = { it.path }) { doc ->
                    Surface(
                        onClick = { editingDoc = doc.path to doc.body },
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
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    doc.body.take(120).replace('\n', ' '),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            DalappIconButton(Icons.Rounded.DeleteOutline, "删除记忆 ${doc.title}", { onDeleteMemory(doc.path) })
                        }
                    }
                }
            }
        }
    }

    editingDoc?.let { (initPath, initBody) ->
        var pathDraft by remember(initPath) { mutableStateOf(initPath) }
        var bodyDraft by remember(initPath) { mutableStateOf(initBody) }
        AlertDialog(
            onDismissRequest = { editingDoc = null },
            title = { Text("编辑 Markdown 记忆") },
            text = {
                DalappDialogBody {
                    OutlinedTextField(
                        value = pathDraft,
                        onValueChange = { pathDraft = it },
                        label = { Text("相对路径 (.md)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = bodyDraft,
                        onValueChange = { bodyDraft = it },
                        label = { Text("Markdown 内容") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = pathDraft.isNotBlank(),
                    onClick = {
                        onSaveMemory(pathDraft, bodyDraft)
                        editingDoc = null
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { editingDoc = null }) { Text("取消") }
            },
        )
    }
}

