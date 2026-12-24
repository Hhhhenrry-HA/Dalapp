package com.henry.dalapp.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.writtenText
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.media.SpeechOutput
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.speech.*
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.ui.components.DalappIconButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** One recording has exactly one receiving editor. Discard it when leaving that editor. */
class ChatSpeech internal constructor(
    val store: SpeechStore,
    val engine: SpeechEngine,
    val system: SpeechOutput,
    private val scope: CoroutineScope,
    private val messages: UiMessages,
    private val string: (Int) -> String,
    private val rate: () -> Float,
    private val resolveAuthor: suspend (String) -> FriendExpression?,
    private val isCurrent: (ChatDraft) -> Boolean,
) {
    private class Editor(val draft: ChatVoiceEditor, val route: ChatReadingRoute)
    private var target: ChatVoiceEditor? = null
    private var recognition: Job? = null
    private var editor: Editor? = null
    private val systemInput = SystemVoiceCapture()
    internal val captureRuntime get() = systemInput.runtime
    var ready by mutableStateOf(false)
        private set
    val busy get() = systemInput.pending || recognition != null || engine.recording.value.phase != RecordingPhase.IDLE
    private val reader = ChatReadQueue(scope, ::play, ::stopOutput)
    internal val audio = ChatAudioCoordinator({ busy }, ::readingActive, ::stopReading, ::cancelRecording)
    val speakingId = reader.speakingId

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
        if (editor != null) stopReading()
        editor = Editor(draft, ChatReadingRoute(output, ownerKey))
    }
    internal fun leave(draft: ChatVoiceEditor, output: ChatVoiceOutput) {
        val current = editor ?: return
        if (current.draft === draft && current.route.output === output) {
            editor = null
            stopReading()
            if (target === draft) cancelRecording()
        }
    }

    private fun canEdit(draft: ChatVoiceEditor): Boolean {
        val local = draft.owner as? ChatDraft
        return draft.canEdit() && (local == null || (!local.saving && isCurrent(local)))
    }

    fun stop() = audio.stopPlayback()
    internal fun stopReading() = reader.stop()
    private fun stopOutput() {
        engine.stopPlayback()
        system.stop()
    }
    private fun readingActive() = engine.playback.value.phase.holdsPlayback || system.speakingId.value != null

    private fun canStartInput(draft: ChatVoiceEditor): Boolean {
        val current = editor ?: return false
        return ready && current.draft === draft && canEdit(draft) && audio.beforeInput(current.route.output)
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
    internal fun autoRead(conversation: String, text: ChatWrittenReply?, output: ChatVoiceOutput? = null,
                          profile: (() -> FriendExpression?)? = null) {
        val route = editor?.route?.takeIf { it.conversation == conversation && (output == null || it.output === output) } ?: return
        if (text == null || !canRead(route) || !store.config.value.autoSpeak || route.output.hasPlayback()) return
        reader.submit(ChatReadRequest(route, text, profile), automatic = true)
    }

    internal fun toggleVisible(output: ChatVoiceOutput, conversation: String, text: ChatWrittenReply?,
                               profile: (() -> FriendExpression?)? = null) {
        val route = editor?.route?.takeIf { it.output === output && it.conversation == conversation } ?: return
        if (text != null && canRead(route)) reader.submit(ChatReadRequest(route, text, profile), automatic = false)
    }

    private fun canRead(route: ChatReadingRoute): Boolean {
        val current = editor ?: return false
        if (!ready || busy || current.route !== route || !audio.isVisible(route.output)) return false
        val local = current.draft.owner as? ChatDraft
        return local == null || local.owner == null || isCurrent(local)
    }

    private suspend fun play(request: ChatReadRequest, automatic: Boolean) {
        val (route, line, profile) = request
        if (!canRead(route) || !audio.beforeRead(automatic, route.output)) return
        val initial = store.config.value
        if (automatic && (!initial.autoSpeak || initial.tts.provider == TtsProvider.DISABLED)) return
        if (!automatic && initial.tts.provider == TtsProvider.DISABLED) {
            messages.toast(string(R.string.chat_read_disabled))
            return
        }
        val author = try {
            if (line.owner == null) FriendExpression() else profile?.invoke() ?: resolveAuthor(line.owner)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        currentCoroutineContext().ensureActive()
        val config = store.config.value
        if (!canRead(route) || (automatic && !config.autoSpeak)) return
        val voice = chatReadVoice(author, config.tts)
        if (voice is ChatReadVoice.Unavailable) {
            if (!automatic || voice != ChatReadVoice.Unavailable.DISABLED) messages.toast(string(voice.message))
            return
        }
        val settings = (voice as ChatReadVoice.Ready).settings
        if (settings.provider == TtsProvider.SYSTEM) {
            if (system.speak(line.id, line.text, rate())) system.speakingId.first { it != line.id }
            else messages.toast(string(R.string.chat_read_system_unavailable))
        } else {
            if (engine.speak(line.text, line.id, settings)) {
                val end = engine.playback.first { it.sourceId != line.id || !it.phase.holdsPlayback }
                if (end.sourceId == line.id && end.phase == PlaybackPhase.ERROR) {
                    messages.toast(string(R.string.chat_read_service_failed))
                }
            } else messages.toast(string(R.string.chat_read_service_failed))
        }
    }
}

/** A synthesis candidate contains only what the author actually wrote. */
internal data class ChatWrittenReply(val id: String, val text: String, val owner: String?)

internal fun AgentMessage.writtenForSpeech(owner: String?, legacyDelivery: String? = null): ChatWrittenReply? {
    if (role != MessageRole.ASSISTANT || isStreaming) return null
    val written = legacyDelivery ?: writtenText()
    return written.takeIf(String::isNotBlank)?.let { ChatWrittenReply(id, it, owner) }
}

internal fun GroupEvent.writtenForSpeech(): ChatWrittenReply? {
    val owner = sender?.id ?: return null
    if (profile != null) return null
    return writtenText().takeIf(String::isNotBlank)?.let { ChatWrittenReply(id, it, owner) }
}

internal fun hostedSpeechProfile(devices: Collection<HostDevice>, owner: HostedId): FriendExpression? =
    devices.singleOrNull { it.paired && it.serverId == owner.server }
        ?.assistants?.singleOrNull { it.id == owner.assistant }?.expression

internal sealed interface ChatReadVoice {
    data class Ready(val settings: TtsConfig) : ChatReadVoice
    enum class Unavailable(val message: Int) : ChatReadVoice {
        DISABLED(R.string.chat_read_disabled),
        AUTHOR(R.string.chat_read_author_unavailable),
        CHANNEL(R.string.chat_read_voice_channel),
        SETTINGS(R.string.chat_read_settings_unavailable),
    }
}

internal fun chatReadVoice(author: FriendExpression?, settings: TtsConfig): ChatReadVoice = when {
    settings.provider == TtsProvider.DISABLED -> ChatReadVoice.Unavailable.DISABLED
    author == null -> ChatReadVoice.Unavailable.AUTHOR
    author.voice?.let { it.provider != settings.provider } == true -> ChatReadVoice.Unavailable.CHANNEL
    else -> author.resolveSpeech(settings)?.let { ChatReadVoice.Ready(it) } ?: ChatReadVoice.Unavailable.SETTINGS
}

internal class ChatReadingRoute(val output: ChatVoiceOutput, val conversation: String)
internal data class ChatReadRequest(val route: ChatReadingRoute, val line: ChatWrittenReply,
                                    val profile: (() -> FriendExpression?)? = null)

/** Main-thread, in-memory FIFO. A manual action or route exit clears unread audio, never the transcript. */
internal class ChatReadQueue(
    private val scope: CoroutineScope,
    private val play: suspend (ChatReadRequest, Boolean) -> Unit,
    private val stopOutput: () -> Unit,
) {
    private val status = MutableStateFlow<String?>(null)
    val speakingId = status.asStateFlow()
    private val pending = ArrayDeque<ChatReadRequest>()
    private var worker: Job? = null
    private var current: ChatReadRequest? = null
    private var autoPlaying = false

    fun submit(request: ChatReadRequest, automatic: Boolean) {
        if (automatic) {
            val active = current ?: pending.firstOrNull()
            if (active != null && (!autoPlaying || active.route !== request.route || active.sameLine(request))) return
            if (pending.any { it.sameLine(request) }) return
        } else {
            val toggleOff = (current ?: pending.firstOrNull())?.sameLine(request) == true
            stop()
            if (toggleOff) return
        }
        pending.addLast(request)
        if (worker != null) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                while (worker === self && pending.isNotEmpty()) {
                    val next = pending.removeFirst()
                    current = next
                    status.value = next.line.id
                    play(next, automatic)
                }
            } finally {
                if (worker === self) {
                    worker = null
                    current = null
                    status.value = null
                }
            }
        }
        autoPlaying = automatic
        worker = job
        job.start()
    }

    private fun ChatReadRequest.sameLine(other: ChatReadRequest) = route === other.route && line.id == other.line.id

    fun stop() {
        pending.clear()
        val previous = worker
        worker = null
        current = null
        status.value = null
        previous?.cancel()
        stopOutput()
    }
}

@Composable
internal fun MessageReadAction(isSpeaking: Boolean, onSpeak: () -> Unit) {
    DalappIconButton(
        if (isSpeaking) Icons.Rounded.StopCircle else Icons.Rounded.VolumeUp,
        stringResource(if (isSpeaking) R.string.chat_speech_stop else R.string.chat_read_start),
        onSpeak,
    )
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
