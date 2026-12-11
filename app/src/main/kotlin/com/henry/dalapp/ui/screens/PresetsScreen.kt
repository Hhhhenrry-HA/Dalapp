package com.henry.dalapp.ui.screens

import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.DEFAULT_MODEL_CONTEXT_LENGTH
import com.henry.dalapp.agent.DEFAULT_MODEL_MAX_OUTPUT_TOKENS
import com.henry.dalapp.agent.ModelCapabilitiesInference
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ModelListAuth
import com.henry.dalapp.agent.ProviderType
import com.henry.dalapp.agent.ReasoningLevel
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * 供应商预设与模型库（两级全屏结构）：
 * - 第一层：供应商预设列表（协议 + URL + 认证信息 为一个预设，下挂多个模型）
 * - 第二层：全屏两页详情页（Tab 1 连接设置 / Tab 2 模型管理与元数据编辑）
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PresetsScreen(
    profiles: List<ProviderProfile>,
    activePresetId: String?,
    onBack: () -> Unit,
    onSelectPreset: (ModelPreset) -> Unit,
    onSaveProfile: (ProviderProfile, String?) -> Unit,
    onDeleteProfile: (String) -> Unit,
    onFetchModels: suspend (ProviderProfile) -> Result<List<String>>,
) {
    var editingProfile by remember { mutableStateOf<ProviderProfile?>(null) }
    var deletingProfile by remember { mutableStateOf<ProviderProfile?>(null) }

    val openEditor = editingProfile
    if (openEditor != null) {
        ProviderDetailScreen(
            initial = openEditor,
            isNew = profiles.none { it.id == openEditor.id },
            activePresetId = activePresetId,
            onBack = { editingProfile = null },
            onSave = { saved, preferredModelId ->
                onSaveProfile(saved, preferredModelId)
                editingProfile = null
            },
            onSelectModel = { saved, model ->
                onSaveProfile(saved, model.id)
                onSelectPreset(saved.toPreset(model))
                editingProfile = null
            },
            onDelete = if (profiles.any { it.id == openEditor.id }) {
                {
                    onDeleteProfile(openEditor.id)
                    editingProfile = null
                }
            } else {
                null
            },
            onFetchModels = onFetchModels,
        )
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("供应商与模型") },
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
                    editingProfile = ProviderProfile(
                        name = "",
                        provider = ProviderType.OPENAI_COMPATIBLE,
                        baseUrl = ProviderType.OPENAI_COMPATIBLE.defaultBaseUrl,
                    )
                },
            ) {
                Icon(Icons.Rounded.Add, contentDescription = "新建供应商预设")
            }
        },
    ) { padding ->
        if (profiles.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("还没有供应商预设", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                Text(
                    "点击右下角 + 添加供应商（协议 + URL + 密钥），一次拉取并勾选添加多个模型。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(profiles, key = { it.id }) { profile ->
                    val hasActiveModel = profile.models.any { it.id == activePresetId }
                    Surface(
                        onClick = { editingProfile = profile },
                        shape = RoundedCornerShape(22.dp),
                        color = if (hasActiveModel) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = profile.effectiveName(),
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = MaterialTheme.colorScheme.secondaryContainer,
                                        ) {
                                            Text(
                                                text = profile.provider.label,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = profile.baseUrl.ifBlank { profile.provider.defaultBaseUrl },
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                IconButton(onClick = { editingProfile = profile }) {
                                    Icon(Icons.Rounded.Edit, contentDescription = "配置供应商与模型")
                                }
                                IconButton(onClick = { deletingProfile = profile }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除供应商")
                                }
                            }

                            Spacer(Modifier.height(10.dp))
                            if (profile.models.isEmpty()) {
                                Text(
                                    text = "尚未添加模型 · 点此进入模型管理",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    profile.models.forEach { model ->
                                        val isActive = model.id == activePresetId
                                        Surface(
                                            onClick = { onSelectPreset(profile.toPreset(model)) },
                                            shape = RoundedCornerShape(14.dp),
                                            color = if (isActive) {
                                                MaterialTheme.colorScheme.primaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.surfaceContainerLowest
                                            },
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = model.effectiveDisplayName(),
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    Spacer(Modifier.height(3.dp))
                                                    ModelCapabilityBadgesRow(model)
                                                }
                                                if (isActive) {
                                                    Icon(
                                                        Icons.Rounded.CheckCircle,
                                                        contentDescription = "当前使用",
                                                        tint = MaterialTheme.colorScheme.primary,
                                                        modifier = Modifier.size(20.dp),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    deletingProfile?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingProfile = null },
            title = { Text("删除供应商预设") },
            text = { Text("确认删除「${target.effectiveName()}」及其下属的 ${target.models.size} 个模型配置？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteProfile(target.id)
                        deletingProfile = null
                    },
                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deletingProfile = null }) { Text("取消") }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProviderDetailScreen(
    initial: ProviderProfile,
    isNew: Boolean,
    activePresetId: String?,
    onBack: () -> Unit,
    onSave: (ProviderProfile, String?) -> Unit,
    onSelectModel: (ProviderProfile, ProviderModel) -> Unit,
    onDelete: (() -> Unit)?,
    onFetchModels: suspend (ProviderProfile) -> Result<List<String>>,
) {
    BackHandler(onBack = onBack)

    var selectedTab by remember { mutableIntStateOf(if (isNew || initial.models.isEmpty()) 0 else 1) }

    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var provider by remember(initial.id) { mutableStateOf(initial.provider) }
    var baseUrl by remember(initial.id) { mutableStateOf(initial.baseUrl) }
    var apiKey by remember(initial.id) { mutableStateOf(initial.apiKey) }
    var modelListAuth by remember(initial.id) { mutableStateOf(initial.modelListAuth) }
    var showApiKey by remember { mutableStateOf(false) }
    var models by remember(initial.id) { mutableStateOf(initial.models) }

    var protocolDropdownExpanded by remember { mutableStateOf(false) }
    var fetching by remember { mutableStateOf(false) }
    var fetchError by remember { mutableStateOf<String?>(null) }
    var fetchedRemoteModels by remember { mutableStateOf<List<String>?>(null) }
    var editingModel by remember { mutableStateOf<ProviderModel?>(null) }
    var addingManualModel by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()

    fun buildDraftProfile(): ProviderProfile = initial.copy(
        name = name.trim().ifBlank { provider.label },
        provider = provider,
        baseUrl = baseUrl.trim().ifBlank { provider.defaultBaseUrl },
        apiKey = apiKey.trim(),
        modelListAuth = modelListAuth,
        models = models,
    )

    fun triggerFetchModels(switchToModelsTab: Boolean) {
        if (fetching) return
        fetching = true
        fetchError = null
        scope.launch {
            onFetchModels(buildDraftProfile())
                .onSuccess { list ->
                    fetchedRemoteModels = list
                    if (switchToModelsTab) selectedTab = 1
                }
                .onFailure { err ->
                    fetchError = err.message ?: "拉取模型失败"
                }
            fetching = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (isNew) "新建供应商预设" else name.ifBlank { provider.label },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (onDelete != null) {
                        IconButton(onClick = onDelete) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除供应商")
                        }
                    }
                    TextButton(
                        onClick = { onSave(buildDraftProfile(), null) },
                    ) {
                        Text("保存", fontWeight = FontWeight.SemiBold)
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding(),
        ) {
            PrimaryTabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text("连接设置") },
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = { Text("模型管理 (${models.size})") },
                )
            }

            when (selectedTab) {
                0 -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    "基本连接信息",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )

                                OutlinedTextField(
                                    value = name,
                                    onValueChange = { name = it },
                                    label = { Text("预设名称") },
                                    placeholder = { Text("例如：Gemini 主力、OpenAI 中转") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )

                                // 协议下拉选择
                                Box(modifier = Modifier.fillMaxWidth()) {
                                    OutlinedTextField(
                                        value = provider.label,
                                        onValueChange = {},
                                        readOnly = true,
                                        label = { Text("接口协议") },
                                        trailingIcon = {
                                            Icon(Icons.Rounded.ArrowDropDown, contentDescription = "展开协议列表")
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Box(
                                        modifier = Modifier
                                            .matchParentSize()
                                            .clickable { protocolDropdownExpanded = true },
                                    )
                                    DropdownMenu(
                                        expanded = protocolDropdownExpanded,
                                        onDismissRequest = { protocolDropdownExpanded = false },
                                        modifier = Modifier.fillMaxWidth(0.86f),
                                    ) {
                                        ProviderType.entries.forEach { candidate ->
                                            DropdownMenuItem(
                                                text = {
                                                    Column {
                                                        Text(candidate.label, fontWeight = FontWeight.Medium)
                                                        Text(
                                                            candidate.defaultBaseUrl,
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        )
                                                    }
                                                },
                                                onClick = {
                                                    val oldDefault = provider.defaultBaseUrl
                                                    provider = candidate
                                                    if (baseUrl.isBlank() || baseUrl == oldDefault) {
                                                        baseUrl = candidate.defaultBaseUrl
                                                    }
                                                    protocolDropdownExpanded = false
                                                },
                                                trailingIcon = if (candidate == provider) {
                                                    { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                                                } else {
                                                    null
                                                },
                                            )
                                        }
                                    }
                                }

                                OutlinedTextField(
                                    value = baseUrl,
                                    onValueChange = { baseUrl = it },
                                    label = { Text("API 地址 (Base URL)") },
                                    placeholder = { Text(provider.defaultBaseUrl) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )

                                OutlinedTextField(
                                    value = apiKey,
                                    onValueChange = { apiKey = it },
                                    label = { Text("API Key") },
                                    singleLine = true,
                                    visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { showApiKey = !showApiKey }) {
                                            Icon(
                                                if (showApiKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                                contentDescription = if (showApiKey) "隐藏密钥" else "显示密钥",
                                            )
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )

                                provider.nativeModelListAuthLabel?.let { nativeLabel ->
                                    Text(
                                        "拉取模型列表的鉴权",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    val options = listOf(ModelListAuth.BEARER to "Bearer", ModelListAuth.NATIVE to nativeLabel)
                                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                        options.forEachIndexed { index, (value, label) ->
                                            SegmentedButton(
                                                selected = modelListAuth == value,
                                                onClick = { modelListAuth = value },
                                                shape = SegmentedButtonDefaults.itemShape(index, options.size),
                                            ) { Text(label) }
                                        }
                                    }
                                    Text(
                                        "中转站一般用 Bearer；直连官方 API 时选 $nativeLabel",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }

                        if (fetchError != null) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.errorContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = fetchError.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.padding(12.dp),
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            FilledTonalButton(
                                onClick = { triggerFetchModels(switchToModelsTab = true) },
                                enabled = !fetching,
                                modifier = Modifier.weight(1f),
                            ) {
                                if (fetching) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                                Spacer(Modifier.width(6.dp))
                                Text("拉取并选择模型")
                            }

                            Button(
                                onClick = { selectedTab = 1 },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("前往模型管理")
                            }
                        }
                    }
                }

                1 -> {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            FilledTonalButton(
                                onClick = { triggerFetchModels(switchToModelsTab = false) },
                                enabled = !fetching,
                                modifier = Modifier.weight(1f),
                            ) {
                                if (fetching) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                                Spacer(Modifier.width(6.dp))
                                Text("拉取并多选")
                            }
                            OutlinedButton(
                                onClick = { addingManualModel = true },
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("手动添加")
                            }
                        }

                        if (fetchError != null) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.errorContainer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = fetchError.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.padding(12.dp),
                                )
                            }
                        }

                        if (models.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(32.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "当前供应商还没有模型。\n点上方「拉取并多选」一次勾选多个模型，或点「手动添加」。",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                items(models, key = { it.id }) { model ->
                                    val isActive = model.id == activePresetId
                                    Surface(
                                        onClick = { editingModel = model },
                                        shape = RoundedCornerShape(18.dp),
                                        color = if (isActive) {
                                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainerLow
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 14.dp, vertical = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = model.effectiveDisplayName(),
                                                    style = MaterialTheme.typography.titleSmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                if (model.displayName.isNotBlank() && model.displayName != model.modelId) {
                                                    Text(
                                                        text = model.modelId,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                                Spacer(Modifier.height(6.dp))
                                                ModelCapabilityBadgesRow(model)
                                            }
                                            TextButton(
                                                onClick = { onSelectModel(buildDraftProfile(), model) },
                                                contentPadding = PaddingValues(horizontal = 8.dp),
                                            ) {
                                                Text(if (isActive) "使用中" else "选用")
                                            }
                                            IconButton(onClick = { editingModel = model }) {
                                                Icon(Icons.Rounded.Tune, contentDescription = "编辑模型参数", modifier = Modifier.size(19.dp))
                                            }
                                            IconButton(
                                                onClick = { models = models.filterNot { it.id == model.id } },
                                            ) {
                                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "移除模型", modifier = Modifier.size(19.dp))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 远端模型竖向多选 BottomSheet（带搜索 + 批量添加）
    fetchedRemoteModels?.let { remoteList ->
        RemoteModelMultiSelectSheet(
            remoteModels = remoteList,
            existingModelIds = models.map { it.modelId }.toSet(),
            onDismiss = { fetchedRemoteModels = null },
            onConfirmAdd = { selectedIds ->
                val existingSet = models.map { it.modelId }.toSet()
                val added = selectedIds
                    .filterNot { it in existingSet }
                    .map { ModelCapabilitiesInference.inferProviderModel(it) }
                models = models + added
                fetchedRemoteModels = null
            },
        )
    }

    // 编辑单个模型元数据 BottomSheet
    editingModel?.let { target ->
        ModelMetadataEditorSheet(
            initial = target,
            isNew = false,
            onDismiss = { editingModel = null },
            onSave = { updated ->
                models = models.map { if (it.id == updated.id) updated else it }
                editingModel = null
            },
        )
    }

    // 手动添加模型 BottomSheet
    if (addingManualModel) {
        ModelMetadataEditorSheet(
            initial = ProviderModel(
                id = UUID.randomUUID().toString(),
                modelId = "",
                displayName = "",
                contextLength = DEFAULT_MODEL_CONTEXT_LENGTH,
                maxOutputTokens = DEFAULT_MODEL_MAX_OUTPUT_TOKENS,
                supportsVision = true,
                supportsReasoning = true,
                supportsTools = true,
            ),
            isNew = true,
            onDismiss = { addingManualModel = false },
            onSave = { created ->
                models = models + created
                addingManualModel = false
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RemoteModelMultiSelectSheet(
    remoteModels: List<String>,
    existingModelIds: Set<String>,
    onDismiss: () -> Unit,
    onConfirmAdd: (List<String>) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(setOf<String>()) }

    val filtered = remember(remoteModels, query) {
        val q = query.trim()
        if (q.isEmpty()) remoteModels else remoteModels.filter { it.contains(q, ignoreCase = true) }
    }
    val selectableFiltered = remember(filtered, existingModelIds) {
        filtered.filterNot { it in existingModelIds }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .padding(horizontal = 16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "选择要添加的模型 (${remoteModels.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, contentDescription = "关闭")
                }
            }

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜索模型名称，如 gemini / gpt / claude…") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Rounded.Close, contentDescription = "清空搜索")
                        }
                    }
                } else {
                    null
                },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "已勾选 ${selected.size} 个（默认上下文 256K，按模型自动预判识图/思考）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        selected = if (selectableFiltered.all { it in selected }) {
                            selected - selectableFiltered.toSet()
                        } else {
                            selected + selectableFiltered
                        }
                    },
                    enabled = selectableFiltered.isNotEmpty(),
                ) {
                    Text(if (selectableFiltered.isNotEmpty() && selectableFiltered.all { it in selected }) "取消全选" else "全选当前")
                }
            }

            HorizontalDivider()

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(filtered, key = { it }) { modelId ->
                    val alreadyAdded = modelId in existingModelIds
                    val isChecked = alreadyAdded || modelId in selected
                    val inferred = remember(modelId) { ModelCapabilitiesInference.inferProviderModel(modelId) }
                    Surface(
                        onClick = {
                            if (!alreadyAdded) {
                                selected = if (modelId in selected) selected - modelId else selected + modelId
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        color = if (isChecked && !alreadyAdded) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                        } else {
                            MaterialTheme.colorScheme.surface
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = isChecked,
                                enabled = !alreadyAdded,
                                onCheckedChange = { checked ->
                                    if (!alreadyAdded) {
                                        selected = if (checked) selected + modelId else selected - modelId
                                    }
                                },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = modelId,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(2.dp))
                                ModelCapabilityBadgesRow(inferred)
                            }
                            if (alreadyAdded) {
                                Text(
                                    text = "已添加",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(end = 8.dp),
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { onConfirmAdd(selected.toList()) },
                enabled = selected.isNotEmpty(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 18.dp),
            ) {
                Text("添加所选模型 (${selected.size})")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ModelMetadataEditorSheet(
    initial: ProviderModel,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (ProviderModel) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var modelId by remember(initial.id) { mutableStateOf(initial.modelId) }
    var displayName by remember(initial.id) { mutableStateOf(initial.displayName) }
    var contextText by remember(initial.id) { mutableStateOf(initial.contextLength.toString()) }
    var maxOutputText by remember(initial.id) { mutableStateOf(initial.maxOutputTokens.toString()) }
    var supportsVision by remember(initial.id) { mutableStateOf(initial.supportsVision) }
    var supportsReasoning by remember(initial.id) { mutableStateOf(initial.supportsReasoning) }
    var supportsTools by remember(initial.id) { mutableStateOf(initial.supportsTools) }
    var reasoningLevel by remember(initial.id) { mutableStateOf(initial.reasoningLevel) }
    var tempText by remember(initial.id) { mutableStateOf(initial.temperature?.toString().orEmpty()) }
    var autoInferredApplied by remember(initial.id) { mutableStateOf(!isNew) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = if (isNew) "手动添加模型" else "模型能力与参数",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            OutlinedTextField(
                value = modelId,
                onValueChange = { next ->
                    modelId = next
                    if (isNew && !autoInferredApplied && next.trim().length >= 3) {
                        val inferred = ModelCapabilitiesInference.inferProviderModel(next)
                        supportsVision = inferred.supportsVision
                        supportsReasoning = inferred.supportsReasoning
                        supportsTools = inferred.supportsTools
                    }
                },
                label = { Text("模型 ID（发给接口的实际名称）") },
                placeholder = { Text("例如：gemini-2.5-pro / gpt-5.2") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = displayName,
                onValueChange = { displayName = it },
                label = { Text("显示名称（留空则同模型 ID）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = contextText,
                onValueChange = { contextText = it.filter(Char::isDigit) },
                label = { Text("上下文窗口上限 (tokens，默认 256K)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(
                    "64K" to 64_000,
                    "128K" to 128_000,
                    "256K" to 256_000,
                    "512K" to 512_000,
                    "1M" to 1_000_000,
                ).forEach { (label, tokens) ->
                    FilterChip(
                        selected = contextText.toIntOrNull() == tokens,
                        onClick = { contextText = tokens.toString() },
                        label = { Text(label) },
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = maxOutputText,
                    onValueChange = { maxOutputText = it.filter(Char::isDigit) },
                    label = { Text("最大输出 tokens") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = tempText,
                    onValueChange = { tempText = it },
                    label = { Text("温度 (可选)") },
                    placeholder = { Text("默认") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                    CapabilitySwitchRow(
                        title = "支持识图（视觉输入）",
                        subtitle = "关闭后将阻止直接向此模型发送图片附件",
                        checked = supportsVision,
                        onCheckedChange = {
                            autoInferredApplied = true
                            supportsVision = it
                        },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    CapabilitySwitchRow(
                        title = "支持推理思考",
                        subtitle = "启用思考强度调节与思考过程折叠块",
                        checked = supportsReasoning,
                        onCheckedChange = {
                            autoInferredApplied = true
                            supportsReasoning = it
                        },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    CapabilitySwitchRow(
                        title = "支持工具调用 (Function Calling)",
                        subtitle = "允许 Agent 使用工作区、搜索、记忆等工具",
                        checked = supportsTools,
                        onCheckedChange = {
                            autoInferredApplied = true
                            supportsTools = it
                        },
                    )
                }
            }

            if (supportsReasoning) {
                Text("默认思考强度", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ReasoningLevel.entries.forEach { level ->
                        FilterChip(
                            selected = reasoningLevel == level,
                            onClick = { reasoningLevel = level },
                            label = { Text(level.labelZh) },
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                ) { Text("取消") }
                Button(
                    enabled = modelId.isNotBlank(),
                    onClick = {
                        val cleanId = modelId.trim()
                        onSave(
                            initial.copy(
                                modelId = cleanId,
                                displayName = displayName.trim().ifBlank { cleanId },
                                contextLength = contextText.toIntOrNull()?.coerceAtLeast(4_096) ?: DEFAULT_MODEL_CONTEXT_LENGTH,
                                maxOutputTokens = maxOutputText.toIntOrNull()?.coerceAtLeast(256) ?: DEFAULT_MODEL_MAX_OUTPUT_TOKENS,
                                supportsVision = supportsVision,
                                supportsReasoning = supportsReasoning,
                                supportsTools = supportsTools,
                                reasoningLevel = if (supportsReasoning) reasoningLevel else ReasoningLevel.OFF,
                                temperature = tempText.trim().toDoubleOrNull(),
                            ),
                        )
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("确认") }
            }
        }
    }
}

@Composable
private fun CapabilitySwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        // 整行可点；开关本身只显示状态，避免与整行重复响应
        Switch(checked = checked, onCheckedChange = null)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ModelCapabilityBadgesRow(model: ProviderModel) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CapabilityMiniTag(
            text = ModelCapabilitiesInference.formatContextTokens(model.contextLength),
            highlight = false,
        )
        if (model.supportsVision) {
            CapabilityMiniTag(text = "识图", icon = Icons.Rounded.Image, highlight = true)
        } else {
            CapabilityMiniTag(text = "仅文本", highlight = false)
        }
        if (model.supportsReasoning) {
            CapabilityMiniTag(text = "思考", icon = Icons.Rounded.Psychology, highlight = true)
        }
        if (model.supportsTools) {
            CapabilityMiniTag(text = "工具", icon = Icons.Rounded.Build, highlight = false)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ModelPresetCapabilityBadgesRow(preset: ModelPreset) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CapabilityMiniTag(
            text = ModelCapabilitiesInference.formatContextTokens(preset.contextLength),
            highlight = false,
        )
        if (preset.supportsVision) {
            CapabilityMiniTag(text = "识图", icon = Icons.Rounded.Image, highlight = true)
        } else {
            CapabilityMiniTag(text = "仅文本", highlight = false)
        }
        if (preset.supportsReasoning) {
            CapabilityMiniTag(text = "思考", icon = Icons.Rounded.Psychology, highlight = true)
        }
        if (preset.supportsTools) {
            CapabilityMiniTag(text = "工具", icon = Icons.Rounded.Build, highlight = false)
        }
    }
}

@Composable
private fun CapabilityMiniTag(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    highlight: Boolean,
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (highlight) {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.78f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(11.dp),
                    tint = if (highlight) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = if (highlight) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
