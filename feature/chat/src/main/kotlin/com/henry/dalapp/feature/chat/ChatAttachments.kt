package com.henry.dalapp.feature.chat

import android.media.MediaMetadataRetriever
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.hostedAttachmentExtension
import com.henry.dalapp.speech.PlaybackPhase
import com.henry.dalapp.ui.components.AttachmentFileChip
import com.henry.dalapp.ui.components.FileDelivery
import com.henry.dalapp.ui.components.FileDeliveryDialog
import com.henry.dalapp.ui.components.MessageAttachmentsView
import com.henry.dalapp.ui.components.OpenableAttachmentChip
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin

internal const val HOSTED_VOICE_PREFETCH_MAX_BYTES = 2L * 1024L * 1024L
private const val VOICE_PILL_MIN_WIDTH_DP = 156f
private const val VOICE_PILL_MAX_WIDTH_DP = 248f

internal val MessageAttachment.isVoiceMessage: Boolean
    get() = kind == AttachmentKind.BINARY && (mimeType == "audio/mpeg" || mimeType == "audio/wav")

/** Only valid descriptors without a local file can be resolved by the hosted attachment loader. */
internal val MessageAttachment.isHostedMedia: Boolean
    get() = hostedAttachmentExtension() != null

internal fun formatVoiceDuration(durationMs: Long): String {
    val seconds = ((durationMs + 500L) / 1000L).coerceAtLeast(1L)
    return if (seconds < 60L) {
        "${seconds}\""
    } else {
        "${seconds / 60L}'${(seconds % 60L).toString().padStart(2, '0')}\""
    }
}

internal fun formatCompactAudioSize(sizeBytes: Long): String = when {
    sizeBytes <= 0L -> ""
    sizeBytes < 1024L -> "${sizeBytes} B"
    sizeBytes < 1024L * 1024L -> "${((sizeBytes + 512L) / 1024L).coerceAtLeast(1L)} KB"
    else -> String.format(Locale.US, "%.1f MB", sizeBytes / (1024.0 * 1024.0))
}

internal fun voiceCaption(durationMs: Long, scrubPositionMs: Long?, sizeBytes: Long): String = when {
    scrubPositionMs != null && durationMs > 0L -> formatVoiceDuration(scrubPositionMs)
    durationMs > 0L -> formatVoiceDuration(durationMs)
    sizeBytes > 0L -> formatCompactAudioSize(sizeBytes)
    else -> ""
}

internal fun voiceScrubFraction(xPx: Float, widthPx: Int): Float =
    if (widthPx <= 0) 0f else (xPx / widthPx.toFloat()).coerceIn(0f, 1f)

internal fun voiceScrubPositionMs(fraction: Float, durationMs: Long): Long =
    if (durationMs <= 0L) 0L else (fraction.coerceIn(0f, 1f) * durationMs).toLong().coerceIn(0L, durationMs)

/** Proportional pill width: compact when unknown or 1s, growing smoothly up to 60s. */
internal fun voicePillWidthDp(durationMs: Long): Float {
    if (durationMs <= 0L) return VOICE_PILL_MIN_WIDTH_DP
    val seconds = ((durationMs + 500L) / 1000L).coerceIn(1L, 60L)
    return VOICE_PILL_MIN_WIDTH_DP + ((seconds - 1L).toFloat() / 59f) * (VOICE_PILL_MAX_WIDTH_DP - VOICE_PILL_MIN_WIDTH_DP)
}

internal fun voiceDurationCacheKey(attachment: MessageAttachment): String =
    if (attachment.localPath.isNotBlank()) "local:${attachment.localPath}:${attachment.sizeBytes}"
    else "hosted:${attachment.id}:${attachment.sizeBytes}"

internal fun shouldPrefetchHostedVoiceDuration(attachment: MessageAttachment): Boolean =
    attachment.isHostedMedia && attachment.isVoiceMessage &&
        (attachment.transcript.isNotBlank() || attachment.sizeBytes in 1L..HOSTED_VOICE_PREFETCH_MAX_BYTES)

internal class VoiceDurationCache(private val maxEntries: Int = 256) {
    private val map = object : LinkedHashMap<String, Long>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > maxEntries
    }

    @Synchronized
    fun get(key: String): Long? = map[key]

    @Synchronized
    fun put(key: String, durationMs: Long) {
        if (durationMs > 0L) map[key] = durationMs
    }
}

