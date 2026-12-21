package com.henry.dalapp.feature.chat

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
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
    private var target: ChatDraft? = null
    private var recognition: Job? = null
    private var editor: Pair<ChatDraft, ChatVoiceOutput>? = null
    // Android delivers the external recognizer result even if the Activity is recreated.
    // Only a result or cancelInput() ends it; route lifecycle cleanup stops the in-app recorder only.
    private var systemInput: ChatDraft? = null
    var ready by mutableStateOf(false)
        private set
    val busy get() = systemInput != null || recognition != null || engine.recording.value.phase != RecordingPhase.IDLE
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

    internal fun enter(draft: ChatDraft, output: ChatVoiceOutput) { editor = draft to output }
    internal fun leave(draft: ChatDraft, output: ChatVoiceOutput) {
        val current = editor ?: return
        if (current.first === draft && current.second === output) {
            editor = null
            if (target === draft) cancelRecording()
        }
    }

    fun stop() = audio.stopPlayback()
    internal fun stopReading() {
        engine.stopPlayback()
        system.stop()
    }
    private fun readingActive() = engine.playback.value.phase.holdsPlayback || system.speakingId.value != null

    private fun canStartInput(draft: ChatDraft): Boolean {
        val current = editor ?: return false
        return ready && current.first === draft && !draft.saving && isCurrent(draft) && audio.beforeInput(current.second)
    }
    fun start(draft: ChatDraft) {
        if (!canStartInput(draft)) return
        if (engine.startRecording()) target = draft else draft.error = "无法开始录音，请检查麦克风权限和语音服务。"
    }
    internal fun beginSystemInput(draft: ChatDraft): Boolean {
        if (!canStartInput(draft)) return false
        systemInput = draft
        return true
    }
    internal fun finishSystemInput(draft: ChatDraft): Boolean {
        if (systemInput !== draft) return false
        systemInput = null
        return isCurrent(draft)
    }
    fun cancelInput() {
        systemInput = null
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
                if (target === editor && isCurrent(editor) && !text.isNullOrBlank()) editor.insert(text)
            } catch (e: CancellationException) { throw e }
            catch (e: SpeechException) {
                if (target === editor) editor.error = when (e.error) {
                    SpeechError.NO_AUDIO -> "没有听到声音，请靠近麦克风再试。"
                    SpeechError.NOT_CONFIGURED, SpeechError.INVALID_ENDPOINT, SpeechError.INVALID_CREDENTIALS -> "请在语音设置中检查识别服务和密钥。"
                    SpeechError.NETWORK -> "无法连接识别服务，请检查网络后重新录音。"
                    else -> "未能识别这段录音，请检查语音设置。"
                }
            } finally { if (target === editor) target = null }
        }
        recognition = job
        job.invokeOnCompletion { if (recognition === job) recognition = null }
        job.start()
    }
    fun autoRead(id: String, message: AgentMessage, text: String = message.content) {
        val (draft, output) = editor ?: return
        if (draft.owner == id && isCurrent(draft)) autoReadVisible(output, message, text)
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

@Composable
internal fun rememberVoiceAction(speech: ChatSpeech, draft: ChatDraft, systemInput: () -> Unit): () -> Unit {
    val context = LocalContext.current
    var requested by remember(draft) { mutableStateOf<ChatDraft?>(null) }
    val output = LocalVoiceMessages.current?.output
    if (output != null) LifecycleStartEffect(draft, output) {
        speech.enter(draft, output)
        onStopOrDispose { speech.leave(draft, output) }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val recipient = requested
        requested = null
        if (recipient === draft) {
            if (granted) speech.start(draft) else draft.error = "录音需要麦克风权限。可以在系统设置中允许，也可以使用系统识别。"
        }
    }
    return {
        if (speech.ready && !draft.saving && !speech.busy) {
            if (speech.store.config.value.asr.provider == AsrProvider.DISABLED) {
                if (speech.beginSystemInput(draft)) systemInput()
            } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) speech.start(draft)
            else {
                requested = draft
                permission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }
}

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
