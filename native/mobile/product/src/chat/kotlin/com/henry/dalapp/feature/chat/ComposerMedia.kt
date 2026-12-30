package com.henry.dalapp.feature.chat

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
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.core.content.FileProvider
import com.henry.dalapp.R
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.mobile.PhoneHome
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.*

/** Android grants may expire on process death. Finish the private copy before
 * exposing an attachment to the editor. Labels are never filesystem paths. */
private fun stage(home: PhoneHome, label: String, type: String, input: InputStream, shared: Boolean = false): MessageAttachment {
    val id = UUID.randomUUID().toString()
    val file = home.incoming(id)
    require(file.createNewFile())
    return try {
        var size = 0L
        file.outputStream().use { stream ->
            val block = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(block)
                if (count < 0) break
                size += count
                require(size <= MessageAttachment.MAX_BYTES)
                stream.write(block, 0, count)
            }
            stream.fd.sync()
        }
        val info = home.command("inspect_attachment") {
            put("id", id)
            put("name", label)
            put("mime", type)
            put("shared", shared)
        }
        Json.decodeFromJsonElement<MessageAttachment>(info).copy(localPath = file.path)
    } catch (e: Exception) {
        if (!file.delete()) e.addSuppressed(java.io.IOException())
        throw e
    }
}

private fun Context.import(home: PhoneHome, uri: Uri): MessageAttachment {
    require(uri.scheme == "content" && uri.authority != "$packageName.fileprovider")
    return readAttachment(home, uri)
}

internal suspend fun EditorDraft.attachWorkspace(context: Context, uri: Uri) {
    require(uri.scheme == "content" && uri.authority == "${context.packageName}.fileprovider")
    val home = resident.read { this }
    attachDocument { withContext(Dispatchers.IO) { context.readAttachment(home, uri) } }
}

internal fun Context.readAttachment(home: PhoneHome, uri: Uri, shared: Boolean = false): MessageAttachment {
    val resolver = contentResolver
    val label = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }
    val mime = resolver.getType(uri) ?: "application/octet-stream"
    return checkNotNull(resolver.openInputStream(uri)).use {
        stage(home, requireNotNull(label).checkedLabel(), mime, it, shared)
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
            try {
                val home = draft.resident.read { this }
                withContext(Dispatchers.IO) {
                    val files = if (capture != null) listOf(
                        capture.inputStream().use {
                            stage(home, capture.name, "image/jpeg", it)
                        }
                    ) else uris.distinct().map { context.import(home, it) }
                    withContext(Dispatchers.Main) { draft.attach(files) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                draft.error = R.string.composer_retry_attachment_capture
            } finally {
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
    var loadingVoice by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        address = null
        if (!granted) draft.error = R.string.chat_speech_error_mic_permission
    }
    val voice = rememberLauncherForActivityResult(StartActivityForResult()) { result ->
        if (accept() && result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!spoken.isNullOrBlank()) draft.insert(spoken) else draft.error = R.string.composer_retry_voice_capture
        }
    }
    fun start(issue: Int, action: () -> Unit) {
        leave()
        if (address != null || audio.busy || loadingVoice) {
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
            if (!loadingVoice && !audio.busy && address == null) scope.launch(start = CoroutineStart.UNDISPATCHED) {
                loadingVoice = true
                try {
                    val config = audio.binding.load()
                    if (!audio.visible) return@launch
                    leave()
                    audio.player.stopPlayback()
                    when {
                        config.input == AsrProvider.SYSTEM -> {
                            loadingVoice = false
                            start(R.string.composer_system_voice_unavailable) {
                                voice.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM))
                            }
                        }
                        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED -> {
                            address = draft.address
                            permission.launch(Manifest.permission.RECORD_AUDIO)
                        }
                        else -> audio.mic.start(config.revision)
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { address = null; draft.error = R.string.chat_speech_recording_error }
                finally { loadingVoice = false }
            }
        },
    )
    val request = LocalCapture.current
    if (request != null && request.entry.target == draft.address) {
        var dispatched by remember(request.entry) { mutableStateOf(false) }
        val state by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
        val mic by audio.mic.recording.collectAsState()
        val available = state == Lifecycle.State.RESUMED && LocalWindowInfo.current.isWindowFocused &&
            !draft.loading && !draft.importing && address == null && !loadingVoice &&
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
