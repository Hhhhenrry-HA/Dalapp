package com.henry.dalapp.ui.screens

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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.WebSearchProvider
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.MessageSearchHit
import kotlinx.coroutines.delay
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
    onSearch: suspend (String) -> List<MessageSearchHit>,
    onOpenHit: (MessageSearchHit) -> Unit,
    onBack: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<MessageSearchHit>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }

    LaunchedEffect(query) {
        val q = query.trim()
        if (q.isEmpty()) {
            hits = emptyList()
            return@LaunchedEffect
        }
        delay(250)
        searching = true
        hits = onSearch(q)
        searching = false
    }

    SubPageScaffold("搜索全部消息", onBack) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("输入关键词，搜索所有对话中的消息") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = { if (searching) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) },
                singleLine = true,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            when {
                query.isBlank() -> EmptyHint("在这里能找到任何一段聊过的话，点结果直接跳到原消息。")
                !searching && hits.isEmpty() -> EmptyHint("没有找到包含「${query.trim()}」的消息。")
                else -> LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    items(hits, key = { it.messageId }) { hit ->
                        SearchHitCard(hit, query.trim()) { onOpenHit(hit) }
                    }
                }
            }
        }
    }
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
                SectionCard(
                    title = "图片生成",
                    subtitle = "启用后，你可以直接让助手画图，生成的图片会显示在对话里。",
                ) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(ImageGenProvider.entries) { p ->
                            FilterChip(
                                selected = img.provider == p,
                                onClick = {
                                    onUpdate {
                                        it.copy(
                                            imageGen = it.imageGen.copy(
                                                provider = p,
                                                baseUrl = p.defaultBaseUrl,
                                                model = p.defaultModel,
                                            ),
                                        )
                                    }
                                },
                                label = { Text(p.labelZh) },
                            )
                        }
                    }
                    if (img.provider != ImageGenProvider.NONE) {
                        PlainField("接口地址", img.baseUrl) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(baseUrl = v)) } }
                        SecretField("API Key", img.apiKey) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(apiKey = v)) } }
                        PlainField("模型", img.model) { v -> onUpdate { it.copy(imageGen = it.imageGen.copy(model = v)) } }
                        if (img.provider == ImageGenProvider.OPENAI) {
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
private fun PlainField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("包含 API Key 与登录凭据", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                if (includeSecrets) "备份文件将以明文保存这些密钥，请妥善保管。" else "不包含时，恢复后需要重新填写密钥。",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (includeSecrets) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(checked = includeSecrets, onCheckedChange = { includeSecrets = it })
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
