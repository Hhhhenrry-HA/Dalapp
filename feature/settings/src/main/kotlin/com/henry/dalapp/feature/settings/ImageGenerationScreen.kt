package com.henry.dalapp.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.ComflyNode
import com.henry.dalapp.agent.ComflyRole
import com.henry.dalapp.agent.ComflyWorkflow
import com.henry.dalapp.agent.GEMINI_DEFAULT_VERSION
import com.henry.dalapp.agent.ImageGenChoices
import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.ImageGenProviderProfile
import com.henry.dalapp.agent.geminiRoutePreview
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TEST_PROMPT = "一只橘猫趴在洒满阳光的窗台上，水彩风格"

@Composable
fun ImageGenerationScreen(
    img: ImageGenConfig,
    onUpdate: ((ImageGenConfig) -> ImageGenConfig) -> Unit,
    setup: ImageGenSetupViewModel,
    testDraw: TestDraw,
    models: ModelFetch,
    onBack: () -> Unit,
    retryRead: (() -> Unit)? = null,
) {
    DisposableEffect(setup) {
        onDispose { setup.cancelDraw() }
    }

    DisposableEffect(setup, img.provider, img.baseUrl, img.apiKey) {
        onDispose { setup.closeModels() }
    }

    fun editProfile(change: (ImageGenProviderProfile) -> ImageGenProviderProfile) =
        onUpdate { it.updateProfile(img.provider, change) }

    SubPageScaffold("图片生成", onBack) { padding ->
        LazyColumn(
            Modifier.dalappPageWidth().fillMaxSize().padding(padding),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page),
        ) {
            item {
                if (retryRead != null) {
                    ProviderReadError(retryRead)
                    return@item
                }
                SectionCard("绘图服务", "提示词和使用的参考图会发送给所选服务。各渠道密钥与参数独立保存。") {
                    Text(androidx.compose.ui.res.stringResource(R.string.settings_channel_sync), style = MaterialTheme.typography.bodySmall)
                    ProviderChoices(ImageGenProvider.entries, img.provider, { it.labelZh }) { target ->
                        setup.dismissResult()
                        setup.closeModels()
                        onUpdate { it.selectProvider(target) }
                    }
                    key(img.provider) {
                        ProviderFields(img, onUpdate, ::editProfile, models, setup)
                    }
                }
            }
            if (retryRead == null && img.provider == ImageGenProvider.COMFLY) {
                item { ComflySection(img, onUpdate) }
            }
            if (retryRead == null && img.provider != ImageGenProvider.NONE) {
                item { TestDrawSection(img, testDraw, setup) }
            }
        }
    }

    val loaded = models as? ModelFetch.Loaded
    if (loaded != null && loaded.provider == img.provider) {
        ModelPickerDialog(loaded.models, img.model, onDismiss = setup::closeModels) { picked ->
            editProfile { it.copy(model = picked) }
            setup.closeModels()
        }
    }
}

