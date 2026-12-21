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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.speech.AsrProvider
import java.io.IOException

/** A result is single-use and only its original, still-live editor may claim it. */
internal class ComposerCaptureSlot<O : Any, T : Any> {
    private var request: Pair<O, T>? = null
    val pending get() = request != null

    fun begin(owner: O, value: T): Boolean {
        if (request != null) return false
        request = owner to value
        return true
    }

    fun take(owner: O): T? {
        val request = request ?: return null
        if (request.first !== owner) return null
        clear()
        return request.second
    }

    fun clearUnlessOwnedBy(owner: O) { if (request?.first !== owner) clear() }
    fun clear() { request = null }
}

internal class ComposerMedia(
    val owner: Any,
    val pickImages: () -> Unit,
    val pickFiles: () -> Unit,
    val takePhoto: () -> Unit,
    val voiceInput: () -> Unit,
    val hasVoiceConfiguration: Boolean,
) {
    fun runAction(action: String?) = when (action) {
        "camera" -> { takePhoto(); true }
        "voice" -> { voiceInput(); true }
        else -> false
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
): ComposerMedia = key(ownerId, owner) {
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
        speech.enter(voice, output)
        onStopOrDispose { speech.leave(voice, output) }
    }
    val config by speech.store.config.collectAsStateWithLifecycle()
    // Activity results survive recreation. Store only the request identity and temporary camera URI.
    var pendingOwner by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingKind by rememberSaveable { mutableStateOf<String?>(null) }
    var cameraShot by rememberSaveable { mutableStateOf<String?>(null) }
    fun begin(kind: String): Boolean {
        if (pendingKind != null || !editable()) return false
        pendingOwner = ownerId
        pendingKind = kind
        return true
    }
    fun claim(kind: String): Boolean {
        if (pendingKind != kind || pendingOwner != ownerId) return false
        pendingKind = null
        pendingOwner = null
        return true
    }
    fun finish(kind: String, uris: List<Uri>) {
        if (claim(kind) && uris.isNotEmpty()) onAttachments(uris)
    }
    val images = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { finish("images", it) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { finish("files", it) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val shot = cameraShot?.let(Uri::parse)
        cameraShot = null
        finish("camera", if (success && shot != null) listOf(shot) else emptyList())
    }
    val recognizer = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (claim("voice")) {
            val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            speech.finishSystemInput(voice, spoken.takeIf { result.resultCode == Activity.RESULT_OK })
        }
    }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (claim("microphone")) {
            if (granted) speech.start(voice) else voice.onError(R.string.chat_speech_error_mic_permission)
        }
    }
    fun launchPicker(kind: String, unavailable: Int, launch: () -> Unit) {
        if (!begin(kind)) return
        leaveEditing()
        try { launch() }
        catch (_: ActivityNotFoundException) { claim(kind); voice.onError(unavailable) }
        catch (_: SecurityException) { claim(kind); voice.onError(unavailable) }
        catch (_: IOException) { claim(kind); voice.onError(unavailable) }
    }
    ComposerMedia(
        owner = owner,
        pickImages = {
            launchPicker("images", R.string.composer_image_picker_unavailable) {
                images.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        },
        pickFiles = { launchPicker("files", R.string.composer_file_picker_unavailable) { files.launch(arrayOf("*/*")) } },
        takePhoto = {
            launchPicker("camera", R.string.composer_camera_unavailable) {
                val shot = cameraCaptureUri(context)
                cameraShot = shot.toString()
                camera.launch(shot)
            }
        },
        voiceInput = voiceInput@{
            if (!speech.ready || speech.busy || !editable() || pendingKind != null) return@voiceInput
            leaveEditing()
            if (config.asr.provider == AsrProvider.DISABLED) {
                if (!begin("voice") || !speech.beginSystemInput(voice)) { claim("voice"); return@voiceInput }
                try {
                    recognizer.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_PROMPT, context.getString(R.string.composer_voice_input))
                    })
                } catch (_: ActivityNotFoundException) {
                    claim("voice")
                    speech.finishSystemInput(voice, null)
                    voice.onError(R.string.composer_system_voice_unavailable)
                } catch (_: SecurityException) {
                    claim("voice")
                    speech.finishSystemInput(voice, null)
                    voice.onError(R.string.composer_system_voice_unavailable)
                }
            } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                speech.start(voice)
            } else if (begin("microphone")) microphone.launch(Manifest.permission.RECORD_AUDIO)
        },
        hasVoiceConfiguration = config.asr.provider != AsrProvider.DISABLED,
    )
}
