package com.henry.dalapp.speech

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Owns Android TTS queue state. Commands and platform callbacks are serialized on main. */
internal class SystemSpeechPlayback(private val stopBackend: () -> Unit) {
    private data class Turn(val prefix: String, val finalUtterance: String)

    private val state = MutableStateFlow<String?>(null)
    val speakingId = state.asStateFlow()
    private var sequence = 0L
    private var active: Turn? = null

    fun speak(messageId: String, text: String, maxChunkSize: Int, enqueue: (String, String, Boolean) -> Boolean): Boolean {
        if (text.isBlank()) return false
        val chunks = text.chunked(maxChunkSize)
        stop()
        val prefix = "${++sequence}:"
        active = Turn(prefix, "$prefix${chunks.lastIndex}")
        chunks.forEachIndexed { index, chunk ->
            if (!enqueue(chunk, "$prefix$index", index == 0)) {
                stop()
                return false
            }
        }
        state.value = messageId
        return true
    }

    fun complete(utteranceId: String?) {
        if (utteranceId != null && utteranceId == active?.finalUtterance) clear()
    }

    fun fail(utteranceId: String?) {
        val turn = active ?: return
        if (utteranceId?.startsWith(turn.prefix) == true) stop()
    }

    fun stop() {
        clear()
        stopBackend()
    }

    private fun clear() {
        active = null
        state.value = null
    }
}
