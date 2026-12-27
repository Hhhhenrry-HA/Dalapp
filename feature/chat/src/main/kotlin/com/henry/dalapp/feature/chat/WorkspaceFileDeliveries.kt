package com.henry.dalapp.feature.chat

import com.henry.dalapp.host.ToolStep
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
import com.henry.dalapp.ui.components.InlineDeliveryImage
import com.henry.dalapp.ui.components.rememberFileDeliveryActions
import com.henry.dalapp.ui.components.stageWorkspaceFile
import com.henry.dalapp.ui.components.thumbnail
import com.henry.dalapp.agent.ImageFileFormat
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.matchesSignature
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.Base64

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
    FileLinks(steps, EnvironmentKind.LOCAL_WORKSPACE, true, onReference) { link, preview ->
        stageWorkspaceFile(context, File(workspaceRoot), link.output.path,
            expectedDigest = link.output.digest, expectedSize = link.output.sizeBytes, preview = preview)
    }
}

@Composable
internal fun HostedFileDeliveries(
    steps: List<ToolStep>,
    available: Boolean,
    onReference: ((String) -> Unit)? = null,
    taskRunId: String = "",
    fetch: suspend (HostFileRequest) -> HostFileChunk,
) = key(fetch, taskRunId) {
    val context = LocalContext.current
    FileLinks(steps, EnvironmentKind.SERVER_WORKSPACE, available, onReference) { link, preview ->
        link.hostedFile(context, taskRunId, preview, fetch)
    }
}

/** A name is only a bandwidth hint. Unknown types (including no extension) get the same content probe. */
internal fun WorkspaceOutput.canProbeImage(): Boolean {
    val bytes = sizeBytes ?: return false
    if (digest == null || bytes !in 1..MessageAttachment.MAX_BYTES) return false
    val hint = FileDelivery.suggestedMimeType(FileDelivery.name(path))
    return hint.startsWith("image/") || hint == "application/octet-stream"
}

internal suspend fun DeliveryLink.hostedFile(
    context: android.content.Context,
    taskRunId: String,
    preview: Boolean,
    fetch: suspend (HostFileRequest) -> HostFileChunk,
): DeliveredFile? {
    val request = HostFileRequest(receiptId, index, taskRunId = taskRunId)
    // Don't hold the shared export lock while probing. Feed the first chunk back to the normal
    // verified copier, not to a second download. A signature alone never enables the image UI.
    val first = if (preview) {
        if (!output.canProbeImage()) return null
        val chunk = fetch(request)
        check(chunk.offset == 0L && chunk.size == output.sizeBytes && chunk.digest == output.digest)
        val firstBytes = minOf(chunk.size, HostFileChunk.BYTES.toLong()).toInt()
        check(chunk.data.length == (firstBytes + 2) / 3 * 4)
        val header = Base64.getDecoder().decode(chunk.data.take(16))
        if (ImageFileFormat.detect(header) == null && !header.matchesSignature(0, "BM")) return null
        chunk
    } else null
    return FileDelivery.stage(context, output.path, preview = preview) { stream ->
        request.copyTo(stream, output.sizeBytes) { part ->
            val chunk = if (part.offset == 0L && first != null) first else fetch(part)
            if (part.offset == 0L && output.digest != null) check(chunk.digest == output.digest)
            chunk
        }
    }
}

/** Scoped to one visible source, receipt, output index and digest. Never persist a path as authorization. */
internal class VisibleDelivery(private val output: WorkspaceOutput, private val read: suspend (Boolean) -> DeliveredFile?) {
    private val lock = Mutex()
    private var snapshot: DeliveredFile? = null

    suspend fun load(preview: Boolean): DeliveredFile? = lock.withLock {
        val digest = output.digest
        val size = output.sizeBytes
        val current = snapshot
        if (current != null && digest != null && size != null && current.matchesVersion(size, digest)) current
        else read(preview).also { if (preview || current != null) snapshot = it }
    }
}

@Composable
private fun FileLinks(
    steps: List<ToolStep>, owner: EnvironmentKind, available: Boolean, onReference: ((String) -> Unit)?,
    open: suspend (link: DeliveryLink, preview: Boolean) -> DeliveredFile?,
) {
    val links = remember(steps, owner) { deliveryLinks(steps, owner) }
    if (links.isEmpty()) return
    for (link in links) key(owner, link) {
        val name = FileDelivery.name(link.output.path)
        val source = remember { VisibleDelivery(link.output) { probe -> open(link, probe) } }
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
            load = { checkNotNull(source.load(preview = false)) },
            onContinueEditing = edit,
            externalPreview = preview,
            unavailableMessage = R.string.product_unavailable.takeIf { link.output.digest != null },
        )
        if (available && remember(link.output) { link.output.canProbeImage() }) {
            InlineDeliveryImage(
                name = name,
                load = { source.load(preview = true)?.thumbnail(checkNotNull(link.output.sizeBytes)) },
                onClick = actions::open,
                onLongClick = actions::showDetails,
                enabled = !actions.opening,
            )
        }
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
