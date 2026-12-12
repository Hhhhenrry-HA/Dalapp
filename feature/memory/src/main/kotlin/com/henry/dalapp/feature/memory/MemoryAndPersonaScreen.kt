package com.henry.dalapp.feature.memory

import com.henry.dalapp.ui.components.*import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.draw.clip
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.MemoryDocEntity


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

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("记忆与人设") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { editingDoc = "notes/preference.md" to "# 我的偏好\n" }) {
                        Icon(Icons.Rounded.Add, contentDescription = "新建记忆")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                Text("长期记忆文件（Markdown + SQLite 全文索引）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("全文检索记忆…") },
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
                            IconButton(onClick = { onDeleteMemory(doc.path) }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除记忆")
                            }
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
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                        minLines = 6,
                        maxLines = 12,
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

