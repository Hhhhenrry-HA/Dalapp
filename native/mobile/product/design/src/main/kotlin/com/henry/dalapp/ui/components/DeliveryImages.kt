package com.henry.dalapp.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.henry.dalapp.designsystem.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ

private const val MAX_SOURCE_PIXELS = 64L * 1024 * 1024
private val thumbnailLoads = Semaphore(2)

internal fun imageSample(width: Int, height: Int, maxPx: Int): Int? {
    if (width !in 1..32768 || height !in 1..32768 || width.toLong() * height > MAX_SOURCE_PIXELS) return null
    require(maxPx > 0)
    var sample = 1
    while (maxOf(width, height) > maxPx.toLong() * sample) sample *= 2
    return sample
}

class DeliveryImage internal constructor(val bitmap: ImageBitmap, val mimeType: String)

/** Only successful bounded decoding of the authorized bytes makes this an image. Never reopen by display name. */
suspend fun decodeDeliveryImage(file: File, expectedSize: Long? = null, maxPx: Int = 768): DeliveryImage? =
    withContext(Dispatchers.IO) {
        FileChannel.open(file.toPath(), READ, NOFOLLOW_LINKS).use { channel ->
            val size = channel.size()
            if (expectedSize != null && size != expectedSize) throw IOException()
            if (size !in 1..FileDelivery.MAX_BYTES) return@withContext null
            val input = Channels.newInputStream(channel)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(input, null, bounds)
            val type = bounds.outMimeType?.takeIf { it.startsWith("image/") } ?: return@withContext null
            val sample = imageSample(bounds.outWidth, bounds.outHeight, maxPx) ?: return@withContext null
            channel.position(0)
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inScaled = false
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap = BitmapFactory.decodeStream(input, null, options) ?: return@withContext null
            if (channel.size() != size || bitmap.width > maxPx || bitmap.height > maxPx) return@withContext null
            DeliveryImage(bitmap.asImageBitmap(), type)
        }
    }

suspend fun DeliveredFile.thumbnail(expectedSize: Long): DeliveryImage? = decodeDeliveryImage(file, expectedSize)

/** The caller keys this subtree by source and version. A failed read is retryable; non-images keep their file UI. */
@Composable
fun InlineDeliveryImage(
    name: String,
    load: suspend () -> DeliveryImage?,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    maxSize: Dp = 260.dp,
    enabled: Boolean = true,
    notImage: @Composable () -> Unit = {},
) {
    var attempt by remember { mutableIntStateOf(0) }
    var result by remember(attempt) { mutableStateOf<Result<DeliveryImage?>?>(null) }
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(attempt, visible) {
        if (!visible || result != null) return@LaunchedEffect
        result = try {
            Result.success(thumbnailLoads.withPermit { load() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    val image = result?.getOrNull()
    val shape = RoundedCornerShape(14.dp)
    val actionLabel = if (onLongClick != null) stringResource(R.string.delivery_more_actions) else null
    when {
        image != null -> Box {
            Image(
                bitmap = image.bitmap,
                contentDescription = name,
                contentScale = ContentScale.Fit,
                modifier = modifier.widthIn(min = minOf(48.dp, maxSize), max = maxSize)
                    .heightIn(min = minOf(48.dp, maxSize), max = maxSize).clip(shape)
                    .combinedClickable(enabled = enabled, role = Role.Image,
                        onClickLabel = stringResource(R.string.delivery_fullscreen_image), onClick = onClick,
                        onLongClickLabel = actionLabel, onLongClick = onLongClick),
            )
            if (image.mimeType == "image/gif" && maxSize >= 100.dp) {
                Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.82f),
                    modifier = Modifier.align(Alignment.TopStart).padding(6.dp)) {
                    Text("GIF", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.inverseOnSurface,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                }
            }
        }
        result == null -> {
            val description = stringResource(R.string.delivery_preview_loading)
            val pending = if (onLongClick == null) modifier else modifier.combinedClickable(
                enabled = enabled, onClick = {}, onLongClickLabel = actionLabel, onLongClick = onLongClick)
            Box(pending.size(minOf(72.dp, maxSize))
                .onGloballyPositioned { visible = it.isAttached && !it.boundsInWindow().isEmpty }
                .semantics { contentDescription = description }, contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            }
        }
        result?.isFailure == true -> Surface(
            shape = shape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = modifier.clip(shape).combinedClickable(enabled = enabled, role = Role.Button,
                onClickLabel = stringResource(R.string.delivery_preview_retry),
                onClick = { attempt++ }, onLongClickLabel = actionLabel, onLongClick = onLongClick),
        ) {
            val reason = if (result?.exceptionOrNull() is FileDeliveryLimit) R.string.delivery_limit else R.string.delivery_preview_retry
            Text(stringResource(reason), style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
        }
        else -> notImage()
    }
}
