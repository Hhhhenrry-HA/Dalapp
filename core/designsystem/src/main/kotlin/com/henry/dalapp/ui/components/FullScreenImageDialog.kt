package com.henry.dalapp.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.widget.ImageView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.designsystem.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal const val IMAGE_MAX_SCALE = 5f
internal const val IMAGE_DOUBLE_TAP_SCALE = 2.5f

/** Compute the actual rendered size of an image under [ContentScale.Fit] inside [container]. */
internal fun fitImageSize(container: IntSize, imageWidth: Int, imageHeight: Int): Pair<Float, Float> {
    if (container.width <= 0 || container.height <= 0 || imageWidth <= 0 || imageHeight <= 0) {
        return container.width.toFloat().coerceAtLeast(0f) to container.height.toFloat().coerceAtLeast(0f)
    }
    val containerAspect = container.width.toFloat() / container.height.toFloat()
    val imageAspect = imageWidth.toFloat() / imageHeight.toFloat()
    return if (imageAspect > containerAspect) {
        val width = container.width.toFloat()
        width to (width / imageAspect)
    } else {
        val height = container.height.toFloat()
        (height * imageAspect) to height
    }
}

/** Clamp pan offset against the actual fitted image bounds so wide/tall images cannot be dragged off-screen. */
internal fun clampImageOffset(
    offset: Offset,
    scale: Float,
    container: IntSize,
    imageWidth: Int,
    imageHeight: Int,
): Offset {
    if (scale <= 1f || container.width <= 0 || container.height <= 0) return Offset.Zero
    val (fittedWidth, fittedHeight) = fitImageSize(container, imageWidth, imageHeight)
    val maxX = ((fittedWidth * scale - container.width) / 2f).coerceAtLeast(0f)
    val maxY = ((fittedHeight * scale - container.height) / 2f).coerceAtLeast(0f)
    return Offset(
        x = offset.x.coerceIn(-maxX, maxX),
        y = offset.y.coerceIn(-maxY, maxY),
    )
}

/** Keep the image point under [focus] anchored while zooming from [currentScale] to [nextScale] and applying [pan]. */
internal fun zoomAroundPoint(
    currentOffset: Offset,
    currentScale: Float,
    nextScale: Float,
    focus: Offset,
    pan: Offset,
    container: IntSize,
    imageWidth: Int,
    imageHeight: Int,
): Offset {
    if (nextScale <= 1f || currentScale <= 0f || container.width <= 0 || container.height <= 0) return Offset.Zero
    val relativeFocus = Offset(focus.x - container.width / 2f, focus.y - container.height / 2f)
    val ratio = nextScale / currentScale
    val raw = Offset(
        x = currentOffset.x * ratio + relativeFocus.x * (1f - ratio) + pan.x,
        y = currentOffset.y * ratio + relativeFocus.y * (1f - ratio) + pan.y,
    )
    return clampImageOffset(raw, nextScale, container, imageWidth, imageHeight)
}

/** Apply one incremental pinch/pan step without snapping slow zoom-in frames back to 1f. */
internal fun stepImageTransform(
    currentScale: Float,
    currentOffset: Offset,
    zoom: Float,
    pan: Offset,
    focus: Offset,
    container: IntSize,
    imageWidth: Int,
    imageHeight: Int,
): Pair<Float, Offset> {
    val nextScale = (currentScale * zoom).coerceIn(1f, IMAGE_MAX_SCALE)
    if (nextScale <= 1f) return 1f to Offset.Zero
    val nextOffset = zoomAroundPoint(
        currentOffset = currentOffset,
        currentScale = currentScale,
        nextScale = nextScale,
        focus = focus,
        pan = pan,
        container = container,
        imageWidth = imageWidth,
        imageHeight = imageHeight,
    )
    return nextScale to nextOffset
}

/** Settle tiny residual zoom back to 1f only after all pointers are released. */
internal fun settleImageTransform(scale: Float, offset: Offset): Pair<Float, Offset> =
    if (scale <= 1.02f) 1f to Offset.Zero else scale to offset

