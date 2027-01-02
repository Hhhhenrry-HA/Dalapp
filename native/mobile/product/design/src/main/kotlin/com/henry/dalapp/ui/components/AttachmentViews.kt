package com.henry.dalapp.ui.components

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BrokenImage
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.designsystem.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ

@Composable
fun AttachmentImage(
    attachment: MessageAttachment,
    maxSize: Dp,
    modifier: Modifier = Modifier,
    onSaveImage: ((MessageAttachment) -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    showMenuOnLongClick: Boolean = true,
    resolveFile: (suspend () -> File)? = null,
    extraImageActions: (@Composable (dismiss: () -> Unit) -> Unit)? = null,
): Unit = key(attachment) {
    val context = LocalContext.current
    var viewing by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    val canResolveFile = attachment.localPath.isNotBlank() || resolveFile != null
    val loadSource: suspend () -> File = {
        resolveFile?.invoke() ?: withContext(Dispatchers.IO) { localAttachmentFile(attachment) }
    }
    val delivery = if (canResolveFile && showMenuOnLongClick) {
        rememberFileDeliveryActions(
            name = attachment.name,
            load = {
                val source = loadSource()
                FileDelivery.stage(context, attachment.name, attachment.mimeType) { output ->
                    source.inputStream().use { FileDelivery.copy(it, output) }
                }
            },
        )
    } else null
    val hasSecondaryMenu = showMenuOnLongClick && (onSaveImage != null || delivery != null || extraImageActions != null)
    val effectiveLongClick: (() -> Unit)? = when {
        hasSecondaryMenu -> { { menuOpen = true } }
        else -> onLongClick
    }
    Box {
        InlineDeliveryImage(
            name = attachment.name,
            load = {
                if (!canResolveFile) null else decodeDeliveryImage(loadSource(), attachment.sizeBytes.takeIf { it > 0 })
            },
            onClick = { viewing = true },
            onLongClick = effectiveLongClick,
            modifier = modifier,
            maxSize = maxSize,
        ) {
            if (canResolveFile) {
                OpenableAttachmentChip(attachment, loadSource, modifier, Icons.Rounded.BrokenImage, onLongClick)
            } else {
                AttachmentFileChip(
                    attachment = attachment,
                    modifier = if (onLongClick != null) {
                        modifier.clip(RoundedCornerShape(12.dp)).combinedClickable(onClick = {}, onLongClick = onLongClick)
                    } else modifier,
                    iconOverride = Icons.Rounded.BrokenImage,
                )
            }
        }
        if (hasSecondaryMenu) {
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                extraImageActions?.invoke { menuOpen = false }
                if (onSaveImage != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.delivery_save_gallery)) },
                        onClick = {
                            menuOpen = false
                            onSaveImage(attachment)
                        },
                    )
                }
                if (delivery != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.delivery_workspace_action)) },
                        onClick = {
                            menuOpen = false
                            delivery.showDetails()
                        },
                    )
                }
                if (onLongClick != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.delivery_message_actions)) },
                        onClick = {
                            menuOpen = false
                            onLongClick()
                        },
                    )
                }
            }
        }
    }
    if (showMenuOnLongClick) ImageDeliveryNote(attachment, maxSize)
    if (viewing) {
        FullScreenImageDialog(
            attachment = attachment,
            onDismiss = { viewing = false },
            onSave = onSaveImage?.let { save -> { save(attachment) } },
            resolveFile = resolveFile,
            extraImageActions = extraImageActions,
        )
    }
}

@Composable
private fun ImageDeliveryNote(attachment: MessageAttachment, maxSize: Dp) {
    val issue = attachment.imageIssue ?: return
    val notes = mutableListOf<String>()
    issue.requestedFormat?.let { requested ->
        val actual = com.henry.dalapp.agent.ImageFileFormat.entries.firstOrNull { it.mime == attachment.mimeType }
        if (actual != null) notes += stringResource(R.string.delivery_image_actual_format, requested.name, actual.name)
    }
    if (issue.missingTransparency) notes += stringResource(R.string.delivery_image_not_transparent)
    if (issue.missingAnimation) notes += stringResource(R.string.delivery_image_not_animated)
    if (issue.unavailable > 0) notes += stringResource(R.string.delivery_image_partial, issue.unavailable)
    if (notes.isNotEmpty()) Text(notes.joinToString("\n"), modifier = Modifier.widthIn(max = maxSize),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
fun AttachmentFileChip(
    attachment: MessageAttachment,
    modifier: Modifier = Modifier,
    iconOverride: ImageVector? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                iconOverride ?: if (attachment.kind == AttachmentKind.TEXT_DOCUMENT) Icons.Rounded.Description else Icons.Rounded.InsertDriveFile,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                attachment.name,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 180.dp),
            )
            if (trailing != null) {
                Spacer(Modifier.width(6.dp))
                trailing()
            }
        }
    }
}

