package com.henry.dalapp.ui.screens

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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderType
import com.henry.dalapp.agent.ReasoningLevel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PresetsScreen(
    presets: List<ModelPreset>,
    activePresetId: String?,
    onBack: () -> Unit,
    onSelectPreset: (ModelPreset) -> Unit,
    onSavePreset: (ModelPreset, Boolean) -> Unit,
    onDeletePreset: (String) -> Unit,
    onFetchModels: suspend (ModelPreset) -> Result<List<String>>,
) {
    var editing by remember { mutableStateOf<ModelPreset?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("模型预设库") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = {
                    editing = ModelPreset(
                        name = "",
                        provider = ProviderType.OPENAI_COMPATIBLE,
                        baseUrl = ProviderType.OPENAI_COMPATIBLE.defaultBaseUrl,
                        model = "",
                    )
                },
            ) {
                Icon(Icons.Rounded.Add, contentDescription = "新增预设")
            }
        },
    ) { padding ->
        if (presets.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("还没有模型预设", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text(
                    "点击右下角 + 添加直连模型（支持 OpenAI 兼容、Responses、Anthropic、Google、Vertex 中转）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(presets, key = { it.id }) { preset ->
                    val selected = preset.id == activePresetId
                    Surface(
                        onClick = { onSelectPreset(preset) },
                        shape = RoundedCornerShape(18.dp),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = preset.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    if (selected) {
                                        Spacer(Modifier.width(6.dp))
                                        Icon(
                                            Icons.Rounded.CheckCircle,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                }
                                Text(
                                    text = "${preset.provider.label} · ${preset.model}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "上下文 ${preset.contextLength / 1000}K · 思考 ${preset.reasoningLevel.labelZh}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { editing = preset }) {
                                Icon(Icons.Rounded.Edit, contentDescription = "编辑")
                            }
                            IconButton(onClick = { onDeletePreset(preset.id) }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除")
                            }
                        }
                    }
                }
            }
        }
    }

    editing?.let { initial ->
        PresetEditorDialog(
            initial = initial,
            onDismiss = { editing = null },
            onFetchModels = onFetchModels,
            onSave = { saved ->
                onSavePreset(saved, presets.isEmpty() || saved.id == activePresetId)
                editing = null
            },
        )
    }
}

@Composable
private fun PresetEditorDialog(
    initial: ModelPreset,
    onDismiss: () -> Unit,
    onFetchModels: suspend (ModelPreset) -> Result<List<String>>,
    onSave: (ModelPreset) -> Unit,
) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var provider by remember(initial.id) { mutableStateOf(initial.provider) }
    var baseUrl by remember(initial.id) { mutableStateOf(initial.baseUrl) }
    var apiKey by remember(initial.id) { mutableStateOf(initial.apiKey) }
    var model by remember(initial.id) { mutableStateOf(initial.model) }
    var contextLenText by remember(initial.id) { mutableStateOf(initial.contextLength.toString()) }
    var supportsReasoning by remember(initial.id) { mutableStateOf(initial.supportsReasoning) }
    var fetchedModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var fetchError by remember { mutableStateOf<String?>(null) }
    var isFetching by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.name.isBlank()) "新建模型预设" else "编辑模型预设") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("直连渠道", style = MaterialTheme.typography.labelMedium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(ProviderType.entries) { p ->
                        FilterChip(
                            selected = provider == p,
                            onClick = {
                                val oldDefault = provider.defaultBaseUrl
                                provider = p
                                if (baseUrl.isBlank() || baseUrl == oldDefault) {
                                    baseUrl = p.defaultBaseUrl
                                }
                            },
                            label = { Text(p.label, maxLines = 1) },
                        )
                    }
                }

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("预设名称") },
                    placeholder = { Text("例如 DeepSeek / Claude / Gemini") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("接口地址 (Base URL)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("API Key（免密反代可留空）") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("模型 ID") },
                    placeholder = { Text("例如 gpt-4.1 / claude-sonnet-4 / gemini-2.5-pro") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        enabled = !isFetching,
                        onClick = {
                            isFetching = true
                            fetchError = null
                            scope.launch {
                                val temp = initial.copy(provider = provider, baseUrl = baseUrl, apiKey = apiKey)
                                onFetchModels(temp)
                                    .onSuccess { list ->
                                        fetchedModels = list
                                        if (model.isBlank() && list.isNotEmpty()) model = list.first()
                                    }
                                    .onFailure { fetchError = it.message ?: "拉取失败" }
                                isFetching = false
                            }
                        },
                    ) {
                        if (isFetching) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        Text("拉取模型列表")
                    }
                }

                if (fetchError != null) {
                    Text(fetchError!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }

                if (fetchedModels.isNotEmpty()) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(fetchedModels.take(30)) { m ->
                            FilterChip(
                                selected = model == m,
                                onClick = {
                                    model = m
                                    if (name.isBlank()) name = m
                                },
                                label = { Text(m, maxLines = 1) },
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = contextLenText,
                    onValueChange = { contextLenText = it.filter(Char::isDigit) },
                    label = { Text("上下文窗口上限 (tokens)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("支持思考强度调节", modifier = Modifier.weight(1f))
                    Switch(checked = supportsReasoning, onCheckedChange = { supportsReasoning = it })
                }
            }
        },
        confirmButton = {
            Button(
                enabled = model.isNotBlank(),
                onClick = {
                    val resolvedName = name.trim().ifBlank { model.trim() }
                    val ctxLen = contextLenText.toIntOrNull()?.coerceAtLeast(4_096) ?: 128_000
                    onSave(
                        initial.copy(
                            name = resolvedName,
                            provider = provider,
                            baseUrl = baseUrl.trim().ifBlank { provider.defaultBaseUrl },
                            apiKey = apiKey.trim(),
                            model = model.trim(),
                            contextLength = ctxLen,
                            supportsReasoning = supportsReasoning,
                            reasoningLevel = if (supportsReasoning) initial.reasoningLevel else ReasoningLevel.OFF,
                        ),
                    )
                },
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
