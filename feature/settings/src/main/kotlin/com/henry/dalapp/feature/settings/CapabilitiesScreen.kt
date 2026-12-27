package com.henry.dalapp.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.input.KeyboardType
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.agent.WebSearchProvider
import com.henry.dalapp.agent.WebSearchProviderProfile
import com.henry.dalapp.ui.components.*
import kotlin.math.roundToInt

@Composable
internal fun ProviderReadError(retry: () -> Unit) {
    SectionCard("暂时无法读取渠道设置", "原有密钥和参数未被覆盖。请重新读取后再编辑。") {
        FilledTonalButton(onClick = retry) { Text("重新读取") }
    }
}

@Composable
fun WebSearchSettingsScreen(
    web: WebSearchConfig,
    onUpdate: ((WebSearchConfig) -> WebSearchConfig) -> Unit,
    onBack: () -> Unit,
    retryRead: (() -> Unit)? = null,
) {
    fun editProfile(change: (WebSearchProviderProfile) -> WebSearchProviderProfile) =
        onUpdate { it.updateProfile(web.provider, change) }

    SubPageScaffold("联网搜索", onBack) { padding ->
        LazyColumn(Modifier.dalappPageWidth().fillMaxSize().padding(padding), contentPadding = PaddingValues(DalappSpacing.Page)) {
            item {
                if (retryRead != null) {
                    ProviderReadError(retryRead)
                    return@item
                }
                SectionCard("搜索服务", "搜索词会发送给所选服务。各渠道密钥与参数独立保存，直接读取网页无需配置。") {
                    Text(androidx.compose.ui.res.stringResource(R.string.settings_channel_sync), style = MaterialTheme.typography.bodySmall)
                    ProviderChoices(WebSearchProvider.entries, web.provider, { it.labelZh }) { target ->
                        onUpdate { it.selectProvider(target) }
                    }
                    if (web.provider != WebSearchProvider.NONE) {
                        key(web.provider) {
                            SecretField("API Key", web.apiKey) { v -> editProfile { it.copy(apiKey = v) } }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("每次返回结果数", modifier = Modifier.weight(1f))
                                Text("${web.maxResults}", style = MaterialTheme.typography.labelLarge)
                            }
                            Slider(
                                value = web.maxResults.toFloat(),
                                onValueChange = { v -> editProfile { it.copy(maxResults = v.roundToInt()) } },
                                valueRange = 1f..10f,
                                steps = 8,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 数值输入：本地保存文本，允许空串、"1." 等中间状态；能解析且在范围内才回写。 */
@Composable
internal fun <T : Any> NumberField(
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
internal fun <T : Any> ProviderChoices(
    providers: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
        providers.forEach { provider ->
            FilterChip(
                selected = selected == provider,
                onClick = { if (selected != provider) onSelect(provider) },
                label = { Text(label(provider)) },
            )
        }
    }
}
