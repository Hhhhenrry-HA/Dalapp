package com.henry.dalapp.feature.chat

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.env.WorkspaceOutput
import com.henry.dalapp.env.workspaceDeliveries
import com.henry.dalapp.host.HostFileChunk
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.host.copyTo
import com.henry.dalapp.ui.components.DeliveredFile
import com.henry.dalapp.ui.components.FileDelivery
import com.henry.dalapp.ui.components.rememberFileDeliveryActions
import com.henry.dalapp.ui.components.stageWorkspaceFile
import java.io.File

internal data class DeliveryLink(val output: WorkspaceOutput, val receiptId: String, val index: Int, val startPage: Int = 1)

private fun ToolStep.editedPage(): Pair<String, Int>? {
    val result = receipt ?: return null
    if (name != ToolNames.EDIT_OFFICE || result.toolName != name || result.isError ||
        result.toolStatus != com.henry.dalapp.agent.ToolOutcomeStatus.SUCCEEDED) return null
    val path = result.content.toolJson()?.text("path") ?: return null
    val args = call?.argumentsJson.toolJson() ?: return null
    if (args.text("output") != path) return null
    return path to (args.objects("changes").firstOrNull()?.number("page")?.takeIf { it > 0 } ?: return null)
}

/** A chosen deliverable supersedes automatic links to scripts and other intermediate writes in this activity. */
internal fun deliveryLinks(steps: List<ToolStep>, owner: EnvironmentKind): List<DeliveryLink> {
    val selected = steps.any { it.name == ToolNames.PRESENT }
    val links = linkedMapOf<String, DeliveryLink>()
    val editedPages = mutableMapOf<String, Int>()
    for (step in steps) {
        if (selected && step.name != ToolNames.PRESENT) {
            step.editedPage()?.let { (path, page) -> editedPages[path] = page }
            continue
        }
        val receipt = step.receipt ?: continue
        if (receipt.toolName != step.name) continue
        workspaceDeliveries(receipt, owner).forEachIndexed { index, output ->
            links[output.path] = DeliveryLink(output, receipt.id, index, editedPages[output.path] ?: 1)
        }
    }
    return links.values.toList()
}

@Composable
internal fun WorkspaceFileDeliveries(steps: List<ToolStep>, workspaceRoot: String, onReference: ((String) -> Unit)?) = key(workspaceRoot) {
    val context = LocalContext.current
    FileLinks(steps, EnvironmentKind.LOCAL_WORKSPACE, true, onReference) { link ->
        stageWorkspaceFile(context, File(workspaceRoot), link.output.path, expectedDigest = link.output.digest)
    }
}

@Composable
internal fun HostedFileDeliveries(
    steps: List<ToolStep>,
    available: Boolean,
    onReference: ((String) -> Unit)? = null,
    fetch: suspend (HostFileRequest) -> HostFileChunk,
) {
    val context = LocalContext.current
    FileLinks(steps, EnvironmentKind.SERVER_WORKSPACE, available, onReference) { link ->
        FileDelivery.stage(context, link.output.path) { output ->
            HostFileRequest(link.receiptId, link.index).copyTo(output) { request ->
                fetch(request).also { chunk ->
                    if (request.offset == 0L && link.output.digest != null) check(chunk.digest == link.output.digest)
                }
            }
        }
    }
}

@Composable
private fun FileLinks(
    steps: List<ToolStep>, owner: EnvironmentKind, available: Boolean, onReference: ((String) -> Unit)?,
    open: suspend (DeliveryLink) -> DeliveredFile,
) {
    val links = remember(steps, owner) { deliveryLinks(steps, owner) }
    if (links.isEmpty()) return
    for (link in links) key(link) {
        val name = FileDelivery.name(link.output.path)
        val reference = stringResource(R.string.tool_product_reference, kotlinx.serialization.json.JsonPrimitive(link.output.path).toString())
        val edit: (() -> Unit)? = if (link.output.digest != null && available && onReference != null) {
            { onReference(reference) }
        } else null
        val preview: (@Composable (() -> ByteArray) -> Unit)? = if (link.output.digest != null &&
            link.output.path.substringAfterLast('.', "").lowercase() in com.henry.dalapp.env.office.OfficeDocuments.formats) {
            { load -> OfficeProductPreview(link.startPage, load) }
        } else null
        val actions = rememberFileDeliveryActions(
            name = name,
            load = { open(link) },
            onContinueEditing = edit,
            externalPreview = preview,
            unavailableMessage = R.string.product_unavailable.takeIf { link.output.digest != null },
        )
        val isFinal = link.output.digest != null
        val label = if (isFinal) stringResource(R.string.tool_final_file, name) else name
        val shape = MaterialTheme.shapes.medium
        Surface(
            shape = shape,
            color = if (isFinal) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = if (isFinal) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .clip(shape)
                .combinedClickable(
                    enabled = available && !actions.opening,
                    role = Role.Button,
                    onClickLabel = stringResource(DesignR.string.delivery_open_file),
                    onLongClickLabel = stringResource(DesignR.string.delivery_workspace_action),
                    onClick = actions::open,
                    onLongClick = actions::showDetails,
                ),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (actions.opening) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            }
        }
    }
}
