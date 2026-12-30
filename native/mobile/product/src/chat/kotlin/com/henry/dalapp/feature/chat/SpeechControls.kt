package com.henry.dalapp.feature.chat

import com.henry.dalapp.R

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.henry.dalapp.speech.PlaybackPhase
import com.henry.dalapp.speech.PlaybackState
import com.henry.dalapp.speech.RecordingPhase
import com.henry.dalapp.speech.RecordingState
import com.henry.dalapp.speech.SpeechError
import com.henry.dalapp.ui.components.DalappIconButton
import kotlin.math.roundToLong
import androidx.activity.compose.BackHandler
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.speech.LocalAudio
import com.henry.dalapp.speech.PhoneAudio
import com.henry.dalapp.speech.SpeechDelivery
import com.henry.dalapp.storage.PrivateTurn
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun GroupEvent.spokenLine() = AgentMessage(id.toString(), MessageRole.ASSISTANT, text)
internal fun GroupEvent.speechDelivery(room: Long) = delivery?.let {
    SpeechDelivery(it, buildJsonObject { put("group", room) })
}
internal fun PrivateTurn.speechDelivery() = audience?.let { SpeechDelivery(checkNotNull(version), it) }

@Composable
internal fun PhoneAudio.capturing() = mic.recording.collectAsStateWithLifecycle().value.phase != RecordingPhase.IDLE

@Composable
internal fun ChatAudioControls(draft: EditorDraft) {
    val audio = LocalAudio.current
    val mic = audio.mic
    val player = audio.player
    val recording by mic.recording.collectAsStateWithLifecycle()
    val playback by player.playback.collectAsStateWithLifecycle()
    BackHandler(recording.phase != RecordingPhase.IDLE, onBack = mic::cancel)
    SpeechRecordingPanel(recording, mic::cancel, {
        if (audio.visible) mic.submit?.invoke { text ->
            if (audio.visible) draft.insert(text) else draft.error = R.string.composer_retry_voice_capture
        }
    })
    if (playback.sourceId?.startsWith(CLIP_PREFIX) != true || playback.sourceId == audio.offscreenClip)
        SpeechPlaybackControls(playback, player::pause, player::resume, player::seek, player::speed, player::stopPlayback)
}

private val playbackSpeeds = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

@Composable
internal fun SpeechPlaybackControls(
    state: PlaybackState,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onSeek: (Long) -> Unit,
    onSpeed: (Float) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.phase == PlaybackPhase.IDLE) return
    val status = when (state.phase) {
        PlaybackPhase.IDLE -> return
        PlaybackPhase.LOADING -> R.string.chat_speech_playback_loading
        PlaybackPhase.PLAYING -> R.string.chat_speech_playback_playing
        PlaybackPhase.PAUSED -> R.string.chat_speech_playback_paused
        PlaybackPhase.COMPLETED -> R.string.chat_speech_playback_completed
        PlaybackPhase.ERROR -> state.error.chatMessage(R.string.chat_speech_playback_error)
    }
    val loading = state.phase == PlaybackPhase.LOADING
    val playing = state.phase == PlaybackPhase.PLAYING
    val paused = state.phase == PlaybackPhase.PAUSED
    val ended = state.phase == PlaybackPhase.COMPLETED || state.phase == PlaybackPhase.ERROR
    val duration = state.durationMs.coerceAtLeast(0)
    val elapsed = state.positionMs.coerceAtLeast(0)
    var scrub by remember(state.sourceId, state.segmentIndex, duration) { mutableStateOf<Float?>(null) }
    val progress = scrub ?: if (duration > 0) elapsed.toFloat() / duration else 0f
    val elapsedLabel = speechClock(scrub?.let { (it * duration).roundToLong() } ?: elapsed)

    SpeechControlCard(modifier) {
        SpeechControlStatus(status, isError = state.phase == PlaybackPhase.ERROR)
        if (state.segmentCount > 1) {
            Text(
                stringResource(R.string.chat_speech_playback_segment, state.segmentIndex + 1, state.segmentCount),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (loading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        } else if (duration > 0 && state.phase != PlaybackPhase.ERROR) {
            val clock = stringResource(R.string.chat_speech_progress_time, elapsedLabel, speechClock(duration))
            val progressLabel = stringResource(
                if (state.segmentCount > 1) R.string.chat_speech_playback_progress_segment else R.string.chat_speech_progress,
            )
            if (playing || paused) {
                Slider(
                    value = progress.coerceIn(0f, 1f),
                    onValueChange = { scrub = it },
                    onValueChangeFinished = {
                        scrub?.let { onSeek((it * duration).roundToLong()) }
                        scrub = null
                    },
                    modifier = Modifier.fillMaxWidth().semantics {
                        contentDescription = progressLabel
                        stateDescription = clock
                    },
                )
            }
            Text(clock, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else if (playing || paused) {
            Text(elapsedLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (playing || paused) {
                DalappIconButton(
                    if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    stringResource(if (playing) R.string.chat_speech_pause else R.string.chat_speech_resume),
                    if (playing) onPause else onResume,
                    tint = MaterialTheme.colorScheme.primary,
                )
                SpeechSpeedMenu(state.speed, onSpeed)
            }
            DalappIconButton(
                if (ended) Icons.Rounded.Close else Icons.Rounded.Stop,
                stringResource(if (ended) R.string.chat_speech_dismiss else R.string.chat_speech_stop),
                onStop,
            )
        }
    }
}

@Composable
private fun SpeechSpeedMenu(currentSpeed: Float, onSpeed: (Float) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val speedLabel = stringResource(R.string.chat_speech_speed)
    val numberFormat = java.text.NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 }
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = Modifier.semantics { contentDescription = speedLabel },
        ) {
            Text(stringResource(R.string.chat_speech_speed_value, numberFormat.format(currentSpeed)))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            playbackSpeeds.forEach { speed ->
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_speech_speed_value, numberFormat.format(speed))) },
                    onClick = {
                        expanded = false
                        onSpeed(speed)
                    },
                    modifier = Modifier.semantics { selected = speed == currentSpeed },
                )
            }
        }
    }
}

