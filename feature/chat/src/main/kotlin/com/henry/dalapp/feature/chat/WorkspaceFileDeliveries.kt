package com.henry.dalapp.feature.chat

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import com.henry.dalapp.env.localWorkspaceOutputs
import com.henry.dalapp.env.serverWorkspaceOutputs
import com.henry.dalapp.host.HostFileChunk
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.host.copyTo
import java.io.File
import com.henry.dalapp.ui.components.FileDelivery
import com.henry.dalapp.ui.components.FileDeliveryDialog
import com.henry.dalapp.ui.components.stageWorkspaceFile

@Composable
internal fun WorkspaceFileDeliveries(steps: List<ToolStep>, workspaceRoot: String) {
    val paths = remember(steps) { steps.flatMap { it.receipt?.let(::localWorkspaceOutputs).orEmpty() }.distinct() }
    if (paths.isEmpty()) return
    val context = LocalContext.current
    var selected by remember(workspaceRoot) { mutableStateOf<String?>(null) }
    for (path in paths) {
        TextButton(onClick = { selected = path }) {
            Text(FileDelivery.name(path), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
    selected?.takeIf(paths::contains)?.let { path ->
        FileDeliveryDialog(path, { stageWorkspaceFile(context, File(workspaceRoot), path) }) {
            selected = null
        }
    }
}

@Composable
internal fun HostedFileDeliveries(
    steps: List<ToolStep>,
    available: Boolean,
    fetch: suspend (HostFileRequest) -> HostFileChunk,
) {
    val outputs = remember(steps) {
        buildMap {
            for (step in steps) {
                val receipt = step.receipt ?: continue
                serverWorkspaceOutputs(receipt).forEachIndexed { index, path -> put(path, HostFileRequest(receipt.id, index)) }
            }
        }
    }
    if (outputs.isEmpty()) return
    val context = LocalContext.current
    var selected by remember { mutableStateOf<HostFileRequest?>(null) }
    for ((path, request) in outputs) {
        TextButton(enabled = available, onClick = { selected = request }) {
            Text(FileDelivery.name(path), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (selected == request) androidx.compose.runtime.key(request) {
            FileDeliveryDialog(path, {
                FileDelivery.stage(context, path) { output -> request.copyTo(output, fetch = fetch) }
            }) { selected = null }
        }
    }
}
