package com.henry.dalapp.feature.settings

import com.henry.dalapp.ui.components.*import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt


// -----------------------------------------------------------------------------
// 2. 诊断与用量统计页（脱敏请求日志 + 缓存命中率）
// -----------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(
    usage: UsageOverview,
    logs: List<RequestLogEntry>,
    onClearLogs: () -> Unit,
    onBack: () -> Unit,
) {
    var selectedLog by remember { mutableStateOf<RequestLogEntry?>(null) }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("诊断与用量") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (logs.isNotEmpty()) {
                        TextButton(onClick = onClearLogs) { Text("清空日志") }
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
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("用量总览（最近 200 次请求）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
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
                        "尚无请求记录。发送消息后会在这里记录每次接口状态、耗时、Token 与脱敏快照。",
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
                            Row(verticalAlignment = Alignment.CenterVertically) {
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
            title = { Text("${log.model} 请求详情") },
            text = {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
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
}

@Composable
private fun StatCell(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