@Composable
private fun ProviderFields(
    img: ImageGenConfig,
    onUpdate: ((ImageGenConfig) -> ImageGenConfig) -> Unit,
    editProfile: ((ImageGenProviderProfile) -> ImageGenProviderProfile) -> Unit,
    models: ModelFetch,
    setup: ImageGenSetupViewModel,
) {
    @Composable
    fun Model(label: String) = ModelField(label, img.model, models, { v -> editProfile { it.copy(model = v) } }) {
        setup.fetchModels(img)
    }

    @Composable
    fun Endpoint(label: String) {
        PlainField(label, img.baseUrl) { v -> editProfile { it.copy(baseUrl = v) } }
        ApiHttpNotice(com.henry.dalapp.agent.ApiHttpRisk.of(img.baseUrl.ifBlank { img.provider.defaultBaseUrl }))
    }

    when (img.provider) {
        ImageGenProvider.NONE -> Unit

        ImageGenProvider.GPT_RESPONSES -> {
            Endpoint("接口地址")
            SecretField("API Key", img.apiKey) { v -> editProfile { it.copy(apiKey = v) } }
            PlainField("外层主模型", img.mainModel) { v -> onUpdate { it.copy(mainModel = v) } }
            Model("图像模型")
            ChoiceField("默认尺寸", img.size, sizeOptions(ImageGenChoices.GPT_SIZES), custom = WxhCustom) { v -> editProfile { it.copy(size = v) } }
            ChoiceField("质量", img.quality.ifEmpty { "high" }, ImageGenChoices.GPT_QUALITIES.map { it to qualityLabel(it) }) { v ->
                editProfile { it.copy(quality = v) }
            }
            ChoiceField("背景", img.background.ifEmpty { "auto" }, ImageGenChoices.BACKGROUNDS.map { it to backgroundLabel(it) }) { v ->
                editProfile { it.copy(background = v) }
            }
            FormatField(img.outputFormat) { v -> editProfile { it.copy(outputFormat = v) } }
        }

        ImageGenProvider.GEMINI -> {
            Endpoint("接口地址")
            val route = img.geminiRoutePreview()
            when {
                route == null -> Hint("请填写完整的服务地址，例如 https://example.com。")
                route.version.equals("/v1", ignoreCase = true) ->
                    Hint("绘图路径：${route.path}。已保留 /v1。若从 OpenAI 兼容接口复制地址，请确认服务是否支持这条路径。去掉末尾的 /v1 即可使用 $GEMINI_DEFAULT_VERSION。")
                else -> Hint("绘图路径：${route.path}。地址不含版本号时会补上 $GEMINI_DEFAULT_VERSION，已有版本号和代理前缀会保留。")
            }
            SecretField("API Key", img.apiKey) { v -> editProfile { it.copy(apiKey = v) } }
            Model("模型")
            ChoiceField("默认画面比例", img.aspectRatio, listOf("" to "由模型决定") + ImageGenChoices.GEMINI_ASPECT_RATIOS.map { it to it }) { v ->
                editProfile { it.copy(aspectRatio = v) }
            }
            ChoiceField(
                "默认分辨率",
                img.size.takeIf { it in ImageGenChoices.GEMINI_TIERS }.orEmpty(),
                listOf("" to "模型默认") + ImageGenChoices.GEMINI_TIERS.map { it to it },
            ) { v -> editProfile { it.copy(size = v) } }
        }

        ImageGenProvider.NOVELAI -> {
            SecretField("NovelAI Token", img.apiKey) { v -> editProfile { it.copy(apiKey = v) } }
            ChoiceField("模型", img.model, ImageGenChoices.NOVELAI_MODELS.map { it to novelAiModelLabel(it) }, custom = TextCustom) { v ->
                editProfile { it.copy(model = v) }
            }
            ChoiceField("默认尺寸", img.size, sizeOptions(ImageGenChoices.NOVELAI_SIZES), custom = WxhCustom) { v -> editProfile { it.copy(size = v) } }
            val medium = img.model.trim() == ImageGenChoices.NOVELAI_MEDIUM
            if (medium) {
                Hint("此模型固定使用 ${ImageGenChoices.MEDIUM_STEPS} 步和 ${samplerLabel(ImageGenChoices.MEDIUM_SAMPLER)} 采样器。")
            } else NumberField(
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
            if (!medium) ChoiceField("采样器", img.novelAiSampler, ImageGenChoices.NOVELAI_SAMPLERS.map { it to samplerLabel(it) }, custom = TextCustom) { v ->
                onUpdate { it.copy(novelAiSampler = v) }
            }
            ChoiceField("调度器", img.novelAiScheduler, ImageGenChoices.NOVELAI_SCHEDULERS.map { it to schedulerLabel(it) }, custom = TextCustom) { v ->
                onUpdate { it.copy(novelAiScheduler = v) }
            }
            Endpoint("接口地址")
            Hint("可以填反代基础地址或完整的生图地址。留空使用 NovelAI 官方服务。")
        }

        ImageGenProvider.COMFLY -> {
            Endpoint("服务地址")
            SecretField("登录凭据（可选）", img.apiKey) { v -> editProfile { it.copy(apiKey = v) } }
            Hint("格式为 用户名:密码")
            ChoiceField("默认尺寸", img.size, sizeOptions(ImageGenChoices.DIFFUSION_SIZES), custom = WxhCustom) { v -> editProfile { it.copy(size = v) } }
        }

        ImageGenProvider.OPENAI -> {
            Endpoint("接口地址")
            SecretField("API Key", img.apiKey) { v -> editProfile { it.copy(apiKey = v) } }
            Model("模型")
            ChoiceField("默认尺寸", img.size, sizeOptions(ImageGenChoices.GPT_SIZES), custom = WxhCustom) { v -> editProfile { it.copy(size = v) } }
            ChoiceField("质量", img.quality.ifEmpty { "auto" }, ImageGenChoices.OPENAI_IMAGE_QUALITIES.map { it to qualityLabel(it) }) { v ->
                editProfile { it.copy(quality = v) }
            }
            ChoiceField("背景", img.background.ifEmpty { "auto" }, ImageGenChoices.BACKGROUNDS.map { it to backgroundLabel(it) }) { v ->
                editProfile { it.copy(background = v) }
            }
            FormatField(img.outputFormat) { v -> editProfile { it.copy(outputFormat = v) } }
        }
    }
}

// ---------- Comfly 工作流与节点映射 ----------

@Composable
private fun ComflySection(img: ImageGenConfig, onUpdate: ((ImageGenConfig) -> ImageGenConfig) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var importError by remember { mutableStateOf<String?>(null) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    val pickWorkflow = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val text = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: error("无法读取所选文件")
                    text to ComflyWorkflow.nodes(text)
                }
            }
            result.onSuccess { (json, nodes) ->
                importError = null
                // 新工作流的节点 ID 与旧映射无关，导入时按结构重新推断。
                onUpdate { it.copy(comflyWorkflowJson = json, comflyNodeMapJson = ComflyWorkflow.writeMap(ComflyWorkflow.guess(nodes))) }
            }.onFailure {
                importError = "无法读取或识别所选工作流，请选择 ComfyUI 导出的 API 格式 JSON。"
            }
        }
    }
    val parsed = remember(img.comflyWorkflowJson) {
        img.comflyWorkflowJson.takeIf { it.isNotBlank() }?.let { runCatching { ComflyWorkflow.nodes(it) } }
    }
    val nodes = parsed?.getOrNull()
    val map = remember(img.comflyNodeMapJson) { ComflyWorkflow.readMap(img.comflyNodeMapJson) }

    SectionCard("工作流", "在 ComfyUI 中用「导出（API）」保存工作流，再在这里导入。导入后会自动找出提示词、种子、尺寸和输出节点，请核对。") {
        FilledTonalButton(
            onClick = { pickWorkflow.launch(arrayOf("application/json", "text/plain", "*/*")) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (img.comflyWorkflowJson.isBlank()) "导入工作流" else "重新导入工作流")
        }
        importError?.let { ErrorText(it) }
        parsed?.exceptionOrNull()?.let { ErrorText("当前工作流无法读取，请重新导入 API 格式工作流。") }
        if (nodes != null) {
            ComflyRole.entries.forEach { role ->
                val options = ComflyWorkflow.candidates(nodes, role)
                NodeChoice(role, map[role], options) { picked ->
                    val next = if (picked == null) map - role else map + (role to picked)
                    onUpdate { it.copy(comflyNodeMapJson = ComflyWorkflow.writeMap(next)) }
                }
            }
            if (!ComflyWorkflow.isComplete(nodes, map)) {
                ErrorText("还有必选位置没有选好节点，暂时无法出图。")
            }
        }
        TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起原始内容" else "查看或编辑原始内容") }
        if (advanced) {
            MultilineField("API 工作流 JSON", img.comflyWorkflowJson, maxLines = 6) { v -> onUpdate { it.copy(comflyWorkflowJson = v) } }
            MultilineField("节点映射 JSON", img.comflyNodeMapJson, maxLines = 4) { v -> onUpdate { it.copy(comflyNodeMapJson = v) } }
        }
    }
}

