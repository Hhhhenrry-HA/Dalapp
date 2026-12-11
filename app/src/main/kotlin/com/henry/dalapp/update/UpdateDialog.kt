package com.henry.dalapp.update

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.henry.dalapp.BuildConfig
import com.henry.dalapp.ui.markdown.MarkdownText
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val UPDATE_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.CHINA)

/**
 * 侧边栏底部栏：左侧显示当前版本并支持轻点手动检查更新；
 * 右侧在发现新版本时浮现更新微胶囊，点击弹窗查看更新说明并一键下载安装。
 */
@Composable
fun DrawerUpdateFooter(
    checkState: UpdateCheckState,
    installState: UpdateInstallState,
    onCheckUpdate: () -> Unit,
    onStartUpdate: (UpdateDownload) -> Unit,
    onInstallReady: (File) -> Unit,
    onCancelDownload: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val updateInfo = (checkState as? UpdateCheckState.Available)?.info
    var showDialog by remember { mutableStateOf(false) }

    val statusText = when (checkState) {
        UpdateCheckState.Idle -> "v${BuildConfig.VERSION_NAME} · 检查更新"
        UpdateCheckState.Checking -> "正在检查更新…"
        is UpdateCheckState.UpToDate -> "v${checkState.currentVersion} · 已是最新"
        is UpdateCheckState.Available -> "v${BuildConfig.VERSION_NAME} → v${checkState.info.version}"
        is UpdateCheckState.Failed -> "v${BuildConfig.VERSION_NAME} · ${checkState.message}"
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = statusText,
            style = MaterialTheme.typography.labelSmall,
            color = if (checkState is UpdateCheckState.Failed) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(enabled = checkState !is UpdateCheckState.Checking) {
                    if (updateInfo != null) showDialog = true else onCheckUpdate()
                }
                .padding(horizontal = 6.dp, vertical = 6.dp),
        )

        AnimatedVisibility(
            visible = updateInfo != null,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            val info = updateInfo ?: return@AnimatedVisibility
            val label = when (val st = installState) {
                is UpdateInstallState.Downloading -> st.progress?.let { "${(it * 100).toInt()}%" } ?: "下载中"
                is UpdateInstallState.ReadyToInstall -> "安装"
                is UpdateInstallState.Failed -> "重试"
                UpdateInstallState.Idle -> "更新"
            }
            Surface(
                onClick = {
                    val ready = installState as? UpdateInstallState.ReadyToInstall
                    if (ready != null) {
                        onInstallReady(ready.file)
                    } else {
                        showDialog = true
                    }
                },
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (installState is UpdateInstallState.Downloading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 1.8.dp,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                    )
                }
            }

            if (showDialog) {
                UpdateConfirmDialog(
                    info = info,
                    installState = installState,
                    onStartUpdate = onStartUpdate,
                    onInstallReady = onInstallReady,
                    onCancelDownload = onCancelDownload,
                    onDismiss = { showDialog = false },
                )
            }
        }
    }
    // 保留 context 引用，确保调起系统安装器时使用最新 Activity Context
    @Suppress("UNUSED_EXPRESSION")
    context
}

@Composable
private fun UpdateConfirmDialog(
    info: UpdateInfo,
    installState: UpdateInstallState,
    onStartUpdate: (UpdateDownload) -> Unit,
    onInstallReady: (File) -> Unit,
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
                                text = "正在下载 ${installState.fileName} ($pctText)",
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
                            text = "安装包已就绪，点击下方按钮即可覆盖升级。",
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

                if (info.downloads.size > 1 && installState !is UpdateInstallState.Downloading) {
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
                    Button(onClick = { onInstallReady(installState.file) }) { Text("立即安装") }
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
