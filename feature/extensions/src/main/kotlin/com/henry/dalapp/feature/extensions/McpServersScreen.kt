package com.henry.dalapp.feature.extensions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.McpToolDescriptor
import com.henry.dalapp.ui.components.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun McpServersScreen(
    servers: List<McpServerConfig>,
    discoveredTools: Map<String, List<McpToolDescriptor>>,
    onSaveServer: (McpServerConfig) -> Unit,
    onDeleteServer: (String) -> Unit,
    onRefreshServer: (McpServerConfig, (Result<List<McpToolDescriptor>>) -> Unit) -> Unit,
    onTestServer: suspend (McpServerConfig) -> Result<List<McpToolDescriptor>>,
    onBack: () -> Unit,
) {
    var editingServer by remember { mutableStateOf<McpServerConfig?>(null) }
    var loadingServerId by remember { mutableStateOf<String?>(null) }
    var deletingServer by remember { mutableStateOf<McpServerConfig?>(null) }
    val addServer: () -> Unit = {
        editingServer = McpServerConfig(
            name = "新 MCP 服务",
            url = "https://",
            headers = emptyMap(),
            enabled = true,
        )
    }

    SubPageScaffold(
        title = "MCP 工具",
        onBack = onBack,
        actions = {
            DalappIconButton(
                icon = Icons.Rounded.Add,
                label = "添加 MCP 服务",
                onClick = addServer,
            )
        },
    ) { padding ->
        if (servers.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("还没有配置 MCP 服务", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "支持 Streamable HTTP / SSE；工具调用受审批模式控制。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = addServer) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("添加 MCP 服务")
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .dalappPageWidth()
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(DalappSpacing.Page),
                verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
            ) {
                items(servers, key = { it.id }) { server ->
                    val tools = discoveredTools[server.id].orEmpty()
                    val isLoading = loadingServerId == server.id
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Rounded.Extension,
                                    contentDescription = null,
                                    tint = if (server.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(server.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        text = server.url,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Switch(
                                    checked = server.enabled,
                                    modifier = Modifier.semantics { contentDescription = server.name },
                                    onCheckedChange = { onSaveServer(server.copy(enabled = it)) },
                                )
                            }

                            if (tools.isNotEmpty()) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = "${tools.size} 个工具：${tools.take(5).joinToString(" · ") { it.remoteName }}" +
                                        if (tools.size > 5) " 等" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            Spacer(Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(
                                    enabled = !isLoading,
                                    onClick = {
                                        loadingServerId = server.id
                                        onRefreshServer(server) { loadingServerId = null }
                                    },
                                ) {
                                    if (isLoading) {
                                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                    } else {
                                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                                    }
                                    Spacer(Modifier.width(4.dp))
                                    Text("连接并刷新")
                                }
                                TextButton(onClick = { editingServer = server }) {
                                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("编辑")
                                }
                                TextButton(
                                    onClick = { deletingServer = server },
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                ) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("删除")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    editingServer?.let { initial ->
        McpServerEditor(initial, onSaveServer, onTestServer, onClose = { editingServer = null })
    }

    deletingServer?.let { server ->
        AlertDialog(
            onDismissRequest = { deletingServer = null },
            title = { Text("删除 MCP 服务？") },
            text = { Text("删除「${server.name}」后无法恢复。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deletingServer = null
                        onDeleteServer(server.id)
                    },
                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deletingServer = null }) { Text("取消") }
            },
        )
    }
}