@Composable
internal fun SpeechRecordingPanel(
    state: RecordingState,
    onCancel: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.phase == RecordingPhase.IDLE && state.error == null) return
    val idleWithError = state.phase == RecordingPhase.IDLE
    val title = when (state.phase) {
        RecordingPhase.IDLE -> state.error.chatMessage(R.string.chat_speech_recording_error)
        RecordingPhase.STARTING -> R.string.chat_speech_record_starting
        RecordingPhase.RECORDING -> R.string.chat_speech_recording
        RecordingPhase.CAPTURED -> R.string.chat_speech_captured
        RecordingPhase.TRANSCRIBING -> R.string.chat_speech_transcribing
    }
    SpeechControlCard(modifier) {
        SpeechControlStatus(title, isError = idleWithError)
        when (state.phase) {
            RecordingPhase.RECORDING -> {
                Text(speechClock(state.elapsedMs), style = MaterialTheme.typography.titleMedium)
                SpeechLevelMeter(state.level)
            }
            RecordingPhase.STARTING, RecordingPhase.TRANSCRIBING -> {
                CircularProgressIndicator(modifier = Modifier.padding(4.dp).size(24.dp), strokeWidth = 3.dp)
            }
            RecordingPhase.CAPTURED -> Text(speechClock(state.elapsedMs), style = MaterialTheme.typography.titleMedium)
            RecordingPhase.IDLE -> Unit
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            if (state.phase == RecordingPhase.CAPTURED) {
                FilledTonalButton(onClick = onStop) { Text(stringResource(R.string.chat_speech_submit_recording)) }
            } else if (state.phase == RecordingPhase.RECORDING) {
                FilledTonalButton(onClick = onStop) { Text(stringResource(R.string.chat_speech_transcribe)) }
            }
            TextButton(onClick = onCancel) {
                Text(stringResource(if (idleWithError) R.string.chat_speech_dismiss_recording else R.string.chat_speech_cancel))
            }
        }
    }
}

@Composable
private fun SpeechControlCard(modifier: Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            content()
        }
    }
}

@Composable
private fun SpeechControlStatus(status: Int, isError: Boolean) {
    Text(
        stringResource(status),
        style = MaterialTheme.typography.titleSmall,
        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun SpeechLevelMeter(level: Float) {
    val active = MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.surfaceVariant
    Canvas(Modifier.fillMaxWidth().padding(vertical = 8.dp).height(8.dp)) {
        val count = 24
        val width = size.width / (count * 1.7f - 0.7f)
        val activeCount = (level.coerceIn(0f, 1f) * count).roundToLong()
        repeat(count) { index ->
            drawRoundRect(
                color = if (index < activeCount) active else track,
                topLeft = androidx.compose.ui.geometry.Offset(index * width * 1.7f, 0f),
                size = androidx.compose.ui.geometry.Size(width, size.height),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(width / 2),
            )
        }
    }
}

private fun SpeechError?.chatMessage(fallback: Int): Int = when (this) {
    SpeechError.WRONG_VOICE -> R.string.chat_read_voice_channel
    SpeechError.NOT_CONFIGURED -> R.string.speech_settings_error_config
    SpeechError.INVALID_ENDPOINT -> R.string.chat_speech_error_endpoint
    SpeechError.INVALID_CREDENTIALS -> R.string.chat_speech_error_credentials
    SpeechError.NETWORK -> R.string.chat_speech_error_network
    SpeechError.AUDIO_FOCUS -> R.string.chat_speech_error_audio_focus
    SpeechError.PERMISSION_DENIED -> R.string.chat_speech_error_mic_permission
    SpeechError.MICROPHONE_UNAVAILABLE -> R.string.chat_speech_error_mic_unavailable
    SpeechError.NO_AUDIO -> if (fallback == R.string.chat_speech_recording_error) R.string.chat_speech_error_no_recording else fallback
    else -> fallback
}

@Composable
internal fun speechClock(milliseconds: Long): String {
    val seconds = milliseconds.coerceAtLeast(0) / 1000
    return stringResource(R.string.chat_speech_time, seconds / 60, seconds % 60)
}
