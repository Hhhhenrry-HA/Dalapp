package com.henry.dalapp.speech

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.Base64

@Suppress("unused")
enum class PlaybackPhase { IDLE, LOADING, PLAYING, PAUSED, COMPLETED, ERROR }

data class PlaybackState(
    val phase: PlaybackPhase = PlaybackPhase.IDLE,
    val sourceId: String? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val speed: Float = 1f,
    val error: SpeechError? = null,
    val segmentIndex: Int = 0,
    val segmentCount: Int = 0,
    val httpStatus: Int? = null,
)

internal class SpeechPlayback(
    private val context: Context,
    private val scope: CoroutineScope,
    private val transport: SpeechTransport,
) {
    private class Session(val sourceId: String, val text: String, val settings: TtsConfig) {
        var segments: List<String> = emptyList()
        var index = 0
        var playWhenReady = true
        var loading: Job? = null
        var ticker: Job? = null
        var player: MediaPlayer? = null
        var ready = false
        var cacheKey: CacheKey? = null
        var cacheBytes: ByteArray? = null
        var cacheGeneration = 0L
    }

    private data class CacheKey(val digest: String) {
        companion object {
            fun from(settings: TtsConfig, text: String): CacheKey {
                val hash = MessageDigest.getInstance("SHA-256")
                for (field in listOf(settings.provider.name, settings.baseUrl, settings.apiKey, settings.model, settings.voiceId, text)) {
                    val bytes = field.encodeToByteArray()
                    hash.update("${bytes.size}:".encodeToByteArray())
                    hash.update(bytes)
                }
                return CacheKey(Base64.getEncoder().encodeToString(hash.digest()))
            }
        }
    }

    private val state = MutableStateFlow(PlaybackState())
    val playback = state.asStateFlow()
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private var focus: AudioFocusRequest? = null
    private val headphoneReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause()
        }
    }
    private var receiverRegistered = false
    private var active: Session? = null
    private var speed = 1f
    private val cache = LinkedHashMap<CacheKey, ByteArray>(16, 0.75f, true)
    private var cacheSize = 0L
    private var cacheGeneration = 0L

    fun speak(sourceId: String, text: String, settings: TtsConfig): Boolean {
        if (settings.provider == TtsProvider.SYSTEM || settings.provider == TtsProvider.DISABLED || text.isBlank()) return false
        if (active?.let { it.sourceId == sourceId && it.text == text && it.settings == settings } == true) return false
        stop()
        try {
            SpeechTransport.ttsEndpoint(settings)
        } catch (e: SpeechException) {
            state.value = PlaybackState(PlaybackPhase.ERROR, sourceId, speed = speed, error = e.error)
            return false
        }
        val session = Session(sourceId, text, settings)
        active = session
        state.value = PlaybackState(PlaybackPhase.LOADING, sourceId, speed = speed)
        session.loading = scope.launch {
            try {
                session.segments = withContext(Dispatchers.Default) { SpeechText.segments(SpeechText.plain(text)) }
                if (session.segments.isEmpty()) throw SpeechException(SpeechError.NO_AUDIO)
                if (active === session) loadSegment(session)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SpeechException) {
                fail(session, e)
            } catch (_: Exception) {
                fail(session, SpeechException(SpeechError.PLAYBACK))
            }
        }
        return true
    }

    fun pause() {
        val session = active ?: return
        session.playWhenReady = false
        session.ticker?.cancel()
        if (state.value.phase == PlaybackPhase.PLAYING) withPlayer(session) { it.pause() }
        if (active !== session) return
        abandonFocus()
        if (session.ready) updatePosition(session, PlaybackPhase.PAUSED)
        else state.value = state.value.copy(phase = PlaybackPhase.PAUSED)
    }

    fun resume() {
        val session = active ?: return
        if (session.playWhenReady) return
        session.playWhenReady = true
        if (session.ready) play(session) else state.value = state.value.copy(phase = PlaybackPhase.LOADING)
    }

    fun seekTo(positionMs: Long) {
        val session = active ?: return
        if (!session.ready) return
        withPlayer(session) { player ->
            val position = positionMs.coerceIn(0, (player.duration - 1).coerceAtLeast(0).toLong())
            player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
            state.value = state.value.copy(positionMs = position)
        }
    }

    fun setSpeed(value: Float) {
        if (!value.isFinite()) return
        speed = value.coerceIn(0.5f, 2f)
        state.value = state.value.copy(speed = speed)
        active?.takeIf { state.value.phase == PlaybackPhase.PLAYING }?.let { session ->
            withPlayer(session) { player -> applySpeed(player) }
        }
    }

    fun stop() {
        val session = active
        active = null
        session?.let(::releaseSession)
        state.value = PlaybackState(speed = speed)
    }

    fun clearCache() {
        cacheGeneration++
        cache.clear()
        cacheSize = 0
    }

    private suspend fun loadSegment(session: Session) {
        if (active !== session) return
        state.value = PlaybackState(
            if (session.playWhenReady) PlaybackPhase.LOADING else PlaybackPhase.PAUSED,
            session.sourceId, speed = speed, segmentIndex = session.index, segmentCount = session.segments.size,
        )
        val text = session.segments[session.index]
        val key = CacheKey.from(session.settings, text)
        val cached = cache[key]
        val generation = cacheGeneration
        val bytes = cached ?: withContext(Dispatchers.Default) { transport.synthesize(session.settings, text) }
        if (active !== session) return
        session.cacheKey = key.takeIf { cached == null }
        session.cacheBytes = bytes.takeIf { cached == null }
        session.cacheGeneration = generation
        prepare(session, bytes)
    }

    private fun prepare(session: Session, bytes: ByteArray) {
        val player = MediaPlayer()
        session.player = player
        player.setAudioAttributes(attributes)
        player.setDataSource(MemoryAudio(bytes))
        player.setOnPreparedListener {
            if (active !== session || session.player !== player) return@setOnPreparedListener
            session.ready = true
            if (session.cacheGeneration == cacheGeneration) {
                val key = session.cacheKey
                val fresh = session.cacheBytes
                if (key != null && fresh != null) putInCache(key, fresh)
            }
            session.cacheKey = null
            session.cacheBytes = null
            if (session.playWhenReady) play(session) else updatePosition(session, PlaybackPhase.PAUSED)
        }
        player.setOnCompletionListener {
            if (active === session && session.player === player) next(session)
        }
        player.setOnErrorListener { _, _, _ ->
            if (active === session && session.player === player) fail(session, SpeechException(SpeechError.PLAYBACK))
            true
        }
        player.setOnSeekCompleteListener {
            if (active === session && session.player === player) updatePosition(session, state.value.phase)
        }
        player.prepareAsync()
    }

    private fun play(session: Session) {
        withPlayer(session) { player ->
            if (!acquireFocus(session)) throw SpeechException(SpeechError.AUDIO_FOCUS)
            registerReceiver()
            applySpeed(player)
            player.start()
            updatePosition(session, PlaybackPhase.PLAYING)
            if (active === session) startTicker(session)
        }
    }

    private fun applySpeed(player: MediaPlayer) {
        player.playbackParams = player.playbackParams.setSpeed(speed).setPitch(1f)
    }

    private fun next(session: Session) {
        val ending = state.value
        releasePlayer(session)
        if (session.index == session.segments.lastIndex) {
            active = null
            releaseSession(session)
            state.value = ending.copy(phase = PlaybackPhase.COMPLETED, positionMs = ending.durationMs)
        } else {
            session.index++
            session.loading = scope.launch {
                try {
                    loadSegment(session)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SpeechException) {
                    fail(session, e)
                } catch (_: Exception) {
                    fail(session, SpeechException(SpeechError.PLAYBACK))
                }
            }
        }
    }

    private fun startTicker(session: Session) {
        session.ticker?.cancel()
        session.ticker = scope.launch {
            while (active === session && state.value.phase == PlaybackPhase.PLAYING) {
                delay(125)
                if (active === session && state.value.phase == PlaybackPhase.PLAYING) updatePosition(session, PlaybackPhase.PLAYING)
            }
        }
    }

    private fun updatePosition(session: Session, phase: PlaybackPhase) = withPlayer(session) { player ->
        val duration = player.duration.toLong().coerceAtLeast(0)
        state.value = state.value.copy(
            phase = phase, durationMs = duration, positionMs = player.currentPosition.toLong().coerceIn(0, duration),
        )
    }

    private fun withPlayer(session: Session, action: (MediaPlayer) -> Unit) {
        val player = session.player ?: return
        try {
            action(player)
        } catch (e: SpeechException) {
            fail(session, e)
        } catch (_: Exception) {
            fail(session, SpeechException(SpeechError.PLAYBACK))
        }
    }

    private fun fail(session: Session, error: SpeechException) {
        if (active !== session) return
        active = null
        releaseSession(session)
        state.value = state.value.copy(phase = PlaybackPhase.ERROR, error = error.error, httpStatus = error.httpStatus)
    }

    private fun releasePlayer(session: Session) {
        session.ticker?.cancel()
        session.ticker = null
        val player = session.player
        session.player = null
        session.ready = false
        player?.release()
    }

    private fun releaseSession(session: Session) {
        session.loading?.cancel()
        try {
            releasePlayer(session)
        } finally {
            abandonFocus()
        }
    }

    private fun acquireFocus(session: Session): Boolean {
        if (focus != null) return true
        val manager = audioManager ?: return false
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes).setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change ->
                if (active === session && change < 0) pause()
            }, Handler(Looper.getMainLooper())).build()
        if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        focus = request
        return true
    }

    private fun registerReceiver() {
        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                context, headphoneReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
    }

    private fun abandonFocus() {
        focus?.let { audioManager?.abandonAudioFocusRequest(it) }
        focus = null
        if (receiverRegistered) {
            context.unregisterReceiver(headphoneReceiver)
            receiverRegistered = false
        }
    }

    private fun putInCache(key: CacheKey, bytes: ByteArray) {
        cache.put(key, bytes)?.let { cacheSize -= it.size }
        cacheSize += bytes.size
        val entries = cache.entries.iterator()
        while ((cacheSize > 24L * 1024 * 1024 || cache.size > 32) && entries.hasNext()) {
            cacheSize -= entries.next().value.size
            entries.remove()
        }
    }

    private class MemoryAudio(private val audio: ByteArray) : MediaDataSource() {
        override fun getSize(): Long = audio.size.toLong()
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            if (position < 0 || position >= audio.size) return -1
            val start = position.toInt()
            val count = minOf(audio.size - start, size)
            audio.copyInto(buffer, offset, start, start + count)
            return count
        }
        override fun close() = Unit
    }
}
