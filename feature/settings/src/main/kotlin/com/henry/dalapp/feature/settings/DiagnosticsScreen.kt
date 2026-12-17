package com.henry.dalapp.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.RequestLogEntry
import com.henry.dalapp.storage.UsageOverview
import com.henry.dalapp.ui.components.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt


// -----------------------------------------------------------------------------
// 2. 诊断与用量统计页（脱敏请求日志 + 缓存命中率）
// -----------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiagnosticsScreen(
    usage: UsageOverview,
    logs: List<RequestLogEntry>,
    onClearLogs: () -> Unit,
    onBack: () -> Unit,
) {
    var selectedLog by remember { mutableStateOf<RequestLogEntry?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }

    SubPageScaffold(
        title = "用量与请求日志",
        onBack = onBack,
        actions = {
            if (logs.isNotEmpty()) {
                DalappIconButton(Icons.Rounded.DeleteSweep, "清空日志", { confirmClear = true })
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .dalappPageWidth()
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("用量总览（最近 200 次请求）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                            StatCell("请求数", usage.totalRequests.toString())
                            StatCell("输入 Tok", usage.totalPromptTokens.toString())
                            StatCell("输出 Tok", usage.totalCompletionTokens.toString())
                            StatCell("缓存命中", "${(usage.cacheHitRatio * 100f).roundToInt()}%")
                        }
                        LinearProgressIndicator(
                            progress = { usage.cacheHitRatio },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            item {
                Text("脱敏请求日志（所有密钥均已自动隐藏）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            }

            if (logs.isEmpty()) {
                item {
                    Text(
                        "暂无请求记录。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(logs, key = { it.id }) { log ->
                    Surface(
                        onClick = { selectedLog = log },
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                                Text(
                                    text = "${log.provider.label} · ${log.model}",
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "HTTP ${log.statusCode ?: "-"} · ${log.durationMs}ms",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (log.errorMessage != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                )
                            }
                            Text(
                                text = "${fmt.format(Date(log.createdAt))} · ${log.url}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            log.errorMessage?.let { err ->
                                Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 2)
                            }
                        }
                    }
                }
            }
        }
    }

    selectedLog?.let { log ->
        AlertDialog(
            onDismissRequest = { selectedLog = null },
            title = { Text("请求详情") },
            text = {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        Text(log.model, style = MaterialTheme.typography.titleMedium)
                        Text("URL: ${log.url}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        Text("状态: HTTP ${log.statusCode ?: "-"} | 耗时: ${log.durationMs} ms", style = MaterialTheme.typography.bodySmall)
                        log.usage?.let { u ->
                            Text(
                                "Tokens: in=${u.promptTokens}, out=${u.completionTokens}, cached=${u.cachedPromptTokens}, reasoning=${u.reasoningTokens}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        Text("脱敏请求体预览：", style = MaterialTheme.typography.labelMedium)
                        Text(log.requestBodyPreview.take(1500), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        Text("响应预览：", style = MaterialTheme.typography.labelMedium)
                        Text(log.responsePreview.take(1500), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { selectedLog = null }) { Text("关闭") }
            },
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空请求日志？") },
            text = { Text("将删除全部 ${logs.size} 条请求日志，无法恢复。") },
            confirmButton = {
                TextButton(onClick = { confirmClear = false; onClearLogs() }) {
                    Text("清空", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun StatCell(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
