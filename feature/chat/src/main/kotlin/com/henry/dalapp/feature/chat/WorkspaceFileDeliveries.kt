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
import com.henry.dalapp.env.localWorkspaceRoot
import com.henry.dalapp.ui.components.FileDelivery
import com.henry.dalapp.ui.components.FileDeliveryDialog
import com.henry.dalapp.ui.components.stageWorkspaceFile

@Composable
internal fun WorkspaceFileDeliveries(steps: List<ToolStep>) {
    val paths = remember(steps) { steps.flatMap { it.receipt?.let(::localWorkspaceOutputs).orEmpty() }.distinct() }
    if (paths.isEmpty()) return
    val context = LocalContext.current
    var selected by remember { mutableStateOf<String?>(null) }
    for (path in paths) {
        TextButton(onClick = { selected = path }) {
            Text(FileDelivery.name(path), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
    selected?.takeIf(paths::contains)?.let { path ->
        FileDeliveryDialog(path, { stageWorkspaceFile(context, localWorkspaceRoot(context.filesDir), path) }) {
            selected = null
        }
    }
}
