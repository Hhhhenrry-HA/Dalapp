package com.henry.dalapp.speech

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.media.*
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import com.henry.dalapp.agent.AgentMessage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.min

internal enum class PlaybackPhase { IDLE, LOADING, PLAYING, PAUSED, COMPLETED, ERROR }

internal data class PlaybackState(
    val sourceId: String? = null, val phase: PlaybackPhase = PlaybackPhase.IDLE,
    val error: SpeechError? = null, val speed: Float = 1f, val positionMs: Long = 0,
    val durationMs: Long = 0, val segmentIndex: Int = 0, val segmentCount: Int = 0,
)

private class MediaBytes(private val bytes: ByteArray) : MediaDataSource() {
    override fun getSize() = bytes.size.toLong()
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position < 0 || position >= bytes.size) return -1
        val count = min(size, bytes.size - position.toInt())
        bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
        return count
    }
    override fun close() = Unit
}

/** One audio focus lease and one player per visible page. No disk copies. */
internal class PhonePlayback(
    private val app: Context, private val scope: CoroutineScope, val binding: VoiceBinding,
    private val canRead: () -> Boolean,
) {
    private val state = MutableStateFlow(PlaybackState())
    val playback = state.asStateFlow()
    var active by mutableStateOf<String?>(null)
        private set
    private val manager = app.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .setUsage(AudioAttributes.USAGE_MEDIA).build()
    private var focus: AudioFocusRequest? = null
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) interrupt()
        }
    }
    private var watching = false
    private data class Queued(val line: AgentMessage, val author: String, val delivery: SpeechDelivery?)
    private val pending = ArrayDeque<Queued>()
    private var automatic = false
    private var task: Job? = null
    private var audio: MediaPlayer? = null
    private var system: TextToSpeech? = null
    private var utterance = 0L
    private var systemText = ""
    private var start = 0
    private var spoken = 0
    private var baseRate = 1f
    private val main = Handler(Looper.getMainLooper())
    private var completed = CompletableDeferred<Unit>()

    suspend fun searchFishVoices(query: FishVoiceQuery, page: Int, config: VoiceFields) =
        binding.directory(query, page, config)

    fun play(message: AgentMessage, assistant: String?, delivery: SpeechDelivery?) {
        if (active == message.id) stopPlayback()
        else start(message.content, message.id, assistant = assistant, delivery = delivery)
    }

    fun speak(text: String, source: String, fields: VoiceFields, provider: TtsProvider = TtsProvider.FISH_AUDIO, rate: Float = 1f) =
        start(text, source, fields, provider, rate)

    fun readNew(message: AgentMessage, assistant: String, delivery: SpeechDelivery?) {
        if (active == null) start(message.content, message.id, auto = true, assistant = assistant, delivery = delivery)
        else if (automatic && active != message.id && pending.none { it.line.id == message.id })
            pending.addLast(Queued(message, assistant, delivery))
    }

    private fun start(text: String, id: String, preview: VoiceFields? = null,
                      chosen: TtsProvider? = null, rate: Float = 1f, auto: Boolean = false, assistant: String? = null,
                      delivery: SpeechDelivery? = null): Boolean {
        if (text.isBlank() && delivery == null) return false
        return launchPlayback(id, auto) {
            val selected = if (preview == null) binding.playback(assistant, auto) ?: return@launchPlayback else null
            val provider = chosen ?: checkNotNull(selected).output
            if (provider == TtsProvider.DISABLED) throw SpeechException(SpeechError.NOT_CONFIGURED)
            val revision = selected?.revision ?: binding.version()
            baseRate = selected?.rate ?: rate
            val limit = if (provider == TtsProvider.SYSTEM) TextToSpeech.getMaxSpeechInputLength() else null
            val parts = binding.segments(text, limit, assistant, delivery)
            if (parts.isEmpty() || (auto && !canRead())) return@launchPlayback
            acquireFocus()
            state.value = PlaybackState(id, PlaybackPhase.LOADING, segmentCount = parts.size)
            if (provider == TtsProvider.SYSTEM) prepareSystem()
            for ((index, line) in parts.withIndex()) {
                ensureActive()
                if (auto && !canRead()) return@launchPlayback
                completed = CompletableDeferred()
                state.value = state.value.copy(phase = PlaybackPhase.LOADING, segmentIndex = index, positionMs = 0, durationMs = 0)
                if (provider == TtsProvider.SYSTEM) {
                    spoken = 0
                    systemText = line
                    resumeSystem()
                } else {
                    val bytes = binding.synthesize(line, revision, preview, provider, assistant, selected?.speaker, delivery)
                    ensureActive()
                    if (auto && !canRead()) return@launchPlayback
                    playBytes(bytes)
                }
                awaitClip()
            }
        }
    }

    fun listen(id: String, bytes: ByteArray) {
        if (active == id) return stopPlayback()
        recording(id) { bytes }
    }

    fun toggleClip(id: String, load: suspend () -> ByteArray) {
        if (active != id) recording(id, load)
        else when (state.value.phase) {
            PlaybackPhase.PLAYING -> pause()
            PlaybackPhase.PAUSED -> resume()
            else -> stopPlayback()
        }
    }

    private fun recording(id: String, load: suspend () -> ByteArray) {
        launchPlayback(id) {
            state.value = PlaybackState(id, PlaybackPhase.LOADING, segmentCount = 1)
            val bytes = load()
            ensureActive()
            acquireFocus()
            completed = CompletableDeferred()
            playBytes(bytes)
            awaitClip()
        }
    }

    private suspend fun playBytes(bytes: ByteArray) {
        val player = MediaPlayer()
        audio = player
        player.setAudioAttributes(attributes)
        player.setDataSource(MediaBytes(bytes))
        val ready = CompletableDeferred<Unit>()
        player.setOnPreparedListener { ready.complete(Unit) }
        player.setOnCompletionListener { if (it === audio) completed.complete(Unit) }
        player.setOnErrorListener { p, _, _ ->
            if (p === audio) {
                val error = SpeechException(SpeechError.PLAYBACK)
                ready.completeExceptionally(error)
                completed.completeExceptionally(error)
            }
            true
        }
        player.prepareAsync()
        ready.await()
        player.playbackParams = player.playbackParams.setSpeed(state.value.speed)
        player.start()
        state.value = state.value.copy(phase = PlaybackPhase.PLAYING, durationMs = player.duration.toLong())
    }

    private suspend fun awaitClip() {
        while (!completed.isCompleted) {
            withTimeoutOrNull(200) { completed.await() }
            if (state.value.phase == PlaybackPhase.PLAYING) state.value = state.value.copy(
                positionMs = audio?.currentPosition?.toLong() ?: state.value.positionMs + 200)
        }
        completed.await()
        audio?.release()
        audio = null
    }

    private fun launchPlayback(id: String, auto: Boolean = false, play: suspend CoroutineScope.() -> Unit): Boolean {
        if (!auto) stopPlayback()
        automatic = auto
        active = id
        task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                ContextCompat.registerReceiver(app, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                    ContextCompat.RECEIVER_NOT_EXPORTED)
                watching = true
                play()
                if (state.value.sourceId == id) state.value = state.value.copy(phase = PlaybackPhase.COMPLETED)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (task === currentCoroutineContext()[Job])
                    state.value = PlaybackState(id, PlaybackPhase.ERROR, (e as? SpeechException)?.error ?: SpeechError.PLAYBACK)
            } finally {
                if (task === currentCoroutineContext()[Job]) {
                    release()
                    if (auto && canRead()) pending.removeFirstOrNull()?.let { readNew(it.line, it.author, it.delivery) }
                    else pending.clear()
                }
            }
        }
        task?.start()
        return true
    }

    private suspend fun prepareSystem() {
        val ready = CompletableDeferred<Int>()
        system = TextToSpeech(app) { ready.complete(it) }
        if (ready.await() != TextToSpeech.SUCCESS) throw SpeechException(SpeechError.PLAYBACK)
        system?.setAudioAttributes(attributes)
        system?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) = Unit
            override fun onRangeStart(id: String?, first: Int, end: Int, frame: Int) {
                main.post { if (id == utterance.toString()) spoken = start + first }
            }
            override fun onDone(id: String?) {
                main.post { if (id == utterance.toString()) completed.complete(Unit) }
            }
            @Deprecated("Android callback")
            override fun onError(id: String?) {
                main.post { if (id == utterance.toString()) completed.completeExceptionally(SpeechException(SpeechError.PLAYBACK)) }
            }
        })
    }

    private fun resumeSystem() {
        start = spoken
        val ticket = (++utterance).toString()
        system?.setSpeechRate(baseRate * state.value.speed)
        if (system?.speak(systemText.substring(start), TextToSpeech.QUEUE_FLUSH, null, ticket) != TextToSpeech.SUCCESS)
            completed.completeExceptionally(SpeechException(SpeechError.PLAYBACK))
        else state.value = state.value.copy(phase = PlaybackPhase.PLAYING)
    }

    private fun acquireFocus() {
        lateinit var request: AudioFocusRequest
        request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener { change ->
                if (focus === request && change < 0) {
                    if (change == AudioManager.AUDIOFOCUS_LOSS) stopPlayback() else interrupt()
                }
            }.build()
        if (manager?.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            throw SpeechException(SpeechError.AUDIO_FOCUS)
        focus = request
    }
    private fun abandonFocus() {
        val request = focus ?: return
        focus = null
        manager?.abandonAudioFocusRequest(request)
    }
    private fun interrupt() {
        when (state.value.phase) {
            PlaybackPhase.PAUSED -> Unit
            PlaybackPhase.PLAYING -> pause()
            else -> stopPlayback()
        }
    }
    private inline fun control(action: () -> Unit) {
        try { action() } catch (e: Exception) {
            val id = active ?: return
            stopPlayback()
            state.value = PlaybackState(id, PlaybackPhase.ERROR, (e as? SpeechException)?.error ?: SpeechError.PLAYBACK)
        }
    }
    fun pause() = control {
        if (state.value.phase != PlaybackPhase.PLAYING) return@control
        utterance++
        system?.stop()
        audio?.pause()
        state.value = state.value.copy(phase = PlaybackPhase.PAUSED)
        abandonFocus()
    }
    fun resume() = control {
        if (state.value.phase != PlaybackPhase.PAUSED) return@control
        acquireFocus()
        if (system != null) resumeSystem() else {
            audio?.let {
                it.playbackParams = it.playbackParams.setSpeed(state.value.speed)
                it.start()
            }
            state.value = state.value.copy(phase = PlaybackPhase.PLAYING)
        }
    }
    fun seek(position: Long) = control {
        val player = audio ?: return@control
        if (state.value.phase != PlaybackPhase.PLAYING && state.value.phase != PlaybackPhase.PAUSED) return@control
        val target = position.coerceIn(0L, (state.value.durationMs - 1L).coerceAtLeast(0L))
        player.seekTo(target, MediaPlayer.SEEK_CLOSEST)
        state.value = state.value.copy(positionMs = target)
    }
    fun speed(value: Float) = control {
        state.value = state.value.copy(speed = value)
        if (state.value.phase == PlaybackPhase.PLAYING) {
            if (system != null) resumeSystem()
            audio?.let { it.playbackParams = it.playbackParams.setSpeed(value) }
        }
    }

    fun stopPlayback() {
        pending.clear()
        val previous = task
        task = null
        previous?.cancel()
        release()
        state.value = PlaybackState()
    }
    suspend fun clearCache() { stopPlayback(); binding.clearCache() }
    private fun release() {
        task = null
        utterance++
        system?.shutdown()
        system = null
        systemText = ""
        audio?.release()
        audio = null
        if (watching) app.unregisterReceiver(noisy)
        watching = false
        abandonFocus()
        active = null
    }
}
