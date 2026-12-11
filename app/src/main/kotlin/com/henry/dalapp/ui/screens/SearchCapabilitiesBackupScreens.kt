package com.henry.dalapp.ui.screens

import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import com.henry.dalapp.storage.ConversationSummary
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.WebSearchProvider
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.MessageSearchHit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubPageScaffold(title: String, onBack: () -> Unit, content: @Composable (PaddingValues) -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
        content = content,
    )
}

@Composable
private fun SectionCard(title: String, subtitle: String? = null, content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            content()
        }
    }
}

// ---------- 全文搜索 ----------

@Composable
fun MessageSearchScreen(
    conversations: List<ConversationSummary>,
    onSearch: suspend (String) -> List<MessageSearchHit>,
    onOpenConversation: (String) -> Unit,
    onOpenHit: (MessageSearchHit) -> Unit,
    onBack: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<MessageSearchHit>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val trimmed = query.trim()
    val titleMatches = remember(conversations, trimmed) {
        if (trimmed.isEmpty()) emptyList() else conversations.filter { it.title.contains(trimmed, ignoreCase = true) }
    }

    // 用户是专门来搜的，进页就聚焦弹键盘
    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    LaunchedEffect(trimmed) {
        if (trimmed.isEmpty()) {
            hits = emptyList()
            return@LaunchedEffect
        }
        delay(250)
        searching = true
        hits = onSearch(trimmed)
        searching = false
    }

    SubPageScaffold("搜索聊天记录", onBack) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜对话标题或消息内容") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = { if (searching) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) },
                singleLine = true,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester),
            )
            Spacer(Modifier.height(10.dp))
            when {
                trimmed.isEmpty() -> EmptyHint("能找到任何一段聊过的话，点结果直接跳到原消息。")
                !searching && hits.isEmpty() && titleMatches.isEmpty() -> EmptyHint("没有找到包含「$trimmed」的对话或消息。")
                else -> LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    if (titleMatches.isNotEmpty()) {
                        item(key = "h:titles") { SearchSectionHeader("对话") }
                        items(titleMatches, key = { "c:" + it.id }) { conv ->
                            Surface(
                                onClick = { onOpenConversation(conv.id) },
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = conv.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
                                )
                            }
                        }
                    }
                    if (hits.isNotEmpty()) {
                        item(key = "h:messages") { SearchSectionHeader("消息") }
                        items(hits, key = { "m:" + it.messageId }) { hit ->
                            SearchHitCard(hit, trimmed) { onOpenHit(hit) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchSectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 6.dp),
    )
}

