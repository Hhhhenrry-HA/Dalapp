package com.henry.dalapp.feature.environment

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.SshRemoteWorkspace.RemoteEntry
import kotlinx.coroutines.CancellationException

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SshWorkspaceScreen(
    status: EnvironmentStatus,
    listEntries: suspend (EnvironmentStatus, String) -> List<RemoteEntry>,
    dir: String,
    changeDir: (String) -> Unit,
    onBack: () -> Unit,
    openMemory: () -> Unit,
) {
    var refresh by remember { mutableIntStateOf(0) }
    val up = { if (dir.isEmpty()) onBack() else changeDir(dir.substringBeforeLast('/', "")) }
    BackHandler(enabled = dir.isNotEmpty(), onBack = up)
    Scaffold(topBar = {
        TopAppBar(
            title = { Text(status.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = { IconButton(onClick = up) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回") } },
            actions = { IconButton(onClick = { refresh++ }) { Icon(Icons.Rounded.Refresh, "刷新") } },
        )
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilterChip(selected = true, onClick = { refresh++ }, label = { Text(WorkspaceTab.FILES.label) })
                FilterChip(selected = false, onClick = openMemory, label = { Text(WorkspaceTab.MEMORIES.label) })
            }
            Text("SSH · 只读浏览", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.labelMedium)
            Text(listOf(status.rootPath.trimEnd('/'), dir).joinToString("/").trimEnd('/').ifEmpty { "/" },
                Modifier.padding(16.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
            key(dir, refresh) {
                val path = dir
                val result by produceState<Result<List<RemoteEntry>>?>(null) {
                    value = try {
                        Result.success(listEntries(status, path))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                }
                val entries = result?.getOrNull()
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    when {
                        result == null -> CircularProgressIndicator()
                        entries == null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("无法读取目录，请检查 SSH 连接和目录权限。")
                            TextButton(onClick = { refresh++ }) { Text("重试") }
                        }
                        entries.isEmpty() -> Text("空文件夹")
                        else -> LazyColumn(Modifier.fillMaxSize()) {
                            items(entries, key = { it.path }) { entry ->
                                val name = entry.path.substringAfterLast('/')
                                ListItem(
                                    headlineContent = { Text(name) },
                                    leadingContent = { Icon(if (entry.isDirectory) Icons.Rounded.Folder else Icons.Rounded.Description, null) },
                                    modifier = if (entry.isDirectory) Modifier.clickable {
                                        changeDir(entry.path)
                                    } else Modifier,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
