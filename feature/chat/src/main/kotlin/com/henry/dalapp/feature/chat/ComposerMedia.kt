package com.henry.dalapp.feature.chat

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.speech.AsrProvider
import java.io.IOException
import java.util.UUID

internal enum class CaptureKind { IMAGES, FILES, CAMERA, VOICE, MICROPHONE }
internal enum class CaptureDelivery { IGNORE, RETRY, DELIVER }

/** A logical destination and the exact external request, independent of the current editor object. */
internal data class ComposerCaptureRequest(
    val ownerKey: String,
    val kind: CaptureKind,
    val token: String,
    val speechRuntime: String,
) {
    fun matches(ownerKey: String, kind: CaptureKind) = this.ownerKey == ownerKey && this.kind == kind

    fun savedFields() = listOf(ownerKey, kind.name, token, speechRuntime)

    companion object {
        fun restore(fields: List<String>) = ComposerCaptureRequest(fields[0], CaptureKind.valueOf(fields[1]), fields[2], fields[3])
    }

    fun delivery(editable: Boolean, hasResult: Boolean): CaptureDelivery = when {
        !hasResult -> CaptureDelivery.IGNORE
        !editable -> CaptureDelivery.RETRY
        else -> CaptureDelivery.DELIVER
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

    /** The caller has already claimed the result from its saved, destination-specific launcher. */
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
    save = { it?.savedFields().orEmpty() },
    restore = { ComposerCaptureRequest.restore(it) },
)

internal enum class CaptureActionResult { NOT_CAPTURE, STARTED, REJECTED }

internal class ComposerMedia(
    val owner: Any,
    val pickImages: () -> Unit,
    val pickFiles: () -> Unit,
    private val launchPhoto: () -> Boolean,
    private val launchVoice: () -> Boolean,
    val hasVoiceConfiguration: Boolean,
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

/** The acquisition UI is local; the caller decides where to deliver the resulting URIs or text. */
@Composable
internal fun rememberComposerMedia(
    owner: Any,
    ownerId: String,
    speech: ChatSpeech,
    canEdit: () -> Boolean,
    leaveEditing: () -> Unit,
    onAttachments: (List<Uri>) -> Unit,
    onSpeech: (String) -> Unit,
    onError: (String) -> Unit,
): ComposerMedia {
    // The launcher's saved registration must be identical after process death, but distinct
    // between the phone draft and VPS session even when their raw IDs happen to be equal.
    val ownerKey = if (owner is ChatDraft) "phone:$ownerId" else "hosted:$ownerId"
    return key(ownerKey) { composerMediaForOwner(owner, ownerKey, speech, canEdit, leaveEditing, onAttachments, onSpeech, onError) }
}

@Composable
private fun composerMediaForOwner(
    owner: Any,
    ownerKey: String,
    speech: ChatSpeech,
    canEdit: () -> Boolean,
    leaveEditing: () -> Unit,
    onAttachments: (List<Uri>) -> Unit,
    onSpeech: (String) -> Unit,
    onError: (String) -> Unit,
): ComposerMedia {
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
        speech.enter(voice, output, ownerKey)
        onStopOrDispose { speech.leave(voice, output) }
    }
    val config by speech.store.config.collectAsStateWithLifecycle()
    // The OS owns the result until it arrives. Persist only its routing metadata and camera URI.
    var pending by rememberSaveable(stateSaver = CaptureRequestSaver) { mutableStateOf<ComposerCaptureRequest?>(null) }
    var cameraShot by rememberSaveable { mutableStateOf<String?>(null) }
    fun begin(kind: CaptureKind): ComposerCaptureRequest? {
        if (pending != null || !editable()) return null
        return ComposerCaptureRequest(ownerKey, kind, UUID.randomUUID().toString(), speech.captureRuntime)
            .also { pending = it }
    }
    fun claim(kind: CaptureKind): ComposerCaptureRequest? {
        val request = pending?.takeIf { it.matches(ownerKey, kind) } ?: return null
        pending = null
        return request
    }
    fun deliver(request: ComposerCaptureRequest, hasResult: Boolean, accept: () -> Unit) {
        when (request.delivery(editable(), hasResult)) {
            CaptureDelivery.IGNORE -> Unit
            CaptureDelivery.RETRY -> voice.onError(
                if (request.kind == CaptureKind.VOICE || request.kind == CaptureKind.MICROPHONE)
                    R.string.composer_retry_voice_capture else R.string.composer_retry_attachment_capture,
            )
            CaptureDelivery.DELIVER -> accept()
        }
    }
    fun finish(kind: CaptureKind, uris: List<Uri>) {
        val request = claim(kind) ?: return
        deliver(request, uris.isNotEmpty()) { onAttachments(uris) }
    }
    val images = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { finish(CaptureKind.IMAGES, it) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { finish(CaptureKind.FILES, it) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val request = claim(CaptureKind.CAMERA) ?: return@rememberLauncherForActivityResult
        val shot = cameraShot?.let(Uri::parse)
        cameraShot = null
        deliver(request, success && shot != null) { onAttachments(listOf(checkNotNull(shot))) }
    }
    val recognizer = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = claim(CaptureKind.VOICE) ?: return@rememberLauncherForActivityResult
        if (!speech.finishSystemInput(request)) return@rememberLauncherForActivityResult
        val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        deliver(request, result.resultCode == Activity.RESULT_OK && !spoken.isNullOrBlank()) { append(checkNotNull(spoken)) }
    }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val request = claim(CaptureKind.MICROPHONE) ?: return@rememberLauncherForActivityResult
        if (granted) deliver(request, hasResult = true) { speech.start(voice) }
        else voice.onError(R.string.chat_speech_error_mic_permission)
    }
    fun admit(kind: CaptureKind): Boolean {
        if (pending != null || speech.busy) {
            voice.onError(R.string.composer_capture_busy)
            return false
        }
        if (!editable() || (kind == CaptureKind.VOICE && !speech.ready)) {
            voice.onError(if (kind == CaptureKind.VOICE) R.string.composer_retry_voice_capture else R.string.composer_retry_attachment_capture)
            return false
        }
        return true
    }
    fun launchPicker(kind: CaptureKind, unavailable: Int, launch: () -> Unit): Boolean {
        if (!admit(kind) || begin(kind) == null) return false
        leaveEditing()
        try {
            launch()
            return true
        } catch (_: ActivityNotFoundException) {
            claim(kind)
        } catch (_: SecurityException) {
            claim(kind)
        } catch (_: IOException) {
            claim(kind)
        }
        if (kind == CaptureKind.CAMERA) cameraShot = null
        voice.onError(unavailable)
        return false
    }
    return ComposerMedia(
        owner = owner,
        pickImages = {
            launchPicker(CaptureKind.IMAGES, R.string.composer_image_picker_unavailable) {
                images.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        },
        pickFiles = { launchPicker(CaptureKind.FILES, R.string.composer_file_picker_unavailable) { files.launch(arrayOf("*/*")) } },
        launchPhoto = {
            launchPicker(CaptureKind.CAMERA, R.string.composer_camera_unavailable) {
                val shot = cameraCaptureUri(context)
                cameraShot = shot.toString()
                camera.launch(shot)
            }
        },
        launchVoice = voiceInput@{
            if (!admit(CaptureKind.VOICE)) return@voiceInput false
            leaveEditing()
            if (config.asr.provider == AsrProvider.DISABLED) {
                val request = begin(CaptureKind.VOICE) ?: return@voiceInput false
                if (!speech.beginSystemInput(voice, request)) {
                    claim(CaptureKind.VOICE)
                    voice.onError(R.string.composer_retry_voice_capture)
                    return@voiceInput false
                }
                try {
                    recognizer.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_PROMPT, context.getString(R.string.composer_voice_input))
                    })
                    true
                } catch (_: ActivityNotFoundException) {
                    claim(CaptureKind.VOICE)
                    speech.finishSystemInput(request)
                    voice.onError(R.string.composer_system_voice_unavailable)
                    false
                } catch (_: SecurityException) {
                    claim(CaptureKind.VOICE)
                    speech.finishSystemInput(request)
                    voice.onError(R.string.composer_system_voice_unavailable)
                    false
                }
            } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                speech.start(voice)
            } else if (begin(CaptureKind.MICROPHONE) != null) {
                microphone.launch(Manifest.permission.RECORD_AUDIO)
                true
            } else false
        },
        hasVoiceConfiguration = config.asr.provider != AsrProvider.DISABLED,
    )
}
