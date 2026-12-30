package com.henry.dalapp.feature.chat

import android.text.format.Formatter
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.R
import com.henry.dalapp.speech.*
import com.henry.dalapp.ui.components.FileDelivery
import com.henry.dalapp.ui.components.FileDeliveryDialog

internal const val CLIP_PREFIX = "recording:"

private val bars = floatArrayOf(.4f, .6f, .92f, .52f, .76f, .32f, .64f, .88f, .48f, .62f)

@Composable
private fun ClipWave(modifier: Modifier, active: Boolean, duration: Long, progress: Float,
                     scrub: (Float?) -> Unit, jump: (Long) -> Unit) {
    val palette = MaterialTheme.colorScheme
    val currentJump by rememberUpdatedState(jump)
    val currentScrub by rememberUpdatedState(scrub)
    LaunchedEffect(active) { if (!active) currentScrub(null) }
    Canvas(modifier.pointerInput(active, duration) {
        if (!active || duration <= 0) return@pointerInput
        var fraction = 0f
        fun move(x: Float) {
            fraction = (x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
            currentScrub(fraction)
        }
        detectHorizontalDragGestures(
            onDragStart = { move(it.x) },
            onDragCancel = { currentScrub(null) },
            onDragEnd = { currentJump((duration * fraction).toLong()); currentScrub(null) },
        ) { change, _ -> change.consume(); move(change.position.x) }
    }) {
        val count = (size.width / 5.dp.toPx()).toInt().coerceAtLeast(1)
        for (n in 0 until count) {
            val x = size.width * (n + .5f) / count
            val half = size.height * bars[n % bars.size] * .42f
            drawLine(if (x <= progress * size.width) palette.primary else palette.onSurfaceVariant.copy(alpha = .55f),
                Offset(x, center.y - half), Offset(x, center.y + half), 2.5.dp.toPx(), StrokeCap.Round)
        }
    }
}

@Composable
internal fun VoicePill(file: String, path: String, size: Long, transcript: String?, load: suspend () -> ByteArray) = key(file) {
    val audio = LocalAudio.current
    val player = audio.player
    val context = LocalContext.current
    val source = CLIP_PREFIX + file
    val playback by player.playback.collectAsStateWithLifecycle()
    val clip = playback.takeIf { it.sourceId == source }
    val playing = clip?.phase == PlaybackPhase.PLAYING
    val paused = clip?.phase == PlaybackPhase.PAUSED
    val loading = clip?.phase == PlaybackPhase.LOADING
    var duration by remember { mutableLongStateOf(0L) }
    var popup by remember { mutableStateOf(false) }
    var showText by remember { mutableStateOf(false) }
    var export by remember { mutableStateOf(false) }
    var seek by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(clip?.durationMs) { clip?.durationMs?.takeIf { it > 0L }?.let { duration = it } }
    // Scrolling a row out of the lazy list must not cut off a playing clip.
    // Its transport moves to the dock until the bubble becomes visible again.
    DisposableEffect(audio, source) {
        if (audio.offscreenClip == source) audio.offscreenClip = null
        onDispose { if (player.active == source) audio.offscreenClip = source }
    }
    val progress = seek ?: if ((playing || paused) && duration > 0L)
        ((clip?.positionMs ?: 0L).toFloat() / duration).coerceIn(0f, 1f) else 0f
    val caption = if (duration > 0) speechClock(seek?.let { (duration * it).toLong() }
        ?: clip?.positionMs?.takeIf { playing || paused } ?: duration)
        else Formatter.formatShortFileSize(context, size)
    val label = when {
        playing -> R.string.chat_media_pause
        paused -> R.string.chat_media_resume
        loading -> R.string.chat_speech_cancel
        else -> R.string.chat_media_play
    }
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box {
            Surface(shape = CircleShape, color = colors.surfaceContainerHigh) {
                Row(Modifier.width((178 + (duration / 1000).coerceAtMost(40).toInt() * 2).dp)
                    .combinedClickable(
                        enabled = !audio.capturing(), role = Role.Button,
                        onClickLabel = stringResource(label),
                        onLongClickLabel = stringResource(R.string.chat_media_save_share),
                        onClick = { if (audio.visible && !audio.busy) player.toggleClip(source, load) },
                        onLongClick = { popup = true },
                    ).padding(horizontal = 14.dp).heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, stringResource(R.string.chat_media_voice))
                    ClipWave(Modifier.weight(1f).height(32.dp), playing || paused, duration, progress,
                        { seek = it }, { if (player.active == source) player.seek(it) })
                    Text(caption, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                }
            }
            DropdownMenu(popup, { popup = false }) {
                if (transcript != null) DropdownMenuItem(text = {
                    Text(stringResource(if (showText) R.string.chat_media_hide_text else R.string.chat_media_show_text))
                }, onClick = { popup = false; showText = !showText })
                DropdownMenuItem(text = { Text(stringResource(R.string.chat_media_save_share)) },
                    onClick = { popup = false; export = true })
            }
        }
        if (clip?.phase == PlaybackPhase.ERROR) Text(stringResource(R.string.chat_media_error), color = colors.error)
        if (showText && transcript != null) SelectionContainer { Text(transcript) }
    }
    if (export) FileDeliveryDialog(path.substringAfterLast('/'), {
        FileDelivery.stage(context, path) { it.write(load()) }
    }) { export = false }
}