internal fun isGifMedia(name: String, mimeType: String): Boolean =
    mimeType.equals("image/gif", ignoreCase = true) || name.endsWith(".gif", ignoreCase = true)

/** 按目标边长下采样解码本地图片；文件缺失或损坏时返回 null。 */
internal suspend fun decodeThumbnail(path: String, maxPx: Int): ImageBitmap? = withContext(Dispatchers.IO) {
    if (path.isBlank()) return@withContext null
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

private sealed interface DecodedFullImage {
    val width: Int
    val height: Int

    data class Static(val bitmap: ImageBitmap) : DecodedFullImage {
        override val width get() = bitmap.width
        override val height get() = bitmap.height
    }

    data class Animated(val drawable: Drawable, override val width: Int, override val height: Int) : DecodedFullImage
}

private suspend fun decodeFullImage(file: File, name: String, mimeType: String, maxPx: Int = 2048): DecodedFullImage? =
    withContext(Dispatchers.IO) {
        if (!file.isFile || !file.canRead()) return@withContext null
        if (isGifMedia(name, mimeType) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val animated = runCatching {
                val source = ImageDecoder.createSource(file)
                ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                    val maxSide = maxOf(info.size.width, info.size.height)
                    if (maxSide > maxPx) {
                        val factor = maxPx.toFloat() / maxSide.toFloat()
                        decoder.setTargetSize(
                            (info.size.width * factor).toInt().coerceAtLeast(1),
                            (info.size.height * factor).toInt().coerceAtLeast(1),
                        )
                    }
                }
            }.getOrNull()
            if (animated is AnimatedImageDrawable) {
                return@withContext DecodedFullImage.Animated(
                    drawable = animated,
                    width = animated.intrinsicWidth.coerceAtLeast(1),
                    height = animated.intrinsicHeight.coerceAtLeast(1),
                )
            }
        }
        decodeThumbnail(file.absolutePath, maxPx)?.let { DecodedFullImage.Static(it) }
    }

@Composable
fun FullScreenImageDialog(
    image: ImageBitmap,
    title: String,
    onDismiss: () -> Unit,
    onSave: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    onMore: (() -> Unit)? = null,
    errorMessage: String? = null,
) {
    FullScreenDecodedImageDialog(
        content = remember(image) { DecodedFullImage.Static(image) },
        title = title,
        onDismiss = onDismiss,
        onSave = onSave,
        onShare = onShare,
        onMore = onMore,
        errorMessage = errorMessage,
    )
}

@Composable
fun FullScreenImageDialog(
    file: File,
    title: String,
    mimeType: String,
    onDismiss: () -> Unit,
    onSave: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    onMore: (() -> Unit)? = null,
    errorMessage: String? = null,
    extraImageActions: (@Composable (dismiss: () -> Unit) -> Unit)? = null,
) {
    var decoded by remember(file.absolutePath, mimeType) { mutableStateOf<DecodedFullImage?>(null) }
    var failed by remember(file.absolutePath, mimeType) { mutableStateOf(false) }
    LaunchedEffect(file.absolutePath, title, mimeType) {
        decoded = decodeFullImage(file, title, mimeType)
        failed = decoded == null
    }
    DisposableEffect(decoded) {
        val animated = (decoded as? DecodedFullImage.Animated)?.drawable
        onDispose {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && animated is AnimatedImageDrawable) {
                animated.stop()
            }
        }
    }
    val current = decoded
    if (current != null) {
        FullScreenDecodedImageDialog(
            content = current,
            title = title,
            onDismiss = onDismiss,
            onSave = onSave,
            onShare = onShare,
            onMore = onMore,
            errorMessage = errorMessage,
            extraImageActions = extraImageActions,
        )
    } else {
        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                if (failed) Text(errorMessage ?: stringResource(R.string.delivery_unavailable), color = Color.White)
                else CircularProgressIndicator(color = Color.White)
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.delivery_close), tint = Color.White)
                    }
                    Spacer(Modifier.weight(1f))
                    if (onShare != null) {
                        IconButton(onClick = onShare) {
                            Icon(Icons.Rounded.Share, contentDescription = stringResource(R.string.delivery_share), tint = Color.White)
                        }
                    }
                    ImageViewerMore(onMore, extraImageActions)
                }
            }
        }
    }
}