@Composable
private fun NodeChoice(role: ComflyRole, selected: String?, options: List<ComflyNode>, onPick: (String?) -> Unit) {
    val choices = buildList {
        if (!role.required) add("" to "不使用")
        options.forEach { add(it.id to nodeLabel(it)) }
    }
    val current = selected.orEmpty()
    val missing = role.required && options.none { it.id == current }
    ChoiceField(
        label = roleLabel(role),
        value = current,
        options = choices,
        placeholder = if (options.isEmpty()) "工作流里没有合适的节点" else "请选择节点",
        isError = missing,
    ) { v -> onPick(v.ifEmpty { null }) }
}

private fun nodeLabel(node: ComflyNode): String {
    val name = node.title.ifBlank { node.classType }.ifBlank { "节点" }
    return "#${node.id} $name"
}

private fun roleLabel(role: ComflyRole): String = when (role) {
    ComflyRole.POSITIVE -> "正面提示词"
    ComflyRole.NEGATIVE -> "负面提示词（可选）"
    ComflyRole.SEED -> "种子与采样"
    ComflyRole.WIDTH -> "宽度"
    ComflyRole.HEIGHT -> "高度"
    ComflyRole.SAVE_IMAGE -> "输出图片"
}

// ---------- 试画 ----------

@Composable
private fun TestDrawSection(img: ImageGenConfig, state: TestDraw, setup: ImageGenSetupViewModel) {
    var prompt by rememberSaveable { mutableStateOf(TEST_PROMPT) }
    val comflyReady = img.provider != ImageGenProvider.COMFLY || runCatching {
        ComflyWorkflow.isComplete(ComflyWorkflow.nodes(img.comflyWorkflowJson), ComflyWorkflow.readMap(img.comflyNodeMapJson))
    }.getOrDefault(false)

    SectionCard("试画", "用当前设置画一张，确认能正常出图。会按正常请求计费，结果只在这里显示，离开页面后删除。") {
        MultilineField("提示词", prompt, maxLines = 3) { prompt = it }
        when (state) {
            TestDraw.Running -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text("正在出图…", modifier = Modifier.weight(1f))
                TextButton(onClick = setup::cancelDraw) { Text("取消") }
            }

            else -> FilledTonalButton(
                onClick = { setup.draw(img, prompt) },
                enabled = prompt.isNotBlank() && comflyReady,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("试画一张") }
        }
        if (!comflyReady) Hint("请先导入工作流并选好节点。")
        when (state) {
            is TestDraw.Done -> {
                state.images.forEach { AttachmentImage(it, maxSize = 320.dp) }
                if (state.note.isNotBlank()) Hint(state.note)
                OutlinedButton(onClick = setup::dismissResult) { Text("清除结果") }
            }

            is TestDraw.Failed -> ErrorText("试画未收到图片：${state.reason}")
            else -> Unit
        }
    }
}

