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
    private var visible: ChatDraft? = null
    var ready by mutableStateOf(false)
        private set
    val busy get() = target != null && (recognition != null || engine.recording.value.phase != RecordingPhase.IDLE)
    val speakingId = combine(system.speakingId, engine.playback) { id, audio ->
        id ?: audio.sourceId?.takeIf { audio.phase == PlaybackPhase.PLAYING || audio.phase == PlaybackPhase.PAUSED || audio.phase == PlaybackPhase.LOADING }
    }.distinctUntilChanged()

    init {
        scope.launch {
            try { store.load() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { messages.error("未能读取语音设置，请在设置中检查语音服务。") }
            finally { ready = true }
        }
    }

    fun enter(draft: ChatDraft) { visible = draft }
    fun leave(draft: ChatDraft) {
        if (visible !== draft) return
        visible = null
        cancelInput()
        stop()
    }
    fun stop() {
        engine.stopPlayback()
        system.stop()
    }
    fun start(draft: ChatDraft) {
        if (!isCurrent(draft) || draft.saving || draft !== visible || busy) return
        stop()
        if (engine.startRecording()) target = draft else draft.error = "无法开始录音，请检查麦克风权限和语音服务。"
    }
    fun cancelInput() {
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
        if (visible?.owner == id) autoReadVisible(message, text)
    }
    internal fun autoReadVisible(message: AgentMessage, text: String) {
        if (!store.config.value.autoSpeak || busy || !ready) return
        if (engine.playback.value.phase in listOf(PlaybackPhase.LOADING, PlaybackPhase.PLAYING, PlaybackPhase.PAUSED) || system.speakingId.value != null) return
        if (text.isNotBlank() && store.config.value.tts.provider != TtsProvider.DISABLED) toggle(message, text)
    }
    fun toggle(message: AgentMessage, text: String = message.content) {
        if (busy || !ready) return
        val audio = engine.playback.value
        val playing = system.speakingId.value == message.id || (audio.sourceId == message.id &&
            audio.phase in listOf(PlaybackPhase.LOADING, PlaybackPhase.PLAYING, PlaybackPhase.PAUSED))
        stop()
        if (playing || text.isBlank()) return
        when (store.config.value.tts.provider) {
            TtsProvider.SYSTEM -> if (!system.speak(message.id, text, rate())) messages.toast("系统朗读不可用，请检查文字转语音设置。")
            TtsProvider.DISABLED -> messages.toast("请先在语音设置中开启朗读。")
            else -> if (!engine.speak(text, message.id)) messages.toast("无法朗读这条消息，请检查语音服务。")
        }
    }
}

@Composable
internal fun rememberVoiceAction(speech: ChatSpeech, draft: ChatDraft, systemInput: () -> Unit): () -> Unit {
    val context = LocalContext.current
    var requested by remember(draft) { mutableStateOf<ChatDraft?>(null) }
    LifecycleStartEffect(draft, speech) {
        speech.enter(draft)
        onStopOrDispose { speech.leave(draft) }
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
            speech.stop()
            if (speech.store.config.value.asr.provider == AsrProvider.DISABLED) systemInput()
            else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) speech.start(draft)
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
            speech.engine::setSpeed, speech::stop)
    }
}
