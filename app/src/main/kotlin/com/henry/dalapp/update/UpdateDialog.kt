package com.henry.dalapp.update

import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.unit.dp
import com.henry.dalapp.BuildConfig
import com.henry.dalapp.ui.markdown.MarkdownText
import android.net.Uri
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val UPDATE_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.CHINA)

/** Notify without opening a modal over a conversation or starting a download. */
@Composable
internal fun ForegroundUpdates(checker: UpdateChecker, modifier: Modifier = Modifier) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    val host = remember { SnackbarHostState() }
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    val prefs = remember(context) { context.getSharedPreferences("update_notices", android.content.Context.MODE_PRIVATE) }
    var notified by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(checker, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            launch { checker.checkWhileForeground() }
            launch { checker.observeDownload() }
            launch {
                checker.installState.collectLatest { state ->
                    if (state !is UpdateInstallState.ReadyToInstall || notified == state.uri.toString()) return@collectLatest
                    val choice = host.showSnackbar("更新已下载", actionLabel = "安装", withDismissAction = true,
                        duration = SnackbarDuration.Long)
                    notified = state.uri.toString()
                    if (choice == SnackbarResult.ActionPerformed) {
                        if (!context.packageManager.canRequestPackageInstalls()) {
                            opened = (checker.checkState.value as? UpdateCheckState.Available)?.info?.version
                        }
                        checker.installApk(context, state.uri)
                    }
                }
            }
            checker.announcement.collectLatest { version ->
                if (version == null || prefs.getString("shown", null) == version) return@collectLatest
                val choice = host.showSnackbar(
                    message = "发现新版本 v$version", actionLabel = "查看", withDismissAction = true,
                    duration = SnackbarDuration.Long,
                )
                prefs.edit().putString("shown", version).apply()
                if (choice == SnackbarResult.ActionPerformed) opened = version
            }
        }
    }
    SnackbarHost(host, modifier.statusBarsPadding())
    val state by checker.checkState.collectAsStateWithLifecycle()
    val info = (state as? UpdateCheckState.Available)?.info
    if (info != null && info.version == opened) {
        val install by checker.installState.collectAsStateWithLifecycle()
        UpdateConfirmDialog(info, install, checker::startInAppUpdate,
            { checker.installApk(context, it) }, checker::cancelDownload) { opened = null }
    }
}

