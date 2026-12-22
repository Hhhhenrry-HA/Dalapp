package com.henry.dalapp.speech

import android.content.Context
import androidx.annotation.MainThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** Keep one engine per lifecycle owner. Synchronous commands run on the Android main thread. */
class SpeechEngine(context: Context, private val store: SpeechStore) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val appContext = context.applicationContext
    private val transport = SpeechTransport()
    private val microphone = SpeechRecording(appContext, scope, transport)
    private val speaker = SpeechPlayback(appContext, scope, transport)
    private var closed = false

    val recording: StateFlow<RecordingState> = microphone.recording
    val playback: StateFlow<PlaybackState> = speaker.playback

    @MainThread
    fun startRecording(): Boolean {
        if (closed) return false
        val started = microphone.start(store.config.value.asr)
        if (started) speaker.stop()
        return started
    }

    /** Stops capture and sends the captured audio once. Explicit cancellation returns null. */
    suspend fun stopRecording(): String? = withContext(Dispatchers.Main.immediate) {
        if (closed) null else microphone.stop()
    }

    @MainThread
    fun cancelRecording() {
        if (!closed) microphone.cancel()
    }

    /** For network voices only. The caller routes an explicitly selected SYSTEM voice. */
    @MainThread
    fun speak(text: String, sourceId: String = text, settings: TtsConfig = store.config.value.tts): Boolean =
        !closed && recording.value.phase == RecordingPhase.IDLE && speaker.speak(sourceId, text, settings)

    @MainThread
    fun pause() {
        if (!closed) speaker.pause()
    }

    @MainThread
    fun resume() {
        if (!closed) speaker.resume()
    }

    /** Position within the current segment, expressed in milliseconds. */
    @MainThread
    fun seekTo(positionMs: Long) {
        if (!closed) speaker.seekTo(positionMs)
    }

    @MainThread
    fun setSpeed(speed: Float) {
        if (!closed) speaker.setSpeed(speed)
    }

    @MainThread
    fun stopPlayback() {
        if (!closed) speaker.stop()
    }

    /** Clears reusable synthesized audio. Any currently playing audio remains available to the player. */
    suspend fun clearCache() = withContext(Dispatchers.Main.immediate) { speaker.clearCache() }

    suspend fun searchFishVoices(query: String, settings: TtsConfig = store.config.value.tts): List<FishVoice> =
        withContext(Dispatchers.Main.immediate) {
            if (closed) throw SpeechException(SpeechError.CLOSED)
            if (settings.provider != TtsProvider.FISH_AUDIO) throw SpeechException(SpeechError.NOT_CONFIGURED)
            val search = scope.async(Dispatchers.Default) {
                transport.searchFishVoices(settings.baseUrl, query, settings.apiKey)
            }
            try {
                search.await()
            } finally {
                search.cancel()
            }
        }

    @MainThread
    override fun close() {
        if (closed) return
        closed = true
        microphone.cancel()
        try {
            speaker.stop()
        } finally {
            speaker.clearCache()
            scope.cancel()
        }
    }
}
