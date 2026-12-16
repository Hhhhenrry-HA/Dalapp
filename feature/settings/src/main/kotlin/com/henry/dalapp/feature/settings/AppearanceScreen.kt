package com.henry.dalapp.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.henry.dalapp.model.StaticPalette
import com.henry.dalapp.model.ThemeMode
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.ui.components.*
import kotlin.math.roundToInt


// -----------------------------------------------------------------------------
// 4. 精简外观与交互设置页（好默认值替代开关墙）
// -----------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    onUpdate: ((AppSettings) -> AppSettings) -> Unit,
    onBack: () -> Unit,
) {
    SubPageScaffold("外观与交互", onBack) { padding ->
        LazyColumn(
            modifier = Modifier
                .dalappPageWidth()
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            item {
                SectionCard("外观") {

                    FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                        ThemeMode.entries.forEach { mode ->
                            FilterChip(
                                selected = settings.themeMode == mode,
                                onClick = { onUpdate { it.copy(themeMode = mode) } },
                                label = { Text(mode.labelZh) },
                            )
                        }
                    }

                    DalappSwitchRow(
                        title = "壁纸动态取色",
                        subtitle = "Android 12+ 自动跟随系统壁纸柔和配色",
                        checked = settings.dynamicColor,
                        onCheckedChange = { v -> onUpdate { it.copy(dynamicColor = v) } },
                    )

                    DalappSwitchRow(
                        title = "AMOLED 纯黑背景",
                        subtitle = "深色模式下采用纯黑底色",
                        checked = settings.amoledDark,
                        onCheckedChange = { v -> onUpdate { it.copy(amoledDark = v) } },
                    )

                    if (!settings.dynamicColor) {
                        Text("静态色板", style = MaterialTheme.typography.labelMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                            StaticPalette.entries.forEach { pal ->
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

            item {
                SectionCard("对话交互") {
                    DalappSwitchRow(
                        title = "流式生成时自动跟随底部",
                        subtitle = "新内容输出时自动滚动可见",
                        checked = settings.autoScroll,
                        onCheckedChange = { v -> onUpdate { it.copy(autoScroll = v) } },
                    )
                    DalappSwitchRow(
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