/** 设置页底部保留版本与手动检查，下载和安装进度由外壳持有。 */
@Composable
fun SettingsUpdateFooter(
    checkState: UpdateCheckState,
    installState: UpdateInstallState,
    onCheckUpdate: () -> Unit,
    onStartUpdate: (UpdateDownload) -> Unit,
    onInstallReady: (Uri) -> Unit,
    onCancelDownload: () -> Unit,
    compact: Boolean = false,
) {
    val info = (checkState as? UpdateCheckState.Available)?.info
    var showDialog by rememberSaveable { mutableStateOf(false) }
    val status = when (checkState) {
        UpdateCheckState.Idle -> "检查更新"
        UpdateCheckState.Checking -> "正在检查更新…"
        is UpdateCheckState.UpToDate -> "已是最新版本"
        is UpdateCheckState.Failed -> "检查失败，点此重试"
        is UpdateCheckState.Available -> when (installState) {
            is UpdateInstallState.Downloading -> if (installState.waiting) "等待下载" else
                installState.progress?.let { "下载中 ${(it * 100).toInt()}%" } ?: "下载中"
            is UpdateInstallState.ReadyToInstall -> "安装更新"
            is UpdateInstallState.Failed -> "下载失败，点此重试"
            UpdateInstallState.Idle -> "查看新版本 v${checkState.info.version}"
        }
    }
    if (compact) {
        TextButton(
            onClick = {
                showDialog = true
                if (info == null) onCheckUpdate()
            },
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Icon(Icons.Rounded.Refresh, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurface)
            BadgedBox(badge = { if (info != null) Badge() }) {
                Text(if (installState is UpdateInstallState.Idle) "更新" else status, Modifier.padding(start = 8.dp, end = 4.dp), color = MaterialTheme.colorScheme.onSurface)
            }
        }
        if (showDialog && info == null) {
            AlertDialog(
                onDismissRequest = { showDialog = false },
                title = { Text("Dalapp v${BuildConfig.VERSION_NAME}") },
                text = { Text(when (checkState) {
                    is UpdateCheckState.Failed -> checkState.message
                    is UpdateCheckState.UpToDate -> "已是最新版本"
                    else -> "正在检查更新…"
                }) },
                confirmButton = {
                    TextButton(onClick = { showDialog = false }) { Text("关闭") }
                },
                dismissButton = {
                    if (checkState is UpdateCheckState.Failed) {
                        TextButton(onClick = onCheckUpdate) { Text("重试") }
                    }
                },
            )
        }
    } else TextButton(
        onClick = { if (info != null) showDialog = true else onCheckUpdate() },
        enabled = checkState !is UpdateCheckState.Checking,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(status)
            Text("Dalapp v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (checkState is UpdateCheckState.Failed) {
                Text(checkState.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (info != null && showDialog) {
        UpdateConfirmDialog(info, installState, onStartUpdate, onInstallReady, onCancelDownload) { showDialog = false }
    }
}

@Composable
private fun UpdateConfirmDialog(
    info: UpdateInfo,
    installState: UpdateInstallState,
    onStartUpdate: (UpdateDownload) -> Unit,
    onInstallReady: (Uri) -> Unit,
    onCancelDownload: () -> Unit,
    onDismiss: () -> Unit,
) {
    val preferred = remember(info.downloads) { selectBestUpdateDownload(info.downloads) }
    var showAllPackages by remember { mutableStateOf(false) }
    val publishedText = remember(info.publishedAt) {
        runCatching {
            Instant.parse(info.publishedAt)
                .atZone(ZoneId.systemDefault())
                .format(UPDATE_TIME_FMT)
        }.getOrNull()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "发现新版本 v${info.version}",
                    style = MaterialTheme.typography.titleLarge,
                )
                if (publishedText != null) {
                    Text(
                        text = publishedText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (info.changelog.isNotBlank()) {
                    MarkdownText(
                        markdown = info.changelog,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState()),
                    )
                }

                when (installState) {
                    is UpdateInstallState.Downloading -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            val pctText = installState.progress?.let { "${(it * 100).toInt()}%" } ?: "…"
                            Text(
                                text = if (installState.waiting) "系统已暂停下载，等待自动恢复（$pctText）" else "正在下载 ${installState.fileName} ($pctText)",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            if (installState.progress != null) {
                                LinearProgressIndicator(
                                    progress = { installState.progress },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }

                    is UpdateInstallState.ReadyToInstall -> {
                        Text(
                            text = "${installState.fileName} 已下载，点击下方按钮安装。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }

                    is UpdateInstallState.Failed -> {
                        Text(
                            text = installState.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    UpdateInstallState.Idle -> {
                        if (preferred != null) {
                            Text(
                                text = "自动匹配本机包：${preferred.name}（${preferred.size}）",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (installState is UpdateInstallState.ReadyToInstall) {
                    TextButton(onClick = onCancelDownload) { Text("移除安装包") }
                } else if (info.downloads.size > 1 && installState !is UpdateInstallState.Downloading) {
                    TextButton(onClick = { showAllPackages = !showAllPackages }) {
                        Text(if (showAllPackages) "收起其它安装包" else "选择其它安装包（${info.downloads.size}）")
                    }
                    if (showAllPackages) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            info.downloads.forEach { item ->
                                Surface(
                                    onClick = { onStartUpdate(item) },
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = item.name,
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            text = item.size,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            when (installState) {
                is UpdateInstallState.Downloading -> {
                    TextButton(onClick = onCancelDownload) { Text("取消下载") }
                }

                is UpdateInstallState.ReadyToInstall -> {
                    Button(onClick = { onInstallReady(installState.uri) }) { Text("立即安装") }
                }

                else -> {
                    Button(
                        onClick = { preferred?.let(onStartUpdate) },
                        enabled = preferred != null,
                    ) {
                        Text(if (installState is UpdateInstallState.Failed) "重新下载" else "立即更新")
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(if (installState is UpdateInstallState.Downloading) "后台下载" else "稍后")
            }
        },
    )
}