@Composable
fun FullScreenImageDialog(
    attachment: MessageAttachment,
    onDismiss: () -> Unit,
    onSave: (() -> Unit)? = null,
    resolveFile: (suspend () -> File)? = null,
    extraImageActions: (@Composable (dismiss: () -> Unit) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val shareTitle = stringResource(R.string.delivery_share)
    var resolvedFile by remember(attachment.id, attachment.localPath) { mutableStateOf<File?>(null) }
    var resolveFailed by remember(attachment.id, attachment.localPath) { mutableStateOf(false) }
    var feedbackError by remember(attachment.id, attachment.localPath) { mutableStateOf<Int?>(null) }

    suspend fun ensureReadableFile(): File {
        val current = resolvedFile
        if (current != null && withContext(Dispatchers.IO) { current.isFile && current.canRead() }) return current
        val local = attachment.localPath.takeIf { it.isNotBlank() }?.let(::File)
        if (local != null && withContext(Dispatchers.IO) { local.isFile && local.canRead() }) {
            resolvedFile = local
            return local
        }
        if (resolveFile != null) {
            val fresh = resolveFile()
            resolvedFile = fresh
            return fresh
        }
        return local ?: throw java.io.IOException()
    }

    LaunchedEffect(attachment.id, attachment.localPath, resolveFile) {
        resolveFailed = false
        resolvedFile = try {
            ensureReadableFile()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            resolveFailed = true
            null
        }
    }

    val share: () -> Unit = {
        feedbackError = null
        scope.launch {
            try {
                val source = ensureReadableFile()
                val staged = FileDelivery.stage(context, attachment.name, attachment.mimeType) { output ->
                    source.inputStream().use { FileDelivery.copy(it, output) }
                }
                if (!openDelivered(context, staged, shareTitle)) {
                    feedbackError = R.string.delivery_share_failed
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: FileDeliveryLimit) {
                feedbackError = R.string.delivery_limit
            } catch (_: Exception) {
                feedbackError = R.string.delivery_share_failed
            }
        }
    }
    val file = resolvedFile
    if (file != null) {
        FullScreenImageDialog(
            file = file,
            title = attachment.name,
            mimeType = attachment.mimeType,
            onDismiss = onDismiss,
            onSave = onSave,
            onShare = share,
            errorMessage = feedbackError?.let { stringResource(it) },
            extraImageActions = extraImageActions,
        )
    } else {
        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                if (resolveFailed) {
                    Text(
                        feedbackError?.let { stringResource(it) } ?: stringResource(R.string.delivery_unavailable),
                        color = Color.White,
                    )
                } else {
                    CircularProgressIndicator(color = Color.White)
                }
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.delivery_close), tint = Color.White)
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = share) {
                        Icon(Icons.Rounded.Share, contentDescription = stringResource(R.string.delivery_share), tint = Color.White)
                    }
                    ImageViewerMore(null, extraImageActions)
                }
            }
        }
    }
}

@Composable
private fun ImageViewerMore(
    onMore: (() -> Unit)?,
    actions: (@Composable (dismiss: () -> Unit) -> Unit)?,
) {
    if (onMore == null && actions == null) return
    var expanded by remember { mutableStateOf(false) }
    val dismiss = { expanded = false }
    Box {
        IconButton(onClick = if (actions != null) ({ expanded = true }) else checkNotNull(onMore)) {
            Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.delivery_more_actions), tint = Color.White)
        }
        if (actions != null) {
            androidx.compose.material3.DropdownMenu(expanded = expanded, onDismissRequest = dismiss) {
                actions(dismiss)
            }
        }
    }
}