/** 文件条点击即直接打开；长按进入另存／分享／预览（若附带消息操作则合并菜单）。 */
@Composable
fun OpenableAttachmentChip(
    attachment: MessageAttachment,
    loadFile: suspend () -> File,
    modifier: Modifier = Modifier,
    iconOverride: ImageVector? = null,
    onLongClick: (() -> Unit)? = null,
    showFileActions: Boolean = false,
    previewImage: Boolean = false,
): Unit = key(attachment) {
    val context = LocalContext.current
    var menuOpen by remember { mutableStateOf(false) }
    val actions = rememberFileDeliveryActions(
        name = attachment.name,
        load = {
            val source = withContext(Dispatchers.IO) { loadFile() }
            FileDelivery.stage(context, attachment.name, attachment.mimeType) { output ->
                FileChannel.open(source.toPath(), READ, NOFOLLOW_LINKS).use { channel ->
                    val size = channel.size()
                    if (attachment.sizeBytes > 0 && size != attachment.sizeBytes) throw IOException()
                    FileDelivery.copy(Channels.newInputStream(channel), output)
                    if (channel.position() != size) throw IOException()
                }
            }
        },
    )
    val more: () -> Unit = { if (onLongClick != null) menuOpen = true else actions.showDetails() }
    if (previewImage) {
        InlineDeliveryImage(
            name = attachment.name,
            load = { decodeDeliveryImage(loadFile(), attachment.sizeBytes) },
            onClick = actions::open,
            onLongClick = more,
            enabled = !actions.opening,
        )
    }
    Box {
        AttachmentFileChip(
            attachment = attachment,
            iconOverride = iconOverride,
            modifier = modifier
                .clip(RoundedCornerShape(12.dp))
                .combinedClickable(
                    enabled = !actions.opening,
                    role = Role.Button,
                    onClickLabel = stringResource(R.string.delivery_open_file),
                    onLongClickLabel = stringResource(R.string.delivery_workspace_action),
                    onClick = actions::open,
                    onLongClick = more,
                ),
            trailing = if (showFileActions) {
                {
                    IconButton(onClick = actions::showDetails, enabled = !actions.opening) {
                        if (actions.opening) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        else Icon(Icons.Rounded.MoreVert, stringResource(R.string.delivery_workspace_action))
                    }
                }
            } else if (actions.opening) {
                { CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp) }
            } else null,
        )
        if (onLongClick != null) {
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.delivery_workspace_action)) },
                    onClick = {
                        menuOpen = false
                        actions.showDetails()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.delivery_message_actions)) },
                    onClick = {
                        menuOpen = false
                        onLongClick()
                    },
                )
            }
        }
    }
}

private fun localAttachmentFile(attachment: MessageAttachment): File {
    if (attachment.localPath.isBlank()) throw IOException()
    return File(attachment.localPath).takeIf { it.isFile && it.canRead() } ?: throw IOException()
}

/** 消息中的附件：图片点击即全屏打开，文件点击即直接打开，长按进入次要操作。 */
@Composable
fun MessageAttachmentsView(
    attachments: List<MessageAttachment>,
    alignEnd: Boolean,
    onSaveImage: ((MessageAttachment) -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    resolveFile: (suspend (MessageAttachment) -> File)? = null,
    extraImageActions: (@Composable (dismiss: () -> Unit) -> Unit)? = null,
) {
    if (attachments.isEmpty()) return
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start,
    ) {
        for (att in attachments) {
            if (att.kind != AttachmentKind.IMAGE) {
                if (att.localPath.isNotBlank() || resolveFile != null) {
                    OpenableAttachmentChip(
                        att,
                        loadFile = { resolveFile?.invoke(att) ?: localAttachmentFile(att) },
                        onLongClick = onLongClick,
                    )
                } else {
                    AttachmentFileChip(
                        attachment = att,
                        modifier = if (onLongClick != null) {
                            Modifier.clip(RoundedCornerShape(12.dp)).combinedClickable(onClick = {}, onLongClick = onLongClick)
                        } else Modifier,
                    )
                }
            } else {
                AttachmentImage(
                    att,
                    maxSize = 260.dp,
                    onSaveImage = onSaveImage,
                    onLongClick = onLongClick,
                    resolveFile = resolveFile?.let { resolver -> { resolver(att) } },
                    extraImageActions = extraImageActions,
                )
            }
        }
    }
}

/** 输入坞上方待发送附件条，可逐个移除；点击图片全屏确认，点击文件直接打开。 */
@Composable
fun ComposerAttachmentStrip(
    attachments: List<MessageAttachment>,
    onRemove: (String) -> Unit,
) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(attachments, key = { it.id }) { att ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (att.kind == AttachmentKind.IMAGE) {
                    AttachmentImage(att, maxSize = 72.dp, showMenuOnLongClick = false)
                } else if (att.localPath.isNotBlank()) {
                    OpenableAttachmentChip(att, loadFile = { localAttachmentFile(att) })
                } else {
                    AttachmentFileChip(att)
                }
                IconButton(onClick = { onRemove(att.id) }, modifier = Modifier.size(48.dp)) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = "移除附件：${att.name}",
                            modifier = Modifier.padding(4.dp).size(16.dp),
                        )
                    }
                }
            }
        }
    }
}