internal val voiceDurationCache = VoiceDurationCache()
private val hostedVoicePrefetch = Semaphore(1)

private suspend fun probeLocalAudioDurationMs(path: String): Long? = withContext(Dispatchers.IO) {
    if (path.isBlank() || !File(path).isFile) return@withContext null
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(path)
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0L }
    } catch (_: Exception) {
        null
    } finally {
        try {
            retriever.release()
        } catch (_: Exception) {
            Unit
        }
    }
}

@Composable
internal fun ChatAttachments(
    attachments: List<MessageAttachment>,
    alignEnd: Boolean = false,
    onSaveImage: ((MessageAttachment) -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    showFileActions: Boolean = false,
    received: Boolean = true,
    preferredFriendPhotoTarget: String? = null,
) {
    if (attachments.isEmpty()) return
    val hostedLoader = LocalHostedMedia.current
    val player = LocalVoiceMessages.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start) {
        for (attachment in attachments) key(attachment.id) {
            val hosted = attachment.isHostedMedia
            val loader = if (hosted) hostedLoader else ::localMediaFile
            when {
                loader == null -> AttachmentFileChip(
                    attachment = attachment,
                    modifier = if (onLongClick != null) {
                        Modifier.clip(RoundedCornerShape(12.dp)).combinedClickable(onClick = {}, onLongClick = onLongClick)
                    } else Modifier,
                )
                attachment.isVoiceMessage && player != null ->
                    VoiceBubble(attachment, player, loader, alignEnd, onLongClick)
                attachment.kind == AttachmentKind.IMAGE -> {
                    val actions = friendPhotoActions(received, preferredFriendPhotoTarget) { loader(attachment) }
                    if (hosted) HostedImage(attachment, loader, alignEnd, onSaveImage, onLongClick, actions)
                    else MessageAttachmentsView(listOf(attachment), alignEnd, onSaveImage, onLongClick, extraImageActions = actions)
                }
                hosted || showFileActions ->
                    OpenableAttachmentChip(attachment, loadFile = { loader(attachment) }, onLongClick = onLongClick,
                        showFileActions = showFileActions)
                else ->
                    MessageAttachmentsView(listOf(attachment), alignEnd, onSaveImage, onLongClick)
            }
        }
    }
}

