package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Extension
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.henry.dalapp.feature.shell.ShellUiState
import com.henry.dalapp.ui.components.dalappPageWidth
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.navigation.Route

private data class SettingsEntry(
    val icon: ImageVector,
    val title: String,
    val destination: Route,
    val summary: String? = null,
)

private data class SettingsSection(val title: String, val entries: List<SettingsEntry>)

/** 设置总入口：侧边栏只留对话，其余功能都从这里进。 */
@Composable
fun SettingsHubScreen(
    state: ShellUiState,
    onNavigate: (Route) -> Unit,
    onBack: () -> Unit,
) {
    val enabledSkills = state.skills.count { it.enabled }
    val enabledMcp = state.mcpServers.count { it.enabled }
    val sections = listOf(
        SettingsSection(
            "模型与服务",
            listOf(
                SettingsEntry(Icons.Rounded.Tune, "模型预设", Route.Presets, state.activePreset?.name),
                SettingsEntry(Icons.Rounded.Public, "联网搜索与生图", Route.Capabilities),
                SettingsEntry(Icons.Rounded.Mic, "语音输入与朗读", Route.Speech),
                SettingsEntry(Icons.Rounded.Notifications, "任务通知", Route.TaskAlerts),
                SettingsEntry(Icons.Rounded.Extension, "MCP 工具", Route.Mcp, countSummary(enabledMcp)),
            ),
        ),
        SettingsSection(
            "智能体",
            listOf(
                SettingsEntry(Icons.Rounded.Memory, "记忆与人设", Route.MemoryPersona, state.settings.assistantName),
                SettingsEntry(Icons.Rounded.AutoAwesome, "技能", Route.Skills, countSummary(enabledSkills)),
                // 文件与终端从执行环境页进入，属于当前环境的工具，不在这里并列
                SettingsEntry(Icons.Rounded.Dns, "执行环境", Route.Environments, state.workspaceStatus.name),
            ),
        ),
        SettingsSection(
            "通用",
            listOf(
                SettingsEntry(Icons.Rounded.Palette, "外观与交互", Route.Appearance, state.settings.themeMode.labelZh),
                SettingsEntry(Icons.Rounded.Backup, "备份与恢复", Route.Backup),
                SettingsEntry(Icons.Rounded.Analytics, "用量与请求日志", Route.Diagnostics),
            ),
        ),
    )

    SubPageScaffold("设置", onBack) { padding ->
        LazyColumn(
            modifier = Modifier
                .dalappPageWidth()
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = DalappSpacing.Page, end = DalappSpacing.Page, bottom = DalappSpacing.Section),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Section),
        ) {
            sections.forEach { section ->
                item(key = section.title) {
                    SettingsGroup(section, onNavigate)
                }
            }
        }
    }
}

private fun countSummary(count: Int): String? = if (count > 0) "$count 个已启用" else null

/** 分段卡片组：组内各行独立成块、首尾大圆角、中间小圆角，行间留缝不画分隔线。 */
@Composable
private fun SettingsGroup(section: SettingsSection, onNavigate: (Route) -> Unit) {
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
                    modifier = Modifier.padding(DalappSpacing.Page),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
                ) {
                    Icon(
                        entry.icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                        Text(entry.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        entry.summary?.takeIf { it.isNotBlank() }?.let { summary ->
                            Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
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
