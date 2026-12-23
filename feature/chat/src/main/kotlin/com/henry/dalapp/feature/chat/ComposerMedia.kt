package com.henry.dalapp.feature.chat

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.speech.AsrProvider
import java.io.IOException
import java.util.UUID

internal enum class CaptureKind { IMAGES, FILES, CAMERA, VOICE }

// Dictation started by an open group editor returns text, not a command to start recording.
private fun SystemDestination.acceptsCapture(kind: CaptureKind) = when (kind) {
    CaptureKind.VOICE -> true
    CaptureKind.CAMERA -> capture
    CaptureKind.IMAGES, CaptureKind.FILES -> acceptsFiles
}

/** The destination is the canonical conversation key, not the selected phone assistant. */
internal data class ComposerCaptureRequest(
    val ownerKey: String,
    val kind: CaptureKind,
    val token: String,
    val speechRuntime: String,
    val cameraUri: String? = null,
) {
    fun savedFields() = listOf(ownerKey, kind.name, token, speechRuntime, cameraUri.orEmpty())

    companion object {
        fun restore(fields: List<String>) = ComposerCaptureRequest(fields[0], CaptureKind.valueOf(fields[1]),
            fields[2], fields[3], fields[4].ifEmpty { null })
    }

    // The result is always plain draft content. It can never trigger a second camera/voice launch.
    fun result(source: CaptureKind, files: List<Uri> = emptyList(), spoken: String = ""): SystemDraft? {
        if (source != kind || ownerKey.isBlank()) return null
        val valid = when (source) {
            CaptureKind.VOICE -> files.isEmpty() && spoken.isNotBlank()
            CaptureKind.CAMERA -> files.size == 1 && files.single().toString() == cameraUri && spoken.isEmpty()
            CaptureKind.IMAGES, CaptureKind.FILES -> files.isNotEmpty() && spoken.isEmpty()
        }
        if (!valid || !SystemDestination.of(ownerKey).acceptsCapture(source)) return null
        return SystemDraft(ownerKey, spoken, files, id = token)
    }
}

internal class SystemVoiceCapture(val runtime: String = UUID.randomUUID().toString()) {
    private var active: ComposerCaptureRequest? = null
    val pending get() = active != null

    fun begin(request: ComposerCaptureRequest): Boolean {
        if (pending || request.kind != CaptureKind.VOICE || request.speechRuntime != runtime) return false
        active = request
        return true
    }

    fun finish(request: ComposerCaptureRequest): Boolean {
        if (request.kind != CaptureKind.VOICE) return false
        if (request.speechRuntime != runtime) return active == null
        if (active != request) return false
        clear()
        return true
    }

    fun select(ownerKey: String) { if (active?.ownerKey != ownerKey) clear() }
    fun clear() { active = null }
}

private val CaptureRequestSaver = listSaver<ComposerCaptureRequest?, String>(
    save = { it?.savedFields().orEmpty() }, restore = { ComposerCaptureRequest.restore(it) },
)
private val CaptureResultSaver = listSaver<SystemDraft?, String>(
    save = { draft -> draft?.fields().orEmpty() }, restore = { SystemDraft.restore(it) },
)

internal fun interface CaptureLauncher {
    fun launch(owner: String, kind: CaptureKind, voice: ChatVoiceEditor?): Boolean
}
internal val LocalCaptureLauncher = staticCompositionLocalOf<CaptureLauncher> { error("Missing ComposerCaptureHost") }

/** Register once above both the device switcher and NavDisplay. Returning from an external activity
 * can recreate the process on Messages, before any editor (or even its roster) has been loaded. */
