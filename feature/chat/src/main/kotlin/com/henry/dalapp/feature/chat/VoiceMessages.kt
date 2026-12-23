package com.henry.dalapp.feature.chat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.speech.PlaybackPhase
import com.henry.dalapp.speech.PlaybackState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal typealias ChatMediaLoader = suspend (MessageAttachment) -> File

internal val LocalVoiceMessages = staticCompositionLocalOf<VoiceMessages?> { null }
internal val LocalHostedMedia = staticCompositionLocalOf<ChatMediaLoader?> { null }
internal val PlaybackPhase.holdsPlayback: Boolean
    get() = this == PlaybackPhase.LOADING || this == PlaybackPhase.PLAYING || this == PlaybackPhase.PAUSED

/** One inline player per visible chat, shared by rows and dialogs. */
@Composable
fun ChatMediaHost(speech: ChatSpeech, active: Boolean = true, content: @Composable () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val player = remember(context, scope, speech) { VoiceMessages(context, scope, speech.audio::beforeVoice) }
    if (active) LifecycleStartEffect(player) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) player.pause()
            }
        }
        ContextCompat.registerReceiver(context, receiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        speech.audio.enter(player.output)
        onStopOrDispose {
            context.unregisterReceiver(receiver)
            speech.audio.leave(player.output)
        }
    }
    CompositionLocalProvider(LocalVoiceMessages provides player.takeIf { active }, content = content)
}

internal suspend fun localMediaFile(attachment: MessageAttachment): File = withContext(Dispatchers.IO) {
    if (attachment.localPath.isBlank()) throw IOException()
    File(attachment.localPath).takeIf { it.isFile && it.canRead() } ?: throw IOException()
}

internal class VoiceMessages(context: Context, private val scope: CoroutineScope, private val beforePlay: (ChatVoiceOutput) -> Boolean) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private var focus: AudioFocusRequest? = null
    private var player: MediaPlayer? = null
    private var loading: Job? = null
    private var ticker: Job? = null
    var state by mutableStateOf(PlaybackState())
        private set
    private var source: MessageAttachment? = null
    private var sourceLoader: ChatMediaLoader? = null
    fun stateFor(attachment: MessageAttachment, load: ChatMediaLoader): PlaybackState? =
        state.takeIf { source == attachment && sourceLoader == load }
    val output = ChatVoiceOutput({ state.phase.holdsPlayback }, ::stop)

    fun toggle(attachment: MessageAttachment, load: ChatMediaLoader) {
        if (source == attachment && sourceLoader == load) when (state.phase) {
            PlaybackPhase.PLAYING -> { pause(); return }
            PlaybackPhase.PAUSED -> { if (beforePlay(output)) start(); return }
            PlaybackPhase.LOADING -> { stop(); return }
            else -> Unit
        }
        if (!beforePlay(output)) return
        stop()
        source = attachment
        sourceLoader = load
        state = PlaybackState(PlaybackPhase.LOADING, attachment.id)
        loading = scope.launch {
            try {
                val file = load(attachment)
                currentCoroutineContext().ensureActive()
                val next = MediaPlayer()
                player = next
                next.setAudioAttributes(attributes)
                next.setDataSource(file.absolutePath)
                next.setOnPreparedListener { media ->
                    if (player === media) guarded {
                        state = state.copy(durationMs = media.duration.coerceAtLeast(0).toLong())
                        start()
                    }
                }
                next.setOnCompletionListener { media ->
                    if (player === media) {
                        val activeSource = source
                        val activeLoader = sourceLoader
                        val done = state.copy(phase = PlaybackPhase.COMPLETED, positionMs = state.durationMs)
                        stop()
                        source = activeSource
                        sourceLoader = activeLoader
                        state = done
                    }
                }
                next.setOnErrorListener { media, _, _ ->
                    if (player === media) fail()
                    true
                }
                next.prepareAsync()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                fail()
            }
        }
    }

    fun pause() {
        if (state.phase != PlaybackPhase.PLAYING) return
        guarded {
            ticker?.cancel()
            player?.let {
                it.pause()
                state = state.copy(phase = PlaybackPhase.PAUSED, positionMs = it.currentPosition.toLong())
            }
            abandonFocus()
        }
    }

    fun seekTo(attachment: MessageAttachment, load: ChatMediaLoader, milliseconds: Long) = guarded {
        if (source != attachment || sourceLoader != load) return@guarded
        if (state.phase != PlaybackPhase.PAUSED && state.phase != PlaybackPhase.PLAYING) return@guarded
        val position = milliseconds.coerceIn(0L, (state.durationMs - 1L).coerceAtLeast(0L))
        player?.seekTo(position, MediaPlayer.SEEK_CLOSEST)
        state = state.copy(positionMs = position)
    }

    fun stop() {
        loading?.cancel()
        loading = null
        ticker?.cancel()
        ticker = null
        val previous = player
        player = null
        previous?.release()
        abandonFocus()
        source = null
        sourceLoader = null
        state = PlaybackState()
    }

    private fun start() = guarded {
        val active = player ?: return@guarded
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes).setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener { change -> if (change < 0 && player === active) pause() }
            .build()
        if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            fail()
            return@guarded
        }
        focus = request
        active.start()
        state = state.copy(phase = PlaybackPhase.PLAYING)
        ticker = scope.launch {
            while (player === active && state.phase == PlaybackPhase.PLAYING) {
                guarded { state = state.copy(positionMs = active.currentPosition.toLong()) }
                delay(150L)
            }
        }
    }

    private fun abandonFocus() {
        focus?.let { manager.abandonAudioFocusRequest(it) }
        focus = null
    }

    private inline fun guarded(action: () -> Unit) {
        try { action() } catch (_: Exception) { fail() }
    }

    private fun fail() {
        val activeSource = source
        val activeLoader = sourceLoader
        val id = state.sourceId
        stop()
        source = activeSource
        sourceLoader = activeLoader
        state = PlaybackState(PlaybackPhase.ERROR, id)
    }
}