@Composable
private fun EmptyHint(text: String) {
    Box(Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SearchHitCard(hit: MessageSearchHit, query: String, onClick: () -> Unit) {
    val dateFmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    val highlight = MaterialTheme.colorScheme.primary
    val snippet = remember(hit.content, query) { snippetAround(hit.content, query) }
    val annotated = remember(snippet, query, highlight) {
        buildAnnotatedString {
            var start = 0
            while (true) {
                val idx = snippet.indexOf(query, start, ignoreCase = true)
                if (idx < 0 || query.isEmpty()) {
                    append(snippet.substring(start))
                    break
                }
                append(snippet.substring(start, idx))
                withStyle(SpanStyle(color = highlight, fontWeight = FontWeight.Bold)) {
                    append(snippet.substring(idx, idx + query.length))
                }
                start = idx + query.length
            }
        }
    }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    hit.conversationTitle,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    (if (hit.role == "USER") "我 · " else "助手 · ") + dateFmt.format(Date(hit.createdAt)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(annotated, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun snippetAround(content: String, query: String): String {
    val flat = content.replace('\n', ' ')
    val idx = flat.indexOf(query, ignoreCase = true)
    if (idx <= 40) return flat
    return "…" + flat.substring(idx - 30)
}

// ---------- 联网 · 生图 · 语音 ----------

@Composable
fun CapabilitiesScreen(
    settings: AppSettings,
    onUpdate: ((AppSettings) -> AppSettings) -> Unit,
    onBack: () -> Unit,
) {
    SubPageScaffold("联网、生图与语音", onBack) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                val web = settings.webSearch
                SectionCard(
                    title = "联网搜索",
                    subtitle = "启用后，助手可以搜索网页并读取网页正文；读取网页不需要额外配置。",
                ) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(WebSearchProvider.entries) { p ->
                            FilterChip(
                                selected = web.provider == p,
                                onClick = { onUpdate { it.copy(webSearch = it.webSearch.copy(provider = p)) } },
                                label = { Text(p.labelZh) },
                            )
                        }
                    }
                    if (web.provider != WebSearchProvider.NONE) {
                        SecretField("${web.provider.labelZh} API Key", web.apiKey) { v ->
                            onUpdate { it.copy(webSearch = it.webSearch.copy(apiKey = v)) }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("每次返回结果数", modifier = Modifier.weight(1f))
                            Text("${web.maxResults}", style = MaterialTheme.typography.labelLarge)
                        }
                        Slider(
                            value = web.maxResults.toFloat(),
                            onValueChange = { v -> onUpdate { it.copy(webSearch = it.webSearch.copy(maxResults = v.roundToInt())) } },
                            valueRange = 1f..10f,
                            steps = 8,
                        )
                    }
                }
            }

            item {
                val img = settings.imageGen
                val context = LocalContext.current
                val scope = rememberCoroutineScope()
                var workflowStatus by remember { mutableStateOf<String?>(null) }
                val pickWorkflow = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri == null) return@rememberLauncherForActivityResult
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                val text = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                                    ?: error("无法读取所选文件")
                                AgentJson.parseToJsonElement(text).jsonObject
                                text
                            }
                        }
                        result.onSuccess { json ->
                            onUpdate { it.copy(imageGen = it.imageGen.copy(comflyWorkflowJson = json)) }
                            workflowStatus = "已导入工作流（${json.length} 字符）"
                        }.onFailure { err ->
                            workflowStatus = "导入失败：${err.message ?: "不是有效的 JSON 工作流"}"
                        }
                    }
                }
                val providerHint = when (img.provider) {
                    ImageGenProvider.NONE -> "启用后，你可以直接让助手画图或改图，生成的图片会显示在对话里并可存相册。"
                    ImageGenProvider.GPT_RESPONSES -> "支持文生图、引用对话图片改图、透明背景与 GIF 动图。"
                    ImageGenProvider.GEMINI -> "支持文生图、引用对话图片改图、透明 PNG 与多画幅/高清尺寸。"
                    ImageGenProvider.NOVELAI -> "支持 NovelAI V5 文生图与正负面提示词，直接输出原图 PNG。"
                    ImageGenProvider.COMFLY -> "连接自定义 ComfyUI / Comfly API 工作流生图，支持正负面提示词与采样参数。"
                    ImageGenProvider.OPENAI -> "兼容标准 OpenAI Images 文生图接口。"
                }
                SectionCard(
                    title = "图片生成",
                    subtitle = providerHint,
                ) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(ImageGenProvider.entries) { p ->
                            FilterChip(
                                selected = img.provider == p,
                                onClick = {
                                    workflowStatus = null
                                    onUpdate {
                                        it.copy(
                                            imageGen = it.imageGen.copy(
                                                provider = p,
                                                baseUrl = p.defaultBaseUrl,
                                                model = p.defaultModel,
                                                size = p.defaultSize.ifEmpty { it.imageGen.size },
                                            ),
                                        )
                                    }
                                },
                                label = { Text(p.labelZh) },
                            )
                        }
                    }
                    when (img.provider) {
                        ImageGenProvider.NONE -> Unit

                        ImageGenProvider.GPT_RESPONSES -> {
                            PlainField("接口地址（支持第三方网关）", img.baseUrl) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(baseUrl = v)) } }
                            SecretField("API Key", img.apiKey) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(apiKey = v)) } }
                            PlainField("外层主模型", img.mainModel) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(mainModel = v)) } }
                            PlainField("图像模型", img.model) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(model = v)) } }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PlainField("默认尺寸", img.size, Modifier.weight(1f)) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(size = v)) } }
                                PlainField("质量", img.quality, Modifier.weight(1f)) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(quality = v)) } }
                            }
                        }

                        ImageGenProvider.GEMINI -> {
                            PlainField("接口地址（支持第三方网关）", img.baseUrl) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(baseUrl = v)) } }
                            SecretField("API Key", img.apiKey) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(apiKey = v)) } }
                            PlainField("模型", img.model) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(model = v)) } }
                        }

                        ImageGenProvider.NOVELAI -> {
                            SecretField("NovelAI Token", img.apiKey) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(apiKey = v)) } }
                            PlainField("模型", img.model) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(model = v)) } }
                            PlainField("接口地址（默认官方流地址）", img.baseUrl) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(baseUrl = v)) } }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PlainField("默认尺寸", img.size, Modifier.weight(1f)) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(size = v)) } }
                                PlainField("步数", img.novelAiSteps.toString(), Modifier.weight(0.6f)) { v ->
                                    v.toIntOrNull()?.let { n -> onUpdate { it.copy(imageGen = it.imageGen.copy(novelAiSteps = n)) } }
                                }
                                PlainField("CFG", img.novelAiScale.toString(), Modifier.weight(0.6f)) { v ->
                                    v.toDoubleOrNull()?.let { d -> onUpdate { it.copy(imageGen = it.imageGen.copy(novelAiScale = d)) } }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PlainField("采样器", img.novelAiSampler, Modifier.weight(1f)) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(novelAiSampler = v)) } }
                                PlainField("调度器", img.novelAiScheduler, Modifier.weight(1f)) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(novelAiScheduler = v)) } }
                            }
                        }

                        ImageGenProvider.COMFLY -> {
                            PlainField("服务地址（http:// 或 https://）", img.baseUrl) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(baseUrl = v)) } }
                            SecretField("登录凭据（可选，格式 用户名:密码）", img.apiKey) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(apiKey = v)) } }
                            PlainField("默认尺寸", img.size) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(size = v)) } }
                            FilledTonalButton(
                                onClick = { pickWorkflow.launch(arrayOf("application/json", "text/plain", "*/*")) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(if (img.comflyWorkflowJson.isBlank()) "从文件导入工作流 JSON" else "重新导入工作流 JSON（已配置）")
                            }
                            workflowStatus?.let { status ->
                                Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            MultilineField("工作流 JSON（API 格式）", img.comflyWorkflowJson, maxLines = 5) { v ->
                                onUpdate { it.copy(imageGen = it.imageGen.copy(comflyWorkflowJson = v)) }
                            }
                            MultilineField("节点映射 JSON", img.comflyNodeMapJson, maxLines = 4) { v ->
                                onUpdate { it.copy(imageGen = it.imageGen.copy(comflyNodeMapJson = v)) }
                            }
                        }

                        ImageGenProvider.OPENAI -> {
                            PlainField("接口地址", img.baseUrl) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(baseUrl = v)) } }
                            SecretField("API Key", img.apiKey) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(apiKey = v)) } }
                            PlainField("模型", img.model) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(model = v)) } }
                            PlainField("默认尺寸", img.size) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(size = v)) } }
                        }
                    }
                }
            }

            item {
                SectionCard(
                    title = "语音",
                    subtitle = "输入框的麦克风使用系统语音识别；回复的「朗读」使用系统文字转语音。",
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("朗读语速", modifier = Modifier.weight(1f))
                        Text("${(settings.ttsSpeechRate * 100).roundToInt()}%", style = MaterialTheme.typography.labelLarge)
                    }
                    Slider(
                        value = settings.ttsSpeechRate,
                        onValueChange = { v -> onUpdate { it.copy(ttsSpeechRate = (v * 10).roundToInt() / 10f) } },
                        valueRange = 0.5f..2.0f,
                        steps = 14,
                    )
                }
            }
        }
    }
}

@Composable
private fun PlainField(
    label: String,
    value: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        shape = RoundedCornerShape(14.dp),
        modifier = modifier,
    )
}

@Composable
private fun MultilineField(
    label: String,
    value: String,
    maxLines: Int = 5,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        minLines = 2,
        maxLines = maxLines,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun SecretField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    )
}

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
