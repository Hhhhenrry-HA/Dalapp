package com.henry.dalapp.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.agent.WebSearchProvider
import com.henry.dalapp.ui.components.*
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject

@Composable
fun WebSearchSettingsScreen(
    web: WebSearchConfig,
    onUpdate: ((WebSearchConfig) -> WebSearchConfig) -> Unit,
    onBack: () -> Unit,
) {
    SubPageScaffold("联网搜索", onBack) { padding ->
        LazyColumn(Modifier.dalappPageWidth().fillMaxSize().padding(padding), contentPadding = PaddingValues(DalappSpacing.Page)) {
            item {
                SectionCard("搜索服务", "搜索词会发送给所选服务。直接读取网页无需配置。") {
                    ProviderChoices(WebSearchProvider.entries, web.provider, WebSearchProvider.NONE, { it.labelZh },
                        if (web.apiKey.isNotBlank() || web.endpointOverride.isNotBlank()) "当前服务的密钥和自定义地址会被清除。" else null,
                    ) { target ->
                        onUpdate { it.withProvider(target) }
                    }
                    if (web.provider != WebSearchProvider.NONE) {
                        SecretField("API Key", web.apiKey) { v ->
                            onUpdate { it.copy(apiKey = v) }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("每次返回结果数", modifier = Modifier.weight(1f))
                            Text("${web.maxResults}", style = MaterialTheme.typography.labelLarge)
                        }
                        Slider(
                            value = web.maxResults.toFloat(),
                            onValueChange = { v -> onUpdate { it.copy(maxResults = v.roundToInt()) } },
                            valueRange = 1f..10f,
                            steps = 8,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ImageGenerationScreen(
    img: ImageGenConfig,
    onUpdate: ((ImageGenConfig) -> ImageGenConfig) -> Unit,
    onBack: () -> Unit,
) {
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
                onUpdate { it.copy(comflyWorkflowJson = json) }
                workflowStatus = null
            }.onFailure { err ->
                workflowStatus = "导入失败：${err.message ?: "不是有效的 JSON 工作流"}"
            }
        }
    }
    SubPageScaffold("图片生成", onBack) { padding ->
        LazyColumn(Modifier.dalappPageWidth().fillMaxSize().padding(padding), contentPadding = PaddingValues(DalappSpacing.Page)) {
            item {
                SectionCard("绘图服务", "提示词和使用的参考图会发送给所选服务。") {
                    ProviderChoices(ImageGenProvider.entries, img.provider, ImageGenProvider.NONE, { it.labelZh }, img.switchWarning()) { target ->
                        workflowStatus = null
                        onUpdate { it.withProvider(target) }
                    }
                    when (img.provider) {
                        ImageGenProvider.NONE -> Unit

                        ImageGenProvider.GPT_RESPONSES -> {
                            PlainField("接口地址", img.baseUrl) { v -> onUpdate { it.copy(baseUrl = v) } }
                            SecretField("API Key", img.apiKey) { v -> onUpdate { it.copy(apiKey = v) } }
                            PlainField("外层主模型", img.mainModel) { v -> onUpdate { it.copy(mainModel = v) } }
                            PlainField("图像模型", img.model) { v -> onUpdate { it.copy(model = v) } }
                            PlainField("默认尺寸", img.size) { v -> onUpdate { it.copy(size = v) } }
                            PlainField("质量", img.quality) { v -> onUpdate { it.copy(quality = v) } }
                        }

                        ImageGenProvider.GEMINI -> {
                            PlainField("接口地址", img.baseUrl) { v -> onUpdate { it.copy(baseUrl = v) } }
                            SecretField("API Key", img.apiKey) { v -> onUpdate { it.copy(apiKey = v) } }
                            PlainField("模型", img.model) { v -> onUpdate { it.copy(model = v) } }
                        }

                        ImageGenProvider.NOVELAI -> {
                            SecretField("NovelAI Token", img.apiKey) { v -> onUpdate { it.copy(apiKey = v) } }
                            PlainField("模型", img.model) { v -> onUpdate { it.copy(model = v) } }
                            PlainField("接口地址", img.baseUrl) { v -> onUpdate { it.copy(baseUrl = v) } }
                            PlainField("默认尺寸", img.size) { v -> onUpdate { it.copy(size = v) } }
                            NumberField(
                                label = "步数",
                                value = img.novelAiSteps,
                                rangeHint = "请输入 1–50 的整数",
                                keyboardType = KeyboardType.Number,
                                parse = { s -> s.trim().toIntOrNull()?.takeIf { n -> n in 1..50 } },
                            ) { n -> onUpdate { it.copy(novelAiSteps = n) } }
                            NumberField(
                                label = "CFG",
                                value = img.novelAiScale,
                                rangeHint = "请输入 0–20 的数值",
                                keyboardType = KeyboardType.Decimal,
                                parse = { s -> s.trim().toDoubleOrNull()?.takeIf { d -> d.isFinite() && d in 0.0..20.0 } },
                            ) { d -> onUpdate { it.copy(novelAiScale = d) } }
                            PlainField("采样器", img.novelAiSampler) { v -> onUpdate { it.copy(novelAiSampler = v) } }
                            PlainField("调度器", img.novelAiScheduler) { v -> onUpdate { it.copy(novelAiScheduler = v) } }
                        }

                        ImageGenProvider.COMFLY -> {
                            PlainField("服务地址", img.baseUrl) { v -> onUpdate { it.copy(baseUrl = v) } }
                            SecretField("登录凭据（可选）", img.apiKey) { v -> onUpdate { it.copy(apiKey = v) } }
                            Text("格式为 用户名:密码", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            PlainField("默认尺寸", img.size) { v -> onUpdate { it.copy(size = v) } }
                            FilledTonalButton(
                                onClick = { pickWorkflow.launch(arrayOf("application/json", "text/plain", "*/*")) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(if (img.comflyWorkflowJson.isBlank()) "从文件导入工作流 JSON" else "重新导入工作流 JSON")
                            }
                            workflowStatus?.let { status ->
                                Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            MultilineField("API 工作流 JSON", img.comflyWorkflowJson, maxLines = 5) { v ->
                                onUpdate { it.copy(comflyWorkflowJson = v) }
                            }
                            MultilineField("节点映射 JSON", img.comflyNodeMapJson, maxLines = 4) { v ->
                                onUpdate { it.copy(comflyNodeMapJson = v) }
                            }
                        }

                        ImageGenProvider.OPENAI -> {
                            PlainField("接口地址", img.baseUrl) { v -> onUpdate { it.copy(baseUrl = v) } }
                            SecretField("API Key", img.apiKey) { v -> onUpdate { it.copy(apiKey = v) } }
                            PlainField("模型", img.model) { v -> onUpdate { it.copy(model = v) } }
                            PlainField("默认尺寸", img.size) { v -> onUpdate { it.copy(size = v) } }
                        }
                    }
                }
            }
        }
    }
}

internal fun WebSearchConfig.withProvider(target: WebSearchProvider): WebSearchConfig =
    if (provider == target) this else copy(provider = target, apiKey = "", endpointOverride = "")

internal fun ImageGenConfig.withProvider(target: ImageGenProvider): ImageGenConfig =
    if (provider == target) this else copy(
        provider = target,
        apiKey = "",
        baseUrl = target.defaultBaseUrl,
        model = target.defaultModel,
        size = target.defaultSize.ifEmpty { ImageGenConfig().size },
    )

private fun ImageGenConfig.switchWarning(): String? {
    val custom = baseUrl != provider.defaultBaseUrl || model != provider.defaultModel ||
        size != provider.defaultSize.ifEmpty { ImageGenConfig().size }
    return when {
        apiKey.isNotBlank() -> "当前服务的凭据会被清除，地址、模型和尺寸会重置。"
        custom -> "当前服务的地址、模型和尺寸会重置。"
        else -> null
    }
}

/** 数值输入：本地保存文本，允许空串、"1." 等中间状态；能解析且在范围内才回写。 */
@Composable
private fun <T : Any> NumberField(
    label: String,
    value: T,
    rangeHint: String,
    keyboardType: KeyboardType,
    parse: (String) -> T?,
    onValid: (T) -> Unit,
) {
    var text by remember { mutableStateOf(value.toString()) }
    var focused by remember { mutableStateOf(false) }
    // 未聚焦时跟随外部值；失焦时若文本无效或与当前值不一致，恢复为当前值。
    LaunchedEffect(value, focused) {
        if (!focused && parse(text) != value) text = value.toString()
    }
    val invalid = parse(text) == null
    OutlinedTextField(
        value = text,
        onValueChange = { s ->
            text = s
            parse(s)?.let(onValid)
        },
        label = { Text(label) },
        singleLine = true,
        isError = invalid,
        supportingText = if (invalid) ({ Text(rangeHint) }) else null,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused },
    )
}

@Composable
private fun <T : Any> ProviderChoices(
    providers: List<T>, selected: T, disabled: T, label: (T) -> String, warning: String?, onSelect: (T) -> Unit,
) {
    var requested by remember(selected) { mutableStateOf<T?>(null) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
        providers.forEach { provider ->
            FilterChip(
                selected = selected == provider,
                onClick = {
                    if (selected != provider) {
                        if (warning == null) onSelect(provider) else requested = provider
                    }
                },
                label = { Text(label(provider)) },
            )
        }
    }
    val target = requested ?: return
    val disabling = target == disabled
    AlertDialog(
        onDismissRequest = { requested = null },
        title = { Text(if (disabling) "停用当前服务？" else "切换到 ${label(target)}？") },
        text = { Text(warning.orEmpty()) },
        confirmButton = { TextButton(onClick = { requested = null; onSelect(target) }) { Text(if (disabling) "停用" else "切换") } },
        dismissButton = { TextButton(onClick = { requested = null }) { Text("取消") } },
    )
}
