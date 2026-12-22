package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Analytics
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FactCheck
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.WebSearchProvider
import com.henry.dalapp.feature.chat.browser.BROWSER_SETTINGS_TITLE
import com.henry.dalapp.feature.shell.ShellUiState
import com.henry.dalapp.ui.components.dalappPageWidth
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.navigation.Route

internal data class SettingsEntry(
    val icon: ImageVector,
    val title: String,
    val destination: Route,
    val summary: (ShellUiState) -> String? = { null },
)

internal data class SettingsSection(val title: String, val entries: List<SettingsEntry>)

/** 每个设置页只有一个归属。对话中的快捷入口复用相同路由，返回时回到来处。 */
internal val settingsSections = listOf(
    SettingsSection("本机助手", listOf(
        SettingsEntry(Icons.Rounded.Tune, "模型服务", Route.Presets) { it.activePreset?.name },
        SettingsEntry(Icons.Rounded.Memory, "记忆与人设", Route.MemoryPersona) { state ->
            state.currentConversation?.takeIf { it.isAssistant }?.title ?: "请先选择助手"
        },
    )),
    SettingsSection("多媒体", listOf(
        SettingsEntry(Icons.Rounded.Image, "图片生成", Route.ImageGeneration) { state ->
            state.settings.imageGen.provider.takeUnless { it == ImageGenProvider.NONE }?.labelZh
        },
        SettingsEntry(Icons.Rounded.Mic, "语音输入与朗读", Route.Speech),
    )),
    SettingsSection("工具与扩展", listOf(
        SettingsEntry(Icons.Rounded.FactCheck, "答复交付", Route.DeliverResponse) { state ->
            if (state.settings.deliverResponse.enabled) "已开启" else null
        },
        SettingsEntry(Icons.Rounded.Public, "联网搜索", Route.WebSearch) { state ->
            state.settings.webSearch.provider.takeUnless { it == WebSearchProvider.NONE }?.labelZh
        },
        SettingsEntry(Icons.Rounded.Public, BROWSER_SETTINGS_TITLE, Route.BrowserSettings),
        SettingsEntry(Icons.Rounded.AutoAwesome, "技能", Route.Skills) { state ->
            countSummary(state.skills.count { it.enabled })
        },
        SettingsEntry(Icons.Rounded.Extension, "MCP 工具", Route.Mcp) { state ->
            countSummary(state.mcpServers.count { it.enabled })
        },
    )),
    SettingsSection("本机数据", listOf(
        SettingsEntry(Icons.Rounded.Analytics, "用量与请求日志", Route.Diagnostics),
        SettingsEntry(Icons.Rounded.Backup, "备份与恢复", Route.Backup),
    )),
    SettingsSection("应用", listOf(
        SettingsEntry(Icons.Rounded.Palette, "外观与交互", Route.Appearance) { it.settings.themeMode.labelZh },
        SettingsEntry(Icons.Rounded.Notifications, "任务通知", Route.TaskAlerts),
        SettingsEntry(Icons.Rounded.Extension, "系统集成", Route.SystemIntegration),
    )),
)

@Composable
fun SettingsHubScreen(
    state: ShellUiState,
    onNavigate: (Route) -> Unit,
    onBack: () -> Unit,
    updates: @Composable () -> Unit,
) {
    SubPageScaffold("设置", onBack) { padding ->
        LazyColumn(
            modifier = Modifier
                .dalappPageWidth()
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = DalappSpacing.Page, end = DalappSpacing.Page, bottom = DalappSpacing.Section),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            settingsSections.forEach { section ->
                item(key = section.title) {
                    SettingsGroup(section, state, onNavigate)
                }
            }
            item(key = "updates") { updates() }
        }
    }
}

private fun countSummary(count: Int): String? = if (count > 0) "$count 个已启用" else null

/** 分段卡片组：组内各行独立成块、首尾大圆角、中间小圆角，行间留缝不画分隔线。 */
@Composable
private fun SettingsGroup(section: SettingsSection, state: ShellUiState, onNavigate: (Route) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = section.title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = DalappSpacing.Page, bottom = DalappSpacing.Small).semantics { heading() },
        )
        val last = section.entries.lastIndex
        section.entries.forEachIndexed { index, entry ->
            val outer = 20.dp
            val inner = 6.dp
            Surface(
                onClick = { onNavigate(entry.destination) },
                shape = RoundedCornerShape(
                    topStart = if (index == 0) outer else inner,
                    topEnd = if (index == 0) outer else inner,
                    bottomStart = if (index == last) outer else inner,
                    bottomEnd = if (index == last) outer else inner,
                ),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
                ) {
                    Icon(
                        entry.icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                    val summary = entry.summary(state)?.takeIf { it.isNotBlank() }
                    if (summary != null && LocalDensity.current.fontScale > 1.3f) {
                        Column(Modifier.weight(1f)) {
                            SettingsTitle(entry.title)
                            SettingsSummary(summary)
                        }
                    } else if (summary != null) {
                        SettingsTitle(entry.title)
                        SettingsSummary(summary, Modifier.weight(1f), TextAlign.End)
                    } else {
                        SettingsTitle(entry.title, Modifier.weight(1f))
                    }
                    Icon(
                        Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsTitle(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
}

@Composable
private fun SettingsSummary(summary: String, modifier: Modifier = Modifier, alignment: TextAlign = TextAlign.Start) {
    Text(summary, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = alignment)
}
