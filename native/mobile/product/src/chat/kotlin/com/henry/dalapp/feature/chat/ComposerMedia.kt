package com.henry.dalapp.feature.chat

import com.henry.dalapp.contract.resident.*

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import com.henry.dalapp.speech.AsrProvider
import com.henry.dalapp.speech.LocalAudio
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.core.content.FileProvider
import com.henry.dalapp.R
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.integration.assistantDeviceUnlocked
import com.henry.dalapp.mobile.PhoneHome
import com.henry.dalapp.mobile.attachmentIssue
import com.henry.dalapp.mobile.copyOwnerInput
import com.henry.dalapp.mobile.prepareAttachment
import com.henry.dalapp.storage.attachment
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** Android grants may expire on process death. Finish the private copy before
 * exposing an attachment to the editor. Labels are never filesystem paths. */
private suspend fun stage(
    home: PhoneHome, label: String?, type: String?, shared: Boolean = false, open: () -> InputStream,
): MessageAttachment {
    val prepared = home.prepareAttachment(label, type)
    val file = home.incoming(prepared.id)
    require(file.createNewFile())
    return try {
        open().use { input ->
            file.outputStream().use { stream ->
                input.copyOwnerInput(stream)
                stream.fd.sync()
            }
        }
        val info = home.command(Command.InspectAttachment(prepared, shared))
        WireAttachment.read(info).attachment().copy(localPath = file.path)
    } catch (e: Exception) {
        try {
            home.command(Command.DiscardShare(listOf(prepared.id)))
        } catch (cleanup: Exception) {
            // The device store retains the reservation for recovery on reopen.
            e.addSuppressed(cleanup)
        }
        throw e
    }
}

private suspend fun Context.import(home: PhoneHome, uri: Uri): MessageAttachment {
    require(uri.scheme == "content" && uri.authority != "$packageName.fileprovider")
    return readAttachment(home, uri)
}

internal suspend fun EditorDraft.attachWorkspace(context: Context, uri: Uri) {
    require(uri.scheme == "content" && uri.authority == "${context.packageName}.fileprovider")
    val home = resident.read { this }
    var unclaimed: MessageAttachment? = null
    try {
        attachDocument {
            withContext(Dispatchers.IO) { context.readAttachment(home, uri).also { unclaimed = it } }
                .also { unclaimed = null }
        }
    } finally {
        // Cancellation can discard the IO result before it reaches the editor.
        unclaimed?.let { copy -> withContext(NonCancellable) {
            resident.read { command(Command.DiscardShare(listOf(copy.id))) }
        } }
    }
}

internal suspend fun Context.readAttachment(home: PhoneHome, uri: Uri, shared: Boolean = false): MessageAttachment {
    val resolver = contentResolver
    val label = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }
    return stage(home, label, resolver.getType(uri), shared) {
        checkNotNull(resolver.openInputStream(uri))
    }
}

internal class CaptureRequest(val entry: com.henry.dalapp.integration.PhoneEntry, val consumed: () -> Unit)
internal val LocalCapture = staticCompositionLocalOf<CaptureRequest?> { null }

