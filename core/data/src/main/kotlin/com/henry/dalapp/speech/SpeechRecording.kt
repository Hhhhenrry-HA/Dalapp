package com.henry.dalapp.speech

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

enum class RecordingPhase { IDLE, STARTING, RECORDING, CAPTURED, TRANSCRIBING }

data class RecordingState(
    val phase: RecordingPhase = RecordingPhase.IDLE,
    val level: Float = 0f,
    val elapsedMs: Long = 0,
    val error: SpeechError? = null,
)

internal class SpeechRecording(
    private val context: Context,
    private val scope: CoroutineScope,
    private val transport: SpeechTransport,
) {
    private class Session(val settings: AsrConfig) {
        @Volatile var stopped = false
        var capture: Job? = null
        var recognition: Job? = null
        var wav: ByteArray? = null
        var failure: SpeechException? = null
    }

    private val state = MutableStateFlow(RecordingState())
    val recording = state.asStateFlow()
    private val microphone = Mutex()
    private var active: Session? = null

    fun start(settings: AsrConfig): Boolean {
        if (active != null) return false
        try {
            SpeechTransport.asrEndpoint(settings)
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw SpeechException(SpeechError.PERMISSION_DENIED)
            }
        } catch (e: SpeechException) {
            state.value = RecordingState(error = e.error)
            return false
        }

        val session = Session(settings)
        active = session
        state.value = RecordingState(RecordingPhase.STARTING)
        session.capture = scope.async {
            try {
                session.wav = withContext(Dispatchers.IO) {
                    microphone.withLock {
                        capture({ session.stopped }) { level, frames ->
                            withContext(Dispatchers.Main.immediate) {
                                if (active === session && !session.stopped) {
                                    state.value = RecordingState(RecordingPhase.RECORDING, level, frames * 1000L / SAMPLE_RATE)
                                }
                            }
                        }
                    }
                }
                if (active === session && !session.stopped) {
                    state.value = state.value.copy(phase = RecordingPhase.CAPTURED, level = 0f)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failure = when (e) {
                    is SpeechException -> e
                    is SecurityException -> SpeechException(SpeechError.PERMISSION_DENIED)
                    else -> SpeechException(SpeechError.MICROPHONE_UNAVAILABLE)
                }
                session.failure = failure
                if (active === session && !session.stopped) {
                    active = null
                    state.value = RecordingState(error = failure.error)
                }
            }
        }
        return true
    }

    suspend fun stop(): String? {
        val session = active ?: return null
        if (session.stopped) return null
        session.stopped = true
        state.value = state.value.copy(phase = RecordingPhase.TRANSCRIBING, level = 0f, error = null)
        val result = scope.async {
            session.capture?.join()
            session.failure?.let { throw it }
            val wav = session.wav ?: throw SpeechException(SpeechError.NO_AUDIO)
            transport.transcribe(session.settings, wav)
        }
        session.recognition = result
        try {
            return result.await().takeIf { active === session }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            return null
        } catch (e: SpeechException) {
            if (active === session) state.value = RecordingState(error = e.error)
            throw e
        } finally {
            result.cancel()
            session.capture?.cancel()
            if (active === session) {
                active = null
                if (state.value.phase != RecordingPhase.IDLE) state.value = RecordingState()
            }
        }
    }

    fun cancel() {
        val session = active
        active = null
        session?.capture?.cancel()
        session?.recognition?.cancel()
        state.value = RecordingState()
    }

    @SuppressLint("MissingPermission") // Permission checked before scheduling. Revocation is handled by start().
    private suspend fun capture(stopped: () -> Boolean, report: suspend (Float, Int) -> Unit): ByteArray {
        if (stopped()) throw SpeechException(SpeechError.NO_AUDIO)
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) throw SpeechException(SpeechError.MICROPHONE_UNAVAILABLE)
        val buffer = ShortArray(SAMPLE_RATE / 20)
        val wave = ByteBuffer.allocate(WAV_HEADER_SIZE + MAX_FRAMES * 2).order(ByteOrder.LITTLE_ENDIAN)
        wave.position(WAV_HEADER_SIZE)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum * 2, buffer.size * 4),
        )
        var frames = 0
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw SpeechException(SpeechError.MICROPHONE_UNAVAILABLE)
            if (stopped()) throw SpeechException(SpeechError.NO_AUDIO)
            currentCoroutineContext().ensureActive()
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw SpeechException(SpeechError.MICROPHONE_UNAVAILABLE)
            }
            report(0f, 0)
            val started = android.os.SystemClock.elapsedRealtime()
            var lastInput = started
            var nextReport = SAMPLE_RATE / 20
            var level = 0f
            while (!stopped() && frames < MAX_FRAMES) {
                currentCoroutineContext().ensureActive()
                val count = recorder.read(buffer, 0, minOf(buffer.size, MAX_FRAMES - frames), AudioRecord.READ_NON_BLOCKING)
                if (count < 0) throw SpeechException(SpeechError.MICROPHONE_UNAVAILABLE)
                val now = android.os.SystemClock.elapsedRealtime()
                if (count == 0) {
                    if (now - lastInput > 2000L) throw SpeechException(SpeechError.MICROPHONE_UNAVAILABLE)
                    delay(12)
                    continue
                }
                lastInput = now
                var energy = 0.0
                for (i in 0 until count) {
                    val sample = buffer[i]
                    wave.putShort(sample)
                    val normalized = sample / 32768.0
                    energy += normalized * normalized
                }
                frames += count
                val amplitude = (sqrt(energy / count) * 5).toFloat().coerceIn(0f, 1f)
                level = maxOf(amplitude, level * 0.82f)
                if (frames >= nextReport || frames == MAX_FRAMES) {
                    report(level, frames)
                    nextReport = frames + SAMPLE_RATE / 20
                }
                if (now - started > 122_000L) break
            }
            if (frames < SAMPLE_RATE / 8) throw SpeechException(SpeechError.NO_AUDIO)
            return finishWav(wave, frames)
        } finally {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } finally {
                recorder.release()
            }
        }
    }

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val WAV_HEADER_SIZE = 44
        private const val MAX_FRAMES = SAMPLE_RATE * 120

        internal fun finishWav(wave: ByteBuffer, frames: Int): ByteArray {
            val pcmBytes = frames * 2
            wave.position(0)
            wave.put("RIFF".encodeToByteArray()).putInt(36 + pcmBytes).put("WAVE".encodeToByteArray())
            wave.put("fmt ".encodeToByteArray()).putInt(16).putShort(1).putShort(1)
            wave.putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort(2).putShort(16)
            wave.put("data".encodeToByteArray()).putInt(pcmBytes)
            return wave.array().copyOf(WAV_HEADER_SIZE + pcmBytes)
        }
    }
}
