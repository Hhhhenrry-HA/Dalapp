package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Analytics
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.ui.ChatUiState
import com.henry.dalapp.ui.DalappDestination

private data class SettingsEntry(
    val icon: ImageVector,
    val title: String,
    val destination: DalappDestination,
    val summary: String? = null,
)

private data class SettingsSection(val title: String, val entries: List<SettingsEntry>)

/** 设置总入口：侧边栏只留对话，其余功能都从这里进。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsHubScreen(
    state: ChatUiState,
    onNavigate: (DalappDestination) -> Unit,
    onBack: () -> Unit,
) {
    val enabledSkills = state.skills.count { it.enabled }
    val enabledMcp = state.mcpServers.count { it.enabled }
    val sections = listOf(
        SettingsSection(
            "模型与服务",
            listOf(
                SettingsEntry(Icons.Rounded.Tune, "模型预设", DalappDestination.PRESETS, state.activePreset?.name),
                SettingsEntry(Icons.Rounded.Public, "联网搜索与生图", DalappDestination.CAPABILITIES),
                SettingsEntry(Icons.Rounded.Extension, "MCP 工具", DalappDestination.MCP, countSummary(enabledMcp)),
            ),
        ),
        SettingsSection(
            "智能体",
            listOf(
                SettingsEntry(Icons.Rounded.Memory, "记忆与人设", DalappDestination.MEMORY_PERSONA, state.settings.assistantName),
                SettingsEntry(Icons.Rounded.AutoAwesome, "技能", DalappDestination.SKILLS, countSummary(enabledSkills)),
            ),
        ),
        SettingsSection(
            "工作区",
            listOf(
                SettingsEntry(Icons.Rounded.Dns, "执行环境", DalappDestination.ENVIRONMENTS, state.workspaceStatus.name),
                SettingsEntry(Icons.Rounded.FolderOpen, "文件", DalappDestination.WORKSPACE),
                SettingsEntry(Icons.Rounded.Terminal, "终端", DalappDestination.TERMINAL),
            ),
        ),
        SettingsSection(
            "通用",
            listOf(
                SettingsEntry(Icons.Rounded.Palette, "外观与交互", DalappDestination.APPEARANCE, state.settings.themeMode.labelZh),
                SettingsEntry(Icons.Rounded.Backup, "备份与恢复", DalappDestination.BACKUP),
                SettingsEntry(Icons.Rounded.Analytics, "用量与请求日志", DalappDestination.DIAGNOSTICS),
            ),
        ),
    )

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text("设置") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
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
private fun SettingsGroup(section: SettingsSection, onNavigate: (DalappDestination) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = section.title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 12.dp, bottom = 6.dp),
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
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Icon(
                        entry.icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                    Text(
                        text = entry.title,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = entry.summary.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(1f),
                    )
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
