package com.henry.dalapp.feature.chat

/** The inline player's controls belong to a single visible route. */
internal class ChatVoiceOutput(val hasPlayback: () -> Boolean, val stop: () -> Unit)

/** Main-thread admission for the chat's three audio paths. Does not own media or recorder resources. */
internal class ChatAudioCoordinator(
    private val inputBusy: () -> Boolean,
    private val readingActive: () -> Boolean,
    private val stopReading: () -> Unit,
    private val cancelRecording: () -> Unit,
) {
    private var visible: ChatVoiceOutput? = null

    fun enter(output: ChatVoiceOutput) {
        if (visible === output) return
        visible?.let(::leave)
        visible = output
    }

    fun isVisible(output: ChatVoiceOutput) = visible === output

    fun leave(output: ChatVoiceOutput) {
        if (!isVisible(output)) return
        visible = null
        cancelRecording()
        output.stop()
        stopReading()
    }

    fun stopPlayback() {
        visible?.stop?.invoke()
        stopReading()
    }

    fun beforeVoice(output: ChatVoiceOutput): Boolean {
        if (!isVisible(output) || inputBusy()) return false
        stopReading()
        return true
    }

    fun beforeRead(automatic: Boolean, output: ChatVoiceOutput? = null): Boolean {
        val current = visible ?: return false
        if ((output != null && output !== current) || inputBusy()) return false
        if (automatic && (current.hasPlayback() || readingActive())) return false
        current.stop()
        return true
    }

    fun beforeInput(output: ChatVoiceOutput): Boolean {
        if (!isVisible(output) || inputBusy()) return false
        stopPlayback()
        return true
    }
}
