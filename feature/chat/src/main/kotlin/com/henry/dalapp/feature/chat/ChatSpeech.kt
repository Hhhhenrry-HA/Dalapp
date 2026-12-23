package com.henry.dalapp.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.media.SpeechOutput
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.speech.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** One recording has exactly one receiving editor. Discard it when leaving that editor. */
class ChatSpeech internal constructor(
    val store: SpeechStore,
    val engine: SpeechEngine,
    val system: SpeechOutput,
    private val scope: CoroutineScope,
    private val messages: UiMessages,
    private val rate: () -> Float,
    private val isCurrent: (ChatDraft) -> Boolean,
) {
    private var target: ChatVoiceEditor? = null
    private var recognition: Job? = null
    private var editor: Pair<ChatVoiceEditor, ChatVoiceOutput>? = null
    private val systemInput = SystemVoiceCapture()
    internal val captureRuntime get() = systemInput.runtime
    var ready by mutableStateOf(false)
        private set
    val busy get() = systemInput.pending || recognition != null || engine.recording.value.phase != RecordingPhase.IDLE
    internal val audio = ChatAudioCoordinator({ busy }, ::readingActive, ::stopReading, ::cancelRecording)
    val speakingId = combine(system.speakingId, engine.playback) { id, audio ->
        id ?: audio.sourceId?.takeIf { audio.phase.holdsPlayback }
    }.distinctUntilChanged()

    init {
        scope.launch {
            try { store.load() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { messages.error("未能读取语音设置，请在设置中检查语音服务。") }
            finally { ready = true }
        }
    }

    internal fun enter(draft: ChatVoiceEditor, output: ChatVoiceOutput, ownerKey: String) {
        systemInput.select(ownerKey)
        editor = draft to output
    }
    internal fun leave(draft: ChatVoiceEditor, output: ChatVoiceOutput) {
        val current = editor ?: return
        if (current.first === draft && current.second === output) {
            editor = null
            if (target === draft) cancelRecording()
        }
    }

    private fun canEdit(draft: ChatVoiceEditor): Boolean {
        val local = draft.owner as? ChatDraft
        return draft.canEdit() && (local == null || (!local.saving && isCurrent(local)))
    }

    fun stop() = audio.stopPlayback()
    internal fun stopReading() {
        engine.stopPlayback()
        system.stop()
    }
    private fun readingActive() = engine.playback.value.phase.holdsPlayback || system.speakingId.value != null

    private fun canStartInput(draft: ChatVoiceEditor): Boolean {
        val current = editor ?: return false
        return ready && current.first === draft && canEdit(draft) && audio.beforeInput(current.second)
    }
    internal fun start(draft: ChatVoiceEditor): Boolean {
        if (!canStartInput(draft)) {
            draft.onError(R.string.composer_retry_voice_capture)
            return false
        }
        if (!engine.startRecording()) {
            draft.onError(R.string.chat_speech_recording_error)
            return false
        }
        target = draft
        return true
    }
    internal fun beginSystemInput(draft: ChatVoiceEditor, request: ComposerCaptureRequest): Boolean =
        canStartInput(draft) && systemInput.begin(request)

    internal fun finishSystemInput(request: ComposerCaptureRequest): Boolean = systemInput.finish(request)
    fun cancelInput() {
        systemInput.clear()
        cancelRecording()
    }
    private fun cancelRecording() {
        target = null
        recognition?.cancel()
        recognition = null
        engine.cancelRecording()
    }
    fun transcribe() {
        val editor = target ?: return
        if (recognition != null) return
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val text = engine.stopRecording()
                if (target === editor && canEdit(editor) && !text.isNullOrBlank()) editor.append(text)
            } catch (e: CancellationException) { throw e }
            catch (e: SpeechException) {
                if (target === editor) editor.onError(when (e.error) {
                    SpeechError.NO_AUDIO -> R.string.chat_speech_error_no_recording
                    SpeechError.INVALID_ENDPOINT -> R.string.chat_speech_error_endpoint
                    SpeechError.INVALID_CREDENTIALS -> R.string.chat_speech_error_credentials
                    SpeechError.NETWORK -> R.string.chat_speech_error_network
                    else -> R.string.chat_speech_recording_error
                })
            } finally { if (target === editor) target = null }
        }
        recognition = job
        job.invokeOnCompletion { if (recognition === job) recognition = null }
        job.start()
    }
    fun autoRead(id: String, message: AgentMessage, text: String = message.content) {
        val (draft, output) = editor ?: return
        val local = draft.owner as? ChatDraft ?: return
        if (local.owner == id && isCurrent(local)) autoReadVisible(output, message, text)
    }
    internal fun autoReadVisible(output: ChatVoiceOutput, message: AgentMessage, text: String) {
        if (store.config.value.autoSpeak) {
            read(message, text, automatic = true, output = output)
        }
    }
    fun toggle(message: AgentMessage, text: String = message.content) = read(message, text, automatic = false)

    internal fun toggleVisible(output: ChatVoiceOutput, message: AgentMessage, text: String) =
        read(message, text, automatic = false, output = output)

    private fun read(message: AgentMessage, text: String, automatic: Boolean, output: ChatVoiceOutput? = null) {
        if (!ready || busy || text.isBlank() || (output != null && !audio.isVisible(output))) return
        val provider = store.config.value.tts.provider
        if (provider == TtsProvider.DISABLED) {
            if (!automatic) messages.toast("请先在语音设置中开启朗读。")
            return
        }
        if (!audio.beforeRead(automatic, output)) return
        val playback = engine.playback.value
        val playing = system.speakingId.value == message.id ||
            (playback.sourceId == message.id && playback.phase.holdsPlayback)
        stopReading()
        if (playing) return
        when (provider) {
            TtsProvider.SYSTEM -> if (!system.speak(message.id, text, rate())) messages.toast("系统朗读不可用，请检查文字转语音设置。")
            TtsProvider.DISABLED -> Unit
            else -> if (!engine.speak(text, message.id)) messages.toast("无法朗读这条消息，请检查语音服务。")
        }
    }
}

internal class ChatVoiceEditor(
    val owner: Any,
    val canEdit: () -> Boolean,
    val append: (String) -> Unit,
    val onError: (Int) -> Unit,
)

@Composable
internal fun ChatSpeech.inputInProgress(): Boolean =
    engine.recording.collectAsStateWithLifecycle().value.phase != RecordingPhase.IDLE

@Composable
internal fun ChatAudioBar(speech: ChatSpeech) {
    val playback by speech.engine.playback.collectAsStateWithLifecycle()
    val recording by speech.engine.recording.collectAsStateWithLifecycle()
    BackHandler(recording.phase != RecordingPhase.IDLE, onBack = speech::cancelInput)
    SpeechRecordingPanel(recording, speech::cancelInput, speech::transcribe)
    if (playback.phase != PlaybackPhase.COMPLETED) {
        SpeechPlaybackControls(playback, speech.engine::pause, speech.engine::resume, speech.engine::seekTo,
            speech.engine::setSpeed, speech::stopReading)
    }
}