@Composable
internal fun rememberComposerMedia(draft: EditorDraft, leave: () -> Unit): ComposerMedia = key(draft.address) {
    if (draft.owner == draft.address) com.henry.dalapp.integration.UnsentReply(draft)
    val context = LocalContext.current
    var camera by rememberSaveable { mutableStateOf<String?>(null) }
    var address by rememberSaveable { mutableStateOf<String?>(null) }
    fun accept() = (address == draft.address).also { address = null }
    fun receive(uris: List<Uri>, capture: File? = null) {
        if (!accept() || (uris.isEmpty() && capture == null)) return
        draft.importing = true
        draft.scope.launch {
            val staged = mutableListOf<MessageAttachment>()
            try {
                val home = draft.resident.read { this }
                withContext(Dispatchers.IO) {
                    if (capture != null) {
                        staged.add(stage(home, capture.name, "image/jpeg") { capture.inputStream() })
                    } else for (uri in uris.distinct()) {
                        ensureActive()
                        staged.add(context.import(home, uri))
                    }
                }
                draft.attach(staged)
                // The editor owns these files now, even before its asynchronous save.
                staged.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                draft.error = e.attachmentIssue(R.string.composer_retry_attachment_capture)
            } finally {
                if (staged.isNotEmpty()) withContext(NonCancellable) {
                    try {
                        draft.resident.read { command(Command.DiscardShare(staged.map { it.id })) }
                    } catch (_: Exception) {
                        draft.error = R.string.resident_failed
                    }
                }
                if (capture != null && !capture.delete()) draft.error = R.string.resident_failed
                draft.importing = false
            }
        }
    }
    val gallery = rememberLauncherForActivityResult(PickMultipleVisualMedia()) { receive(it) }
    val files = rememberLauncherForActivityResult(OpenMultipleDocuments()) { receive(it) }
    val take = rememberLauncherForActivityResult(TakePicture()) { ok ->
        val shot = camera?.let(::File)
        camera = null
        if (ok && shot != null) receive(emptyList(), shot)
        else {
            address = null
            if (shot != null && !shot.delete()) draft.error = R.string.resident_failed
        }
    }
    val audio = LocalAudio.current
    val scope = rememberCoroutineScope()
    val state by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val window = LocalWindowInfo.current
    var startingVoice by remember(draft) { mutableStateOf<Job?>(null) }
    var microphone by remember(draft) { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    val permission = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        microphone?.complete(granted)
    }
    // The permission dialog can pause this editor. Leaving the app or the
    // conversation must instead discard the click, including after recreation.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { if (microphone == null) startingVoice?.cancel() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { startingVoice?.cancel() }
    fun focused() = state == Lifecycle.State.RESUMED && window.isWindowFocused
    fun canRecord() = focused() && audio.visible && !audio.busy &&
        !draft.loading && !draft.importing && assistantDeviceUnlocked(context)
    suspend fun readyForVoice(): Boolean {
        // The menu or Android's permission dialog can still hold focus.
        if (!focused() && assistantDeviceUnlocked(context)) {
            withTimeoutOrNull(2_000) { snapshotFlow { focused() }.first { it } }
        }
        return canRecord()
    }
    val voice = rememberLauncherForActivityResult(StartActivityForResult()) { result ->
        if (accept() && result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!spoken.isNullOrBlank()) draft.insert(spoken) else draft.error = R.string.composer_retry_voice_capture
        }
    }
    fun start(issue: Int, action: () -> Unit) {
        leave()
        if (address != null || audio.busy || startingVoice != null) {
            draft.error = R.string.composer_capture_busy
            return
        }
        address = draft.address
        try {
            action()
        } catch (_: Exception) {
            address = null
            draft.error = issue
            camera?.let { File(it).delete() }
            camera = null
        }
    }
    val media = ComposerMedia(
        draft.address,
        { start(R.string.composer_image_picker_unavailable) { gallery.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) } },
        { start(R.string.composer_file_picker_unavailable) { files.launch(arrayOf("*/*")) } },
        {
            start(R.string.composer_camera_unavailable) {
                val directory = File(context.cacheDir, "camera")
                check(directory.isDirectory || directory.mkdirs())
                val file = File.createTempFile("photo-", ".jpg", directory)
                camera = file.path
                take.launch(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file))
            }
        },
        {
            if (startingVoice == null && !audio.busy && address == null) scope.launch(start = CoroutineStart.UNDISPATCHED) {
                startingVoice = currentCoroutineContext().job
                try {
                    when (draft.error) {
                        R.string.chat_speech_error_mic_permission, R.string.composer_retry_voice_capture,
                        R.string.chat_speech_recording_error, R.string.composer_system_voice_unavailable -> draft.error = null
                    }
                    val config = audio.binding.load()
                    if (!readyForVoice()) {
                        draft.error = R.string.composer_retry_voice_capture
                        return@launch
                    }
                    leave()
                    audio.player.stopPlayback()
                    if (config.input == AsrProvider.SYSTEM) {
                        startingVoice = null
                        start(R.string.composer_system_voice_unavailable) {
                            voice.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM))
                        }
                        return@launch
                    }
                    fun granted() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    if (!granted()) {
                        val answer = CompletableDeferred<Boolean>()
                        microphone = answer
                        val allowed = try {
                            permission.launch(Manifest.permission.RECORD_AUDIO)
                            answer.await()
                        } finally { microphone = null }
                        if (!allowed) {
                            draft.error = R.string.chat_speech_error_mic_permission
                            return@launch
                        }
                        if (!readyForVoice() || audio.binding.load().revision != config.revision || !canRecord()) {
                            draft.error = R.string.composer_retry_voice_capture
                            return@launch
                        }
                        if (!granted()) {
                            draft.error = R.string.chat_speech_error_mic_permission
                            return@launch
                        }
                        audio.player.stopPlayback()
                    }
                    audio.mic.start(config.revision)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { address = null; draft.error = R.string.chat_speech_recording_error }
                finally { startingVoice = null }
            }
        },
    )
    val request = LocalCapture.current
    if (request != null && request.entry.target == draft.address) {
        var dispatched by remember(request.entry) { mutableStateOf(false) }
        val mic by audio.mic.recording.collectAsState()
        val available = focused() &&
            !draft.loading && !draft.importing && address == null && startingVoice == null &&
            mic.phase == com.henry.dalapp.speech.RecordingPhase.IDLE
        LaunchedEffect(request.entry, available, dispatched) {
            if (!available) return@LaunchedEffect
            if (dispatched) request.consumed()
            else {
                dispatched = true
                when (request.entry.capture) {
                    "camera" -> media.takePhoto?.invoke()
                    "voice" -> media.voiceInput?.invoke()
                }
            }
        }
    }
    media
}
