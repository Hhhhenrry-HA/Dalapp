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
import kotlinx.coroutines.launch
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

internal enum class RecordingPhase { IDLE, STARTING, RECORDING, CAPTURED, TRANSCRIBING }

internal data class RecordingState(
    val phase: RecordingPhase = RecordingPhase.IDLE,
    val level: Float = 0f,
    val elapsedMs: Long = 0,
    val error: SpeechError? = null,
)

internal class PhoneMicrophone(
    private val context: Context,
    private val scope: CoroutineScope,
    private val binding: VoiceBinding,
) {
    private val state = MutableStateFlow(RecordingState())
    val recording = state.asStateFlow()
    private var captureJob: Job? = null
    private var submitJob: Job? = null
    private val microphone = Mutex()
    @Volatile private var stopped = false

    fun start(revision: Long) {
        if (state.value.phase != RecordingPhase.IDLE) return
        cancel()
        stopped = false
        state.value = RecordingState(RecordingPhase.STARTING)
        val current = scope.async {
            microphone.withLock {
                try {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                        throw SpeechException(SpeechError.PERMISSION_DENIED)
                    val wav = withContext(Dispatchers.IO) {
                        capture({ stopped }) { level, frames ->
                            withContext(Dispatchers.Main.immediate) {
                                if (!stopped) state.value = RecordingState(RecordingPhase.RECORDING, level, frames * 1000L / SAMPLE_RATE)
                            }
                        }
                    }
                    if (!stopped) state.value = state.value.copy(phase = RecordingPhase.CAPTURED, level = 0f)
                    wav
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    state.value = RecordingState(error = when (e) {
                        is SpeechException -> e.error
                        is SecurityException -> SpeechError.PERMISSION_DENIED
                        else -> SpeechError.MICROPHONE_UNAVAILABLE
                    })
                    null
                }
            }
        }
        captureJob = current
        submit = { onText ->
            if (!stopped && current === captureJob) {
                stopped = true
                state.value = RecordingState(RecordingPhase.TRANSCRIBING)
                submitJob = scope.launch {
                    val wav = current.await() ?: return@launch
                    try {
                        val text = binding.transcribe(revision, wav)
                        currentCoroutineContext().ensureActive()
                        if (current === captureJob) {
                            onText(text)
                            state.value = RecordingState()
                            captureJob = null
                            submit = null
                        }
                    } catch (e: SpeechException) {
                        state.value = RecordingState(error = e.error)
                    } finally { wav.fill(0) }
                }
            }
        }
    }

    var submit: (((String) -> Unit) -> Unit)? = null
        private set

    fun cancel() {
        stopped = true
        captureJob?.cancel()
        submitJob?.cancel()
        captureJob = null
        submitJob = null
        submit = null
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
