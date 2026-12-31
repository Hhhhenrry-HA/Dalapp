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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.ui.components.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.CircularProgressIndicator
import com.henry.dalapp.R
import com.henry.dalapp.feature.chat.explanation
import com.henry.dalapp.storage.RequestFailure
import com.henry.dalapp.mobile.AndroidResident
import com.henry.dalapp.mobile.AssistantModels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
private data class Counts(val input: Long? = null, val output: Long? = null,
                          val cached: Long? = null, val reasoning: Long? = null)

@Serializable
private data class RequestLogEntry(
    val id: String, val service: String, val model: String, val outcome: String, val summary: Boolean,
    val createdAt: Long, val statusCode: Int?, val durationMs: Long?, val usage: Counts?,
    val error: String? = null, val rejection: String? = null, val memory: Boolean = false,
    val translation: Boolean = false,
)

@Serializable
private data class UsageOverview(
    val totalRequests: Int, val totalPromptTokens: Long?, val totalCompletionTokens: Long?,
    val cacheHitRatio: Float?, val logs: List<RequestLogEntry>,
)

@Composable
internal fun DiagnosticsPage(resident: AndroidResident, models: AssistantModels, back: () -> Unit) {
    var snapshot by remember { mutableStateOf<UsageOverview?>(null) }
    var names by remember { mutableStateOf(emptyMap<String,String>()) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun refresh(clear: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                failed = false
                if (clear) resident.change { command("clear_diagnostics") }
                snapshot = resident.read { Json.decodeFromJsonElement<UsageOverview>(command("diagnostics")) }
                names = models.directory(null).first.associate { it.id to it.name }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failed = true }
            finally { busy = false }
        }
    }
    LaunchedEffect(resident) { refresh(false) }
    val view = snapshot
    if (view != null && !failed) DiagnosticsScreen(view, view.logs, names, { refresh(true) }, back)
    else SubPageScaffold(stringResource(R.string.usage_title), back) { padding ->
        Column(Modifier.padding(padding).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (failed) TextButton({ refresh(false) }) { Text(stringResource(R.string.usage_retry)) }
            else CircularProgressIndicator()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiagnosticsScreen(
    usage: UsageOverview,
    logs: List<RequestLogEntry>,
    names: Map<String, String>,
    onClearLogs: () -> Unit,
    onBack: () -> Unit,
) {
    var selectedLog by remember { mutableStateOf<RequestLogEntry?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }

    SubPageScaffold(
        title = stringResource(R.string.usage_title),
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
                            StatCell("输入 Tok", usage.totalPromptTokens?.toString() ?: "—")
                            StatCell("输出 Tok", usage.totalCompletionTokens?.toString() ?: "—")
                            StatCell("缓存命中", usage.cacheHitRatio?.let { "${(it * 100f).roundToInt()}%" } ?: "—")
                        }
                        if (usage.cacheHitRatio != null) LinearProgressIndicator(
                            progress = { usage.cacheHitRatio },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            item {
                Text(stringResource(R.string.usage_log_scope), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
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
                    val service = names[log.service] ?: stringResource(R.string.usage_removed_service)
                    val label = when {
                        log.memory -> stringResource(R.string.usage_memory, log.model)
                        log.translation -> stringResource(R.string.usage_translation, log.model)
                        log.summary -> stringResource(R.string.usage_summary, log.model)
                        else -> log.model
                    }
                    Surface(
                        onClick = { selectedLog = log },
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                                Text(
                                    text = "${service} · ${label}",
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = statusLine(log),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (log.outcome !in setOf("sent", "confirmed")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                )
                            }
                            Text(
                                text = fmt.format(Date(log.createdAt)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (log.outcome != "confirmed") {
                                Text(resultLabel(log.outcome), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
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

                        Text(statusLine(log), style = MaterialTheme.typography.bodySmall)
                        if (log.error != null || log.rejection != null || log.outcome in setOf("failed", "unknown")) {
                            SelectionContainer {
                                Text(RequestFailure(log.model, log.summary, log.statusCode, log.error, log.rejection).explanation(),
                                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        if (log.rejection == null) Text(resultLabel(log.outcome), style = MaterialTheme.typography.bodySmall)
                        log.usage?.let { u ->
                            Text(
                                "Tokens: in=${u.input ?: "—"}, out=${u.output ?: "—"}, cached=${u.cached ?: "—"}, reasoning=${u.reasoning ?: "—"}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }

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

@Composable
private fun resultLabel(outcome: String) = stringResource(when (outcome) {
    "confirmed" -> R.string.usage_confirmed
    "unknown" -> R.string.usage_unknown
    "reconciled" -> R.string.usage_reconciled
    "sent" -> R.string.usage_pending
    "superseded" -> R.string.usage_superseded
    else -> R.string.usage_failed
})

@Composable
private fun statusLine(log: RequestLogEntry) = stringResource(
    R.string.usage_status, log.statusCode?.toString() ?: "—",
    log.durationMs?.let { stringResource(R.string.usage_duration, it) } ?: "—",
)
