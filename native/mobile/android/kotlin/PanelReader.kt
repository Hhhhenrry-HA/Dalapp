package com.henry.dalapp.mobile

import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.atomic.AtomicBoolean

/** Only the committed answer on the focused page can be handed to the system voice.
 * Commands, expiry and callbacks are serialized on main. No audio queue survives this page. */
internal class PanelReader(private val page: PanelActivity) {
    enum class Phase { PREPARING, READING, PAUSED }

    private val main = Handler(Looper.getMainLooper())
    var current by mutableStateOf<Playback?>(null)
        private set
    var unavailable by mutableStateOf(false)
        private set

    fun read(turn: Turn, window: AtomicBoolean) {
        val version = turn.version ?: return
        val answer = turn.answer?.takeUnless { it.isBlank() } ?: return
        if (!page.focused(window) || page.dictation.phase != null) return
        stop()
        if (unavailable) return
        val playback = Playback(version, answer, window)
        current = playback
        playback.open()
    }

    fun stop() {
        val previous = current
        current = null
        unavailable = false
        previous?.close()
    }

    inner class Playback internal constructor(val version: Long, private var text: String, private val window: AtomicBoolean) :
        UtteranceProgressListener() {
        var phase by mutableStateOf(Phase.PREPARING)
            private set
        private var engine: TextToSpeech? = null
        private var voice: Voice? = null
        private var start = 0
        private var end = 0
        private var sequence = 0L
        private var waiting: String? = null
        private val timeout = Runnable { fail() }

        private fun fail() {
            if (current !== this) return
            stop()
            unavailable = true
        }

        internal fun open() {
            try {
                main.postDelayed(timeout, 10_000)
                engine = TextToSpeech(page.applicationContext) { result ->
                    // Even an immediate initialization failure must observe the constructed instance.
                    main.post {
                        if (current === this && phase == Phase.PREPARING) {
                            if (result == TextToSpeech.SUCCESS) speak() else fail()
                        }
                    }
                }
            } catch (_: RuntimeException) { fail() }
        }

        private fun speak() {
            if (current !== this) return
            if (!page.focused(window)) return stop()
            main.removeCallbacks(timeout)
            while (start < text.length && text[start].isWhitespace()) start++
            if (start == text.length) return stop()
            try {
                val tts = engine ?: return fail()
                val selected = tts.voice ?: return fail()
                if (selected.isNetworkConnectionRequired || TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in selected.features ||
                    (voice != null && voice != selected)) return fail()
                if (voice == null) {
                    if (tts.setOnUtteranceProgressListener(this) != TextToSpeech.SUCCESS) return fail()
                    voice = selected
                }
                // Only send the next short phrase after a matching completion. Android TTS
                // has no pause operation; resume repeats at most the interrupted phrase.
                end = minOf(text.length, start + minOf(96, TextToSpeech.getMaxSpeechInputLength() - 1))
                if (end < text.length) {
                    val boundary = (end - 1 downTo start).firstOrNull { text[it] in "。！？；，、.!?;,:：\n " }
                    if (boundary != null) end = boundary + 1
                    if (text[end - 1].isHighSurrogate()) end--
                }
                val id = (++sequence).toString()
                waiting = id
                phase = Phase.READING
                if (tts.speak(text.substring(start, end), TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) return fail()
                main.postDelayed(timeout, 120_000)
            } catch (_: RuntimeException) { fail() }
        }

        fun pause() {
            if (current !== this || phase != Phase.READING) return
            waiting = null
            main.removeCallbacks(timeout)
            phase = Phase.PAUSED
            try {
                if (engine?.stop() != TextToSpeech.SUCCESS) fail()
            } catch (_: RuntimeException) { fail() }
        }

        fun resume() { if (phase == Phase.PAUSED) speak() }

        internal fun close() {
            main.removeCallbacks(timeout)
            waiting = null
            text = ""
            val tts = engine ?: return
            engine = null
            try {
                try { tts.stop() } finally { tts.shutdown() }
            } catch (_: RuntimeException) { unavailable = true }
        }

        private fun finished(id: String?, completed: Boolean) {
            main.post {
                if (current !== this || id == null || waiting != id) return@post
                if (!completed) return@post fail()
                waiting = null
                start = end
                speak()
            }
        }
        override fun onStart(utteranceId: String?) = Unit
        override fun onDone(utteranceId: String?) = finished(utteranceId, true)
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = finished(utteranceId, false)
        override fun onStop(utteranceId: String?, interrupted: Boolean) = finished(utteranceId, false)
    }
}