@Composable
private fun FullScreenDecodedImageDialog(
    content: DecodedFullImage,
    title: String,
    onDismiss: () -> Unit,
    onSave: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    onMore: (() -> Unit)? = null,
    errorMessage: String? = null,
    extraImageActions: (@Composable (dismiss: () -> Unit) -> Unit)? = null,
) {
    var scale by remember(content) { mutableFloatStateOf(1f) }
    var offset by remember(content) { mutableStateOf(Offset.Zero) }
    var showBar by remember { mutableStateOf(true) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .onSizeChanged { newSize ->
                    containerSize = newSize
                    offset = clampImageOffset(offset, scale, newSize, content.width, content.height)
                }
                .pointerInput(content) {
                    detectTapGestures(
                        onTap = { showBar = !showBar },
                        onDoubleTap = { tapOffset ->
                            if (scale > 1.01f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                val targetScale = IMAGE_DOUBLE_TAP_SCALE
                                offset = zoomAroundPoint(
                                    currentOffset = offset,
                                    currentScale = scale,
                                    nextScale = targetScale,
                                    focus = tapOffset,
                                    pan = Offset.Zero,
                                    container = containerSize,
                                    imageWidth = content.width,
                                    imageHeight = content.height,
                                )
                                scale = targetScale
                            }
                        },
                    )
                }
                .pointerInput(content) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        val (nextScale, nextOffset) = stepImageTransform(
                            currentScale = scale,
                            currentOffset = offset,
                            zoom = zoom,
                            pan = pan,
                            focus = centroid,
                            container = containerSize,
                            imageWidth = content.width,
                            imageHeight = content.height,
                        )
                        scale = nextScale
                        offset = nextOffset
                    }
                }
                .pointerInput(content) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Final)
                            if (event.changes.isNotEmpty() && event.changes.none { it.pressed }) {
                                val (settledScale, settledOffset) = settleImageTransform(scale, offset)
                                scale = settledScale
                                offset = settledOffset
                            }
                        }
                    }
                },
        ) {
            val layerModifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                }
            when (content) {
                is DecodedFullImage.Static -> Image(
                    bitmap = content.bitmap,
                    contentDescription = title,
                    contentScale = ContentScale.Fit,
                    modifier = layerModifier,
                )
                is DecodedFullImage.Animated -> AndroidView(
                    modifier = layerModifier,
                    factory = { ctx ->
                        ImageView(ctx).apply {
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            contentDescription = title
                            setImageDrawable(content.drawable)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && content.drawable is AnimatedImageDrawable) {
                                content.drawable.start()
                            }
                        }
                    },
                    update = { view ->
                        view.contentDescription = title
                        if (view.drawable !== content.drawable) {
                            view.setImageDrawable(content.drawable)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && content.drawable is AnimatedImageDrawable && !content.drawable.isRunning) {
                            content.drawable.start()
                        }
                    },
                    onRelease = { view ->
                        val drawable = view.drawable
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && drawable is AnimatedImageDrawable) {
                            drawable.stop()
                        }
                        view.setImageDrawable(null)
                    },
                )
            }
            if (showBar) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.48f))
                        .statusBarsPadding()
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.delivery_close), tint = Color.White)
                    }
                    Spacer(Modifier.weight(1f))
                    if (onSave != null) {
                        IconButton(onClick = onSave) {
                            Icon(Icons.Rounded.Download, contentDescription = stringResource(R.string.delivery_save_gallery), tint = Color.White)
                        }
                    }
                    if (onShare != null) {
                        IconButton(onClick = onShare) {
                            Icon(Icons.Rounded.Share, contentDescription = stringResource(R.string.delivery_share), tint = Color.White)
                        }
                    }
                    ImageViewerMore(onMore, extraImageActions)
                }
            }
            if (errorMessage != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(16.dp),
                ) {
                    Text(
                        text = errorMessage,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}
