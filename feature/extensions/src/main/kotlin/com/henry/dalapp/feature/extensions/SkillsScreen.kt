package com.henry.dalapp.feature.extensions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.ui.components.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SkillsScreen(
    skills: List<SkillDocument>,
    activeSkillIds: Set<String>,
    onSaveSkill: (SkillDocument) -> Unit,
    onToggleSkill: (SkillDocument, Boolean) -> Unit,
    onDeleteSkill: (String) -> Unit,
    onBack: () -> Unit,
) {
    var editingSkill by remember { mutableStateOf<SkillDocument?>(null) }
    var isCreating by remember { mutableStateOf(false) }

    SubPageScaffold(
        title = "技能",
        onBack = onBack,
        actions = {
            DalappIconButton(
                icon = Icons.Rounded.Add,
                label = "新建技能",
                onClick = {
                    isCreating = true
                    editingSkill = SkillDocument(
                        id = "custom-skill",
                        name = "新技能",
                        description = "简短说明何时调用此技能",
                        body = "# 使用步骤\n\n1. 先确认目标与上下文。\n2. 给出清晰直接的结果。",
                        enabled = true,
                    )
                },
            )
        },
    ) { padding ->
        if (skills.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "还没有技能。点击右上角 + 新建一份按需载入的技能指南。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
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
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "对话时只向模型提供简短技能目录；模型按需调用 skill_read 后才载入全文，避免浪费上下文。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }
                items(skills, key = { it.id }) { skill ->
                    val activatedInChat = activeSkillIds.contains(skill.id)
                    Surface(
                        onClick = {
                            isCreating = false
                            editingSkill = skill
                        },
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Rounded.AutoAwesome,
                                    contentDescription = null,
                                    tint = if (skill.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                                        Text(skill.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                        if (activatedInChat) {
                                            Surface(
                                                shape = RoundedCornerShape(8.dp),
                                                color = MaterialTheme.colorScheme.primaryContainer,
                                            ) {
                                                Text(
                                                    "本会话已激活",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = "${skill.id}.md",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = skill.enabled,
                                    modifier = Modifier.semantics { contentDescription = skill.name },
                                    onCheckedChange = { onToggleSkill(skill, it) },
                                )
                            }
                            if (skill.description.isNotBlank()) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = skill.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Small, Alignment.End), modifier = Modifier.fillMaxWidth()) {
                                TextButton(
                                    onClick = {
                                        isCreating = false
                                        editingSkill = skill
                                    },
                                ) {
                                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("编辑")
                                }
                                TextButton(onClick = { onDeleteSkill(skill.id) }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("删除")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    editingSkill?.let { initial ->
        var idDraft by remember(initial) { mutableStateOf(initial.id) }
        var nameDraft by remember(initial) { mutableStateOf(initial.name) }
        var descDraft by remember(initial) { mutableStateOf(initial.description) }
        var bodyDraft by remember(initial) { mutableStateOf(initial.body) }

        AlertDialog(
            onDismissRequest = { editingSkill = null },
            title = { Text(if (isCreating) "新建技能" else "编辑技能") },
            text = {
                DalappDialogBody {
                    OutlinedTextField(
                        value = idDraft,
                        onValueChange = { idDraft = it },
                        label = { Text("标识（英文/短横线）") },
                        enabled = isCreating,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = nameDraft,
                        onValueChange = { nameDraft = it },
                        label = { Text("技能名称") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = descDraft,
                        onValueChange = { descDraft = it },
                        label = { Text("简短说明（用于目录触发）") },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = bodyDraft,
                        onValueChange = { bodyDraft = it },
                        label = { Text("技能指南（Markdown）") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = idDraft.isNotBlank() && nameDraft.isNotBlank(),
                    onClick = {
                        onSaveSkill(
                            initial.copy(
                                id = idDraft.trim(),
                                name = nameDraft.trim(),
                                description = descDraft.trim(),
                                body = bodyDraft,
                            ),
                        )
                        editingSkill = null
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { editingSkill = null }) { Text("取消") }
            },
        )
    }
}