@Composable
private fun HostedImage(
    attachment: MessageAttachment,
    loader: ChatMediaLoader,
    alignEnd: Boolean,
    onSaveImage: ((MessageAttachment) -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    extraImageActions: (@Composable (dismiss: () -> Unit) -> Unit)? = null,
) = key(loader) {
    var attempt by remember(attachment.id) { mutableStateOf(0) }
    val result by produceState<Result<File>?>(null, attachment, attempt) {
        value = null
        value = try { Result.success(loader(attachment)) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
    }
    val file = result?.getOrNull()
    if (file != null) {
        MessageAttachmentsView(
            attachments = listOf(attachment.copy(localPath = file.absolutePath)),
            alignEnd = alignEnd,
            onSaveImage = onSaveImage,
            onLongClick = onLongClick,
            resolveFile = { loader(attachment) },
            extraImageActions = extraImageActions,
        )
    } else if (result == null) {
        Text(
            stringResource(R.string.chat_media_loading),
            style = MaterialTheme.typography.labelMedium,
            modifier = if (onLongClick != null) Modifier.combinedClickable(onClick = {}, onLongClick = onLongClick) else Modifier,
        )
    } else {
        val retryShape = RoundedCornerShape(12.dp)
        Surface(
            shape = retryShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .clip(retryShape)
                .combinedClickable(
                    role = Role.Button,
                    onClick = { attempt++ },
                    onLongClick = onLongClick,
                ),
        ) {
            Text(
                stringResource(R.string.chat_media_retry),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}

private val VoiceBarHeights = floatArrayOf(0.34f, 0.72f, 0.50f, 0.94f, 0.60f, 0.86f, 0.44f, 0.90f, 0.56f, 0.76f, 0.38f)

@Composable
private fun VoiceBubble(
    attachment: MessageAttachment,
    player: VoiceMessages,
    load: ChatMediaLoader,
    alignEnd: Boolean,
    onLongClick: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state = player.stateFor(attachment, load)
    val phase = state?.phase
    val cacheKey = remember(attachment.id, attachment.localPath, attachment.sizeBytes) { voiceDurationCacheKey(attachment) }
    var transcript by rememberSaveable(attachment.id) { mutableStateOf(false) }
    var menuOpen by remember(attachment.id) { mutableStateOf(false) }
    var delivering by remember(attachment.id) { mutableStateOf(false) }
    var knownDuration by remember(cacheKey) { mutableLongStateOf(voiceDurationCache.get(cacheKey) ?: 0L) }

    LaunchedEffect(cacheKey, attachment, load, lifecycle) {
        val cached = voiceDurationCache.get(cacheKey)
        if (cached != null) {
            knownDuration = cached
            return@LaunchedEffect
        }
        if (attachment.localPath.isNotBlank()) {
            val probed = probeLocalAudioDurationMs(attachment.localPath)
            if (probed != null) {
                voiceDurationCache.put(cacheKey, probed)
                knownDuration = probed
            }
        } else if (shouldPrefetchHostedVoiceDuration(attachment)) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (voiceDurationCache.get(cacheKey) != null) {
                    knownDuration = voiceDurationCache.get(cacheKey) ?: 0L
                    return@repeatOnLifecycle
                }
                // Yield to user-initiated playback loading so background prefetch never competes for bandwidth.
                snapshotFlow { player.state.phase != PlaybackPhase.LOADING }.first { it }
                val probed = try {
                    hostedVoicePrefetch.withPermit {
                        snapshotFlow { player.state.phase != PlaybackPhase.LOADING }.first { it }
                        voiceDurationCache.get(cacheKey) ?: run {
                            val file = load(attachment)
                            probeLocalAudioDurationMs(file.absolutePath)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (probed != null) {
                    voiceDurationCache.put(cacheKey, probed)
                    knownDuration = probed
                }
            }
        }
    }

    LaunchedEffect(cacheKey, state?.durationMs) {
        val live = state?.durationMs?.takeIf { it > 0L } ?: return@LaunchedEffect
        voiceDurationCache.put(cacheKey, live)
        knownDuration = live
    }

    val playing = phase == PlaybackPhase.PLAYING
    val paused = phase == PlaybackPhase.PAUSED
    val loading = phase == PlaybackPhase.LOADING
    val active = playing || paused
    val duration = state?.durationMs?.takeIf { it > 0L } ?: knownDuration
    val position = state?.positionMs ?: 0L
    var scrubFraction by remember(attachment.id, load) { mutableStateOf<Float?>(null) }
    LaunchedEffect(active, duration) {
        if (!active || duration <= 0L) scrubFraction = null
    }
    val scrubPositionMs = scrubFraction?.let { voiceScrubPositionMs(it, duration) }
    val progress = when {
        scrubFraction != null -> scrubFraction!!
        active && duration > 0L -> (position.toFloat() / duration).coerceIn(0f, 1f)
        else -> 0f
    }
    val captionText = voiceCaption(duration, scrubPositionMs, attachment.sizeBytes)
    val pillWidth = voicePillWidthDp(duration).dp
    val waveWidth = (pillWidth - 108.dp).coerceAtLeast(52.dp)
    val colors = MaterialTheme.colorScheme
    val action = when (phase) {
        PlaybackPhase.PLAYING -> R.string.chat_media_pause
        PlaybackPhase.PAUSED -> R.string.chat_media_resume
        PlaybackPhase.LOADING -> R.string.chat_speech_cancel
        else -> R.string.chat_media_play
    }
    val voiceLabel = stringResource(R.string.chat_media_voice)
    val a11yDesc = if (captionText.isNotEmpty()) "$voiceLabel $captionText" else voiceLabel
    val a11yState = if (active && duration > 0L) {
        "${speechClock(scrubPositionMs ?: position)} / ${speechClock(duration)}"
    } else null
    val hasTranscript = attachment.transcript.isNotBlank()

    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start,
    ) {
        Box {
            val shape = RoundedCornerShape(20.dp)
            Surface(
                shape = shape,
                color = if (alignEnd) colors.surfaceContainerHighest else colors.surfaceContainerHigh,
                modifier = Modifier
                    .widthIn(min = pillWidth, max = 264.dp)
                    .clip(shape)
                    .combinedClickable(
                        role = Role.Button,
                        onClickLabel = stringResource(action),
                        onLongClickLabel = stringResource(R.string.chat_media_save_share),
                        onClick = { player.toggle(attachment, load) },
                        onLongClick = { menuOpen = true },
                    )
                    .semantics {
                        contentDescription = a11yDesc
                        if (a11yState != null) stateDescription = a11yState
                    },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(colors.onSurface.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        when {
                            loading -> CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = colors.onSurface,
                            )
                            playing -> Icon(
                                Icons.Rounded.Pause,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = colors.onSurface,
                            )
                            else -> Icon(
                                Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = colors.onSurface,
                            )
                        }
                    }
                    var waveWidthPx by remember { mutableIntStateOf(0) }
                    val canScrub = active && duration > 0L
                    val waveModifier = Modifier
                        .width(waveWidth)
                        .height(28.dp)
                        .onSizeChanged { waveWidthPx = it.width }
                        .then(
                            if (canScrub) {
                                Modifier.pointerInput(attachment.id, load, duration, waveWidthPx) {
                                    var dragX = 0f
                                    detectHorizontalDragGestures(
                                        onDragStart = { start ->
                                            dragX = start.x
                                            scrubFraction = voiceScrubFraction(dragX, waveWidthPx)
                                        },
                                        onHorizontalDrag = { change, dragAmount ->
                                            change.consume()
                                            dragX = (dragX + dragAmount).coerceIn(0f, waveWidthPx.toFloat())
                                            scrubFraction = voiceScrubFraction(dragX, waveWidthPx)
                                        },
                                        onDragEnd = {
                                            val target = scrubFraction
                                            scrubFraction = null
                                            if (target != null) {
                                                player.seekTo(attachment, load, voiceScrubPositionMs(target, duration))
                                            }
                                        },
                                        onDragCancel = { scrubFraction = null },
                                    )
                                }
                            } else Modifier,
                        )
                    Box(modifier = waveModifier, contentAlignment = Alignment.Center) {
                        VoiceWaveform(
                            progress = progress,
                            playing = playing,
                            active = active,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (captionText.isNotEmpty()) {
                        Text(
                            captionText,
                            style = MaterialTheme.typography.titleSmall,
                            color = colors.onSurface,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (hasTranscript) {
                    DropdownMenuItem(
                        text = { Text(stringResource(if (transcript) R.string.chat_media_hide_text else R.string.chat_media_show_text)) },
                        onClick = {
                            menuOpen = false
                            transcript = !transcript
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_media_save_share)) },
                    onClick = {
                        menuOpen = false
                        delivering = true
                    },
                )
                if (onLongClick != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_message_actions)) },
                        onClick = {
                            menuOpen = false
                            onLongClick()
                        },
                    )
                }
            }
        }
        if (phase == PlaybackPhase.ERROR) {
            Text(
                stringResource(R.string.chat_media_error),
                color = colors.error,
                style = MaterialTheme.typography.labelSmall,
            )
        }
        if (transcript && hasTranscript) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = colors.surfaceContainerLow,
                modifier = Modifier.widthIn(max = 260.dp),
            ) {
                SelectionContainer {
                    Text(
                        attachment.transcript,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
    if (delivering) {
        FileDeliveryDialog(
            name = attachment.name,
            load = {
                val source = load(attachment)
                FileDelivery.stage(context, attachment.name, attachment.mimeType) { output ->
                    source.inputStream().use { FileDelivery.copy(it, output) }
                }
            },
            onDismiss = { delivering = false },
        )
    }
}

@Composable
private fun VoiceWaveform(
    progress: Float,
    playing: Boolean,
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val phase = if (playing) {
        val transition = rememberInfiniteTransition(label = "voiceWave")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
            label = "voicePhase",
        ).value
    } else 0f
    Row(
        modifier = modifier.height(20.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VoiceBarHeights.forEachIndexed { index, base ->
            val fraction = if (playing) {
                val wave = 0.65f + 0.35f * sin((phase + index * 0.85f).toDouble()).toFloat()
                (base * wave).coerceIn(0.28f, 1f)
            } else {
                base
            }
            val barPosition = (index + 1).toFloat() / VoiceBarHeights.size
            val tint = when {
                !active -> colors.onSurface
                progress >= barPosition - (0.5f / VoiceBarHeights.size) -> colors.primary
                else -> colors.onSurface.copy(alpha = 0.32f)
            }
            Box(
                modifier = Modifier
                    .width(2.5.dp)
                    .height(20.dp * fraction)
                    .clip(CircleShape)
                    .background(tint),
            )
        }
    }
}
