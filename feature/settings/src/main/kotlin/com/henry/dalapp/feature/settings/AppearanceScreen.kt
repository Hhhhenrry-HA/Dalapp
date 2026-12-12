package com.henry.dalapp.feature.settings

import com.henry.dalapp.ui.components.*import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.model.StaticPalette
import com.henry.dalapp.model.ThemeMode
import kotlin.math.roundToInt


// -----------------------------------------------------------------------------
// 4. 精简外观与交互设置页（好默认值替代开关墙）
// -----------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    onUpdate: ((AppSettings) -> AppSettings) -> Unit,
    onBack: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("外观与交互") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("外观", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)

                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(ThemeMode.entries) { mode ->
                                FilterChip(
                                    selected = settings.themeMode == mode,
                                    onClick = { onUpdate { it.copy(themeMode = mode) } },
                                    label = { Text(mode.labelZh) },
                                )
                            }
                        }

                        SettingSwitchRow(
                            title = "壁纸动态取色",
                            subtitle = "Android 12+ 自动跟随系统壁纸柔和配色",
                            checked = settings.dynamicColor,
                            onCheckedChange = { v -> onUpdate { it.copy(dynamicColor = v) } },
                        )

                        SettingSwitchRow(
                            title = "AMOLED 纯黑背景",
                            subtitle = "深色模式下采用纯黑底色",
                            checked = settings.amoledDark,
                            onCheckedChange = { v -> onUpdate { it.copy(amoledDark = v) } },
                        )

                        if (!settings.dynamicColor) {
                            Text("静态色板", style = MaterialTheme.typography.labelMedium)
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(StaticPalette.entries) { pal ->
                                    FilterChip(
                                        selected = settings.staticPalette == pal,
                                        onClick = { onUpdate { it.copy(staticPalette = pal) } },
                                        label = { Text(pal.labelZh) },
                                    )
                                }
                            }
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("文字缩放", modifier = Modifier.weight(1f))
                            Text("${(settings.fontScale * 100).roundToInt()}%", style = MaterialTheme.typography.labelLarge)
                        }
                        Slider(
                            value = settings.fontScale,
                            onValueChange = { v -> onUpdate { it.copy(fontScale = v) } },
                            valueRange = 0.85f..1.25f,
                        )
                    }
                }
            }

            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("对话交互", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        SettingSwitchRow(
                            title = "流式生成时自动跟随底部",
                            subtitle = "新内容输出时自动滚动可见",
                            checked = settings.autoScroll,
                            onCheckedChange = { v -> onUpdate { it.copy(autoScroll = v) } },
                        )
                        SettingSwitchRow(
                            title = "触感反馈",
                            subtitle = "关键操作提供轻触反馈",
                            checked = settings.hapticFeedback,
                            onCheckedChange = { v -> onUpdate { it.copy(hapticFeedback = v) } },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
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
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}
