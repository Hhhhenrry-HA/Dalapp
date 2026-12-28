package com.henry.dalapp.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.atomic.AtomicBoolean

/** One foreground gesture, one on-device listener, one original draft. No send capability. */
internal class PanelDictation(private val page: PanelActivity) {
    enum class Phase { PREPARING, LISTENING, FINISHING }

    private val main = Handler(Looper.getMainLooper())
    private var current by mutableStateOf<Capture?>(null)
    val phase get() = current?.phase
    var error by mutableIntStateOf(0)
        private set

    private fun permitted() = page.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun begin(window: AtomicBoolean, draft: MutableState<String>, requestPermission: () -> Unit) {
        if (current != null || !page.focused(window)) return
        error = 0
        try {
            if (Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(page)) {
                error = R.string.panel_listen_missing
                return
            }
            // A permission result is not a recording gesture. It cannot carry an editor across a pause.
            if (!permitted()) return requestPermission()
            page.reader.stop()
            if (page.reader.unavailable) return
            val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(page.applicationContext)
            val capture = Capture(window, draft, recognizer)
            current = capture
            capture.start()
        } catch (_: RuntimeException) { cancel(R.string.panel_listen_failed) }
    }

    fun finish() { current?.finish() }
    fun cancel() = cancel(0)

    private fun cancel(problem: Int) {
        val previous = current
        current = null
        error = problem
        previous?.release()
    }

    private inner class Capture(private val window: AtomicBoolean, private val draft: MutableState<String>,
        private val recognizer: SpeechRecognizer) : RecognitionListener {
        private val original = draft.value
        private val timeout = Runnable { if (current === this) cancel(R.string.panel_listen_failed) }
        var phase by mutableStateOf(Phase.PREPARING)
            private set

        private fun valid(): Boolean {
            if (current !== this) return false
            when {
                !page.focused(window) -> cancel()
                !permitted() -> cancel(R.string.panel_listen_denied)
                draft.value != original -> cancel(R.string.panel_listen_changed)
                else -> return true
            }
            return false
        }

        fun start() {
            if (!valid()) return
            recognizer.setRecognitionListener(this)
            main.postDelayed(timeout, 10_000)
            recognizer.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            })
        }

        private fun advance(next: Phase, millis: Long) {
            phase = next
            main.removeCallbacks(timeout)
            main.postDelayed(timeout, millis)
        }

        override fun onReadyForSpeech(params: Bundle?) {
            if (valid() && phase == Phase.PREPARING) advance(Phase.LISTENING, 60_000)
        }
        override fun onBeginningOfSpeech() = onReadyForSpeech(null)
        override fun onEndOfSpeech() {
            if (valid() && phase != Phase.FINISHING) advance(Phase.FINISHING, 10_000)
        }
        fun finish() {
            if (!valid() || phase != Phase.LISTENING) return
            advance(Phase.FINISHING, 10_000)
            try { recognizer.stopListening() }
            catch (_: RuntimeException) { cancel(R.string.panel_listen_failed) }
        }

        override fun onResults(results: Bundle?) {
            if (!valid()) return
            val words = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
            if (words.isNullOrEmpty()) return cancel(R.string.panel_listen_empty)
            // Invalidate the listener before notifying observers. Never route text to the current editor by name.
            cancel()
            draft.value = if (original.isEmpty() || original.last().isWhitespace()) original + words else "$original\n$words"
        }
        override fun onError(error: Int) {
            if (current !== this) return
            cancel(when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> R.string.panel_listen_denied
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> R.string.panel_listen_empty
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> R.string.panel_listen_missing
                else -> R.string.panel_listen_failed
            })
        }
        fun release() {
            main.removeCallbacks(timeout)
            try {
                try { recognizer.cancel() } finally { recognizer.destroy() }
            } catch (_: RuntimeException) { error = R.string.panel_listen_failed }
        }
        override fun onPartialResults(partialResults: Bundle?) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }
}