@Composable
fun ComposerCaptureHost(chat: LocalChat, content: @Composable (SystemDraft?, (String) -> Unit) -> Unit) {
    val context = LocalContext.current
    val speech = chat.speech
    // The saved-state provider reads the live FIFO at save time, not a previous composition's head.
    val queue = rememberSaveable(saver = listSaver<SystemDraftInbox, String>(
        save = { it.snapshot() }, restore = { fields -> chat.systemDraftInbox.apply { restore(fields) } },
    )) { chat.systemDraftInbox }
    var request by rememberSaveable(stateSaver = CaptureRequestSaver) { mutableStateOf<ComposerCaptureRequest?>(null) }
    var returned by rememberSaveable(stateSaver = CaptureResultSaver) { mutableStateOf<SystemDraft?>(null) }
    fun finish(kind: CaptureKind, files: List<Uri> = emptyList(), spoken: String = "") {
        val ticket = request?.takeIf { it.kind == kind } ?: return
        request = null
        if (kind == CaptureKind.VOICE && !speech.finishSystemInput(ticket)) {
            if (spoken.isNotBlank()) Toast.makeText(context, R.string.composer_retry_voice_capture, Toast.LENGTH_LONG).show()
            return
        }
        val result = ticket.result(kind, files.distinct(), spoken)
        if (result == null || result.savedSize() > MAX_SAVED_UNITS) {
            if (kind == CaptureKind.CAMERA) ticket.cameraUri?.let { discardCameraCapture(context, Uri.parse(it)) }
            if (result != null) Toast.makeText(context, R.string.composer_capture_limit, Toast.LENGTH_LONG).show()
        } else returned = result
    }
    val images = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { finish(CaptureKind.IMAGES, it) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { finish(CaptureKind.FILES, it) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        finish(CaptureKind.CAMERA, listOfNotNull(request?.cameraUri?.takeIf { success }?.let(Uri::parse)))
    }
    val recognizer = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = if (result.resultCode == Activity.RESULT_OK)
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() else null
        finish(CaptureKind.VOICE, spoken = text.orEmpty())
    }
    val launcher = remember(context, speech, images, files, camera, recognizer) {
        CaptureLauncher { owner, kind, voice ->
            fun reject(message: Int): Boolean {
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                return false
            }
            val destination = SystemDestination.of(owner)
            if (owner.isBlank() || !destination.acceptsCapture(kind)) return@CaptureLauncher reject(if (kind == CaptureKind.VOICE) R.string.composer_retry_voice_capture
                    else R.string.composer_retry_attachment_capture)
            if (request != null || returned != null || speech.busy) return@CaptureLauncher reject(R.string.composer_capture_busy)
            val ticket = ComposerCaptureRequest(owner, kind, UUID.randomUUID().toString(), speech.captureRuntime)
            if (kind == CaptureKind.VOICE && (voice == null || !speech.beginSystemInput(voice, ticket))) {
                return@CaptureLauncher reject(R.string.composer_retry_voice_capture)
            }
            request = ticket
            try {
                when (kind) {
                    CaptureKind.IMAGES -> images.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    CaptureKind.FILES -> files.launch(arrayOf("*/*"))
                    CaptureKind.CAMERA -> {
                        val uri = cameraCaptureUri(context, queue.pendingFiles())
                        request = ticket.copy(cameraUri = uri.toString())
                        camera.launch(uri)
                    }
                    CaptureKind.VOICE -> recognizer.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_PROMPT, context.getString(R.string.composer_voice_input))
                    })
                }
                true
            } catch (e: Exception) {
                if (e !is ActivityNotFoundException && e !is SecurityException && e !is IOException) throw e
                finish(kind)
                reject(when (kind) {
                    CaptureKind.IMAGES -> R.string.composer_image_picker_unavailable
                    CaptureKind.FILES -> R.string.composer_file_picker_unavailable
                    CaptureKind.CAMERA -> R.string.composer_camera_unavailable
                    CaptureKind.VOICE -> R.string.composer_system_voice_unavailable
                })
            }
        }
    }
    CompositionLocalProvider(LocalCaptureLauncher provides launcher) {
        content(returned) { id -> if (returned?.id == id) returned = null }
    }
}

internal enum class CaptureActionResult { NOT_CAPTURE, STARTED, REJECTED }

internal class ComposerMedia(
    val owner: Any,
    val pickImages: () -> Unit,
    val pickFiles: () -> Unit,
    private val launchPhoto: () -> Boolean,
    private val launchVoice: () -> Boolean,
) {
    val takePhoto: () -> Unit = { launchPhoto() }
    val voiceInput: () -> Unit = { launchVoice() }

    fun runAction(action: String?): CaptureActionResult {
        val started = when (action) {
            "camera" -> launchPhoto()
            "voice" -> launchVoice()
            else -> return CaptureActionResult.NOT_CAPTURE
        }
        return if (started) CaptureActionResult.STARTED else CaptureActionResult.REJECTED
    }
}

@Composable
internal fun rememberComposerMedia(
    owner: Any, ownerId: String, speech: ChatSpeech, canEdit: () -> Boolean, leaveEditing: () -> Unit,
    onSpeech: (String) -> Unit, onError: (String) -> Unit,
): ComposerMedia = key(ownerId) {
    val context = LocalContext.current
    val editable by rememberUpdatedState(canEdit)
    val append by rememberUpdatedState(onSpeech)
    val showError by rememberUpdatedState(onError)
    val currentContext by rememberUpdatedState(context)
    val voice = remember(owner) {
        ChatVoiceEditor(owner, { editable() }, { append(it) }, { showError(currentContext.getString(it)) })
    }
    val output = LocalVoiceMessages.current?.output
    if (output != null) LifecycleStartEffect(speech, voice, output) {
        speech.enter(voice, output, ownerId)
        onStopOrDispose { speech.leave(voice, output) }
    }
    val config by speech.store.config.collectAsStateWithLifecycle()
    val launcher = LocalCaptureLauncher.current
    // A permission grant isn't draft content. A recreated editor may use it next time, but must not start recording.
    var microphoneRequested by remember(voice) { mutableStateOf(false) }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (microphoneRequested) {
            microphoneRequested = false
            if (granted) speech.start(voice) else voice.onError(R.string.chat_speech_error_mic_permission)
        }
    }
    fun start(kind: CaptureKind): Boolean {
        if (!editable() || (kind == CaptureKind.VOICE && !speech.ready)) {
            voice.onError(if (kind == CaptureKind.VOICE) R.string.composer_retry_voice_capture else R.string.composer_retry_attachment_capture)
            return false
        }
        leaveEditing()
        if (kind != CaptureKind.VOICE || config.asr.provider == AsrProvider.DISABLED) {
            return launcher.launch(ownerId, kind, voice)
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            return speech.start(voice)
        }
        if (microphoneRequested) return false
        microphoneRequested = true
        microphone.launch(Manifest.permission.RECORD_AUDIO)
        return true
    }
    ComposerMedia(owner, { start(CaptureKind.IMAGES) }, { start(CaptureKind.FILES) },
        { start(CaptureKind.CAMERA) }, { start(CaptureKind.VOICE) })
}
