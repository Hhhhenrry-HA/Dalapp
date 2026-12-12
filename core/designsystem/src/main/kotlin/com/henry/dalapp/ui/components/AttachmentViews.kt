package com.henry.dalapp.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 按目标边长下采样解码本地图片；文件缺失或损坏时返回 null。 */
private suspend fun decodeThumbnail(path: String, maxPx: Int): ImageBitmap? = withContext(Dispatchers.IO) {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxPx) sample *= 2
    val opts = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
}

@Composable
fun AttachmentImage(attachment: MessageAttachment, maxSize: Dp, modifier: Modifier = Modifier) {
    var bitmap by remember(attachment.localPath) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(attachment.localPath) { mutableStateOf(false) }
    LaunchedEffect(attachment.localPath) {
        bitmap = decodeThumbnail(attachment.localPath, 1024)
        failed = bitmap == null
    }
    val shape = RoundedCornerShape(14.dp)
    val bmp = bitmap
    when {
        bmp != null -> Image(
            bitmap = bmp,
            contentDescription = attachment.name,
            contentScale = ContentScale.Fit,
            modifier = modifier
                .widthIn(max = maxSize)
                .heightIn(max = maxSize)
                .clip(shape),
        )

        failed -> AttachmentFileChip(attachment, iconOverride = Icons.Rounded.BrokenImage)
        else -> Surface(shape = shape, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = modifier.size(96.dp)) {}
    }
}

@Composable
fun AttachmentFileChip(
    attachment: MessageAttachment,
    modifier: Modifier = Modifier,
    iconOverride: androidx.compose.ui.graphics.vector.ImageVector? = null,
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
        }
    }
}

/** 消息中的附件：图片直接预览，其余以文件条展示。提供 [onSaveImage] 时图片角落显示“保存到相册”。 */
@Composable
fun MessageAttachmentsView(
    attachments: List<MessageAttachment>,
    alignEnd: Boolean,
    onSaveImage: ((MessageAttachment) -> Unit)? = null,
) {
    if (attachments.isEmpty()) return
    androidx.compose.foundation.layout.Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start,
    ) {
        for (att in attachments) {
            if (att.kind != AttachmentKind.IMAGE) {
                AttachmentFileChip(att)
            } else {
                val isGif = att.mimeType.equals("image/gif", ignoreCase = true) || att.name.endsWith(".gif", ignoreCase = true)
                Box {
                    AttachmentImage(att, maxSize = 260.dp)
                    if (isGif) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.82f),
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(6.dp),
                        ) {
                            Text(
                                "GIF",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.inverseOnSurface,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    if (onSaveImage != null) {
                        FilledTonalIconButton(
                            onClick = { onSaveImage(att) },
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(6.dp)
                                .size(36.dp),
                        ) {
                            Icon(Icons.Rounded.Download, contentDescription = "保存到相册", modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}

/** 输入坞上方待发送附件条，可逐个移除。 */
@Composable
fun ComposerAttachmentStrip(
    attachments: List<MessageAttachment>,
    onRemove: (String) -> Unit,
) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(attachments, key = { it.id }) { att ->
            Box {
                if (att.kind == AttachmentKind.IMAGE) {
                    AttachmentImage(att, maxSize = 72.dp, modifier = Modifier.padding(top = 6.dp, end = 6.dp))
                } else {
                    AttachmentFileChip(att, modifier = Modifier.padding(top = 6.dp, end = 6.dp))
                }
                Surface(
                    onClick = { onRemove(att.id) },
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.inverseSurface,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(20.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = "移除附件",
                            tint = MaterialTheme.colorScheme.inverseOnSurface,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
            }
        }
    }
}
