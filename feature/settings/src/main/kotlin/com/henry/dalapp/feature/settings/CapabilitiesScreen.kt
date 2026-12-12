package com.henry.dalapp.feature.settings

import com.henry.dalapp.ui.components.*import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.WebSearchProvider
import com.henry.dalapp.storage.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlin.math.roundToInt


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