// ---------- 模型 ----------

@Composable
private fun ModelField(label: String, value: String, fetch: ModelFetch, onChange: (String) -> Unit, onFetch: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
            PlainField(label, value, Modifier.weight(1f), onChange)
            if (fetch == ModelFetch.Loading) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                TextButton(onClick = onFetch) { Text("选择") }
            }
        }
        (fetch as? ModelFetch.Failed)?.let { ErrorText("未能获取模型列表：${it.reason}。可以直接填写模型名。") }
    }
}

@Composable
private fun ModelPickerDialog(models: List<String>, current: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val results = remember(models, query) { models.filter { it.contains(query.trim(), ignoreCase = true) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择模型") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("搜索") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (results.isEmpty()) Hint("没有匹配的模型")
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(results, key = { it }) { id ->
                        Text(
                            id,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (id == current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.fillMaxWidth().clickable { onPick(id) }.padding(vertical = 12.dp),
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

// ---------- 选项 ----------

private sealed interface CustomEntry {
    val hint: String
    fun valid(value: String): Boolean
}

private data object TextCustom : CustomEntry {
    override val hint = "填写服务端接受的取值"
    override fun valid(value: String) = value.isNotBlank()
}

private data object WxhCustom : CustomEntry {
    private val wxh = Regex("""^[1-9]\d*x[1-9]\d*$""")
    override val hint = "格式为 宽x高，例如 1024x1536"
    override fun valid(value: String) = wxh.matches(value.trim())
}

/** 固定选项下拉；[custom] 不为空时追加「自定义」，当前值不在选项里时自动进入自定义。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChoiceField(
    label: String,
    value: String,
    options: List<Pair<String, String>>,
    custom: CustomEntry? = null,
    placeholder: String = "请选择",
    isError: Boolean = false,
    onChoose: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val known = options.firstOrNull { it.first == value }
    var customMode by remember { mutableStateOf(custom != null && known == null && value.isNotBlank()) }
    val shown = when {
        customMode -> "自定义"
        known != null -> known.second
        else -> ""
    }
    Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
        ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
            OutlinedTextField(
                value = shown,
                onValueChange = {},
                readOnly = true,
                label = { Text(label) },
                placeholder = { Text(placeholder) },
                isError = isError,
                singleLine = true,
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            )
            ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { (v, text) ->
                    DropdownMenuItem(text = { Text(text) }, onClick = {
                        expanded = false
                        customMode = false
                        onChoose(v)
                    })
                }
                if (custom != null) {
                    DropdownMenuItem(text = { Text("自定义…") }, onClick = {
                        expanded = false
                        customMode = true
                    })
                }
            }
        }
        if (customMode && custom != null) {
            var text by remember { mutableStateOf(if (known == null) value else "") }
            val invalid = !custom.valid(text)
            OutlinedTextField(
                value = text,
                onValueChange = { s ->
                    text = s
                    if (custom.valid(s)) onChoose(s.trim())
                },
                label = { Text("自定义$label") },
                singleLine = true,
                isError = invalid,
                supportingText = { Text(custom.hint) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun Hint(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun ErrorText(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)

private fun sizeOptions(values: List<String>): List<Pair<String, String>> = values.map { it to sizeLabel(it) }

private fun sizeLabel(size: String): String {
    if (size == "auto") return "自动"
    val (w, h) = size.split('x').mapNotNull(String::toIntOrNull).takeIf { it.size == 2 } ?: return size
    val shape = when {
        w == h -> "方图"
        w > h -> "横图"
        else -> "竖图"
    }
    return "$w × $h $shape"
}

private fun qualityLabel(q: String) = when (q) {
    "auto" -> "自动"
    "low" -> "低"
    "medium" -> "中"
    "high" -> "高"
    "xhigh" -> "更高"
    "max" -> "最高"
    else -> q
}

private fun backgroundLabel(b: String) = when (b) {
    "auto" -> "自动"
    "opaque" -> "不透明"
    "transparent" -> "透明（PNG / WebP）"
    else -> b
}

private fun novelAiModelLabel(id: String) = when (id) {
    "nai-diffusion-5-full" -> "NAI V5 Full"
    "nai-diffusion-5-full-medium" -> "NAI V5 Full Medium"
    "nai-diffusion-5-curated" -> "NAI V5 Curated"
    "nai-diffusion-4-5-full" -> "NAI V4.5 Full"
    "nai-diffusion-4-5-curated" -> "NAI V4.5 Curated"
    "nai-diffusion-4-full" -> "NAI V4 Full"
    "nai-diffusion-3" -> "NAI V3"
    "nai-diffusion-furry-3" -> "Furry V3"
    else -> id
}

private fun samplerLabel(id: String) = when (id) {
    "k_euler_ancestral" -> "Euler Ancestral"
    "k_euler" -> "Euler"
    "k_dpmpp_2m" -> "DPM++ 2M"
    "k_dpmpp_2s_ancestral" -> "DPM++ 2S Ancestral"
    "k_dpmpp_sde" -> "DPM++ SDE"
    "ddim" -> "DDIM"
    else -> id
}

private fun schedulerLabel(id: String) = when (id) {
    "native" -> "Native"
    "karras" -> "Karras"
    "exponential" -> "Exponential"
    "polyexponential" -> "Polyexponential"
    else -> id
}

/**
 * 默认交给服务端，只有明确选择格式时才发送；
 * 动图仍由对话中明确要求 gif 时才生成，不作为默认值。
 */
@Composable
private fun FormatField(value: String, onChange: (String) -> Unit) {
    ChoiceField(
        "输出格式",
        value,
        listOf("" to "由服务决定") + ImageGenChoices.OPENAI_IMAGE_FORMATS.map { format ->
            format to when (format) {
                "png" -> "PNG（支持透明）"
                "jpeg" -> "JPEG（体积小，不支持透明）"
                "webp" -> "WebP（体积小，支持透明）"
                else -> format.uppercase()
            }
        },
    ) { v -> onChange(v) }
}