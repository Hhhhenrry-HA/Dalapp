package com.henry.dalapp.feature.chat

import com.henry.dalapp.contract.resident.*

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.mobile.*
import com.henry.dalapp.storage.*
import com.henry.dalapp.ui.chat.*
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.markdown.CopyFeedback
import com.henry.dalapp.ui.markdown.MarkdownText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

@Composable
internal fun ReleasedParts(
    resident: AndroidResident, ref: TurnRef, audience: WireAudience, targets: Map<String, String>? = null,
    withoutBody: AgentMessage? = null,
) = key(ref, audience) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var receipt by remember { mutableStateOf<WireReply?>(null) }
    var failure by remember { mutableStateOf<Int?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(ref, retry) {
        failure = null
        try {
            receipt = resident.released(ref, audience)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e.chatIssue()
        }
    }
    val voice = receipt?.parts?.any { (it as? WirePart.File)?.value?.kind == "audio" } == true
    if (!voice) TextButton({ if (failure != null) retry++ else expanded = !expanded }) {
        Icon(Icons.Rounded.AttachFile, null)
        Text(stringResource(if (failure != null) R.string.memory_retry else R.string.resident_released))
    }
    failure?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
    if (expanded || voice) {
        receipt?.let { current ->
            if (withoutBody != null && current.parts.any { it is WirePart.Text }) {
                val audio = com.henry.dalapp.speech.LocalAudio.current
                val source = com.henry.dalapp.speech.SpeechDelivery(ref.run, audience)
                IconButton({ audio.play(withoutBody, ref.owner, source) }) {
                    val playing = audio.player.active == withoutBody.id
                    Icon(if (playing) Icons.Rounded.Stop else Icons.Rounded.VolumeUp,
                        stringResource(if (playing) R.string.chat_speech_stop else R.string.chat_media_read))
                }
            }
            for ((position, part) in current.parts.withIndex()) {
                key(position) {
                    when (part) {
                        is WirePart.Text -> SelectionContainer { Text(part.value) }
                        is WirePart.File -> DeliveryFile(resident, ref, part.value, current, position, targets)
                    }
                }
            }
        }
    }
}

@Composable
internal fun WrittenVersions(chat: LocalChat, run: Long) = key(chat.address, run) {
    val ref = TurnRef(chat.owner, run, chat.thread?.id)
    var expanded by rememberSaveable { mutableStateOf(false) }
    TextButton({ expanded = !expanded }) { Text(stringResource(R.string.resident_versions)) }
    if (expanded) {
        var versions by remember { mutableStateOf<List<WireFileVersion>?>(null) }
        var failure by remember { mutableStateOf<Int?>(null) }
        LaunchedEffect(ref) {
            try {
                versions = chat.resident.read {
                    command(Command.WrittenFiles(recipient(ref.owner), run)).jsonArray.map { WireFileVersion.read(it) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.chatIssue()
            }
        }
        failure?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        versions?.let { files ->
            if (files.isEmpty()) Text(stringResource(R.string.resident_no_versions))
            for (file in files) key(file) { DeliveryFile(chat.resident, ref, file, null, 0) }
        }
    }
}

@Composable
internal fun DeliveryFile(
    resident: AndroidResident,
    ref: TurnRef,
    file: WireFileVersion,
    receipt: WireReply?,
    position: Int,
    targets: Map<String, String>? = null,
) {
    val drawing = remember(file) {
        file.image?.drawing(file.path, file.size.toLong())?.copy(id = file.id, sha256 = file.digest)
    }
    val name = drawing?.name ?: file.path
    val context = LocalContext.current
    if (file.kind == "audio") {
        val transcript = receipt?.transcripts?.get(file.id)
        VoicePill(file.id, name, file.size.toLong(), transcript) { resident.fileBytes(ref, file, receipt, position) }
        return
    }
    val scope = rememberCoroutineScope()
    val window = LocalWindowInfo.current
    var saving by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Int?>(null) }
    var preview by remember { mutableStateOf<List<Material>?>(null) }
    val kind = file.kind
    val document = if (kind == "text" || kind == "image") null else documentMime(name, kind)
    val mime = drawing?.mimeType ?: document ?: if (kind == "text") "text/plain" else "application/octet-stream"
    val save = rememberLauncherForActivityResult(SaveLocalDocument(mime)) { result ->
        if (result == null) saving = false
        else scope.launch {
            try {
                context.saveDocument(result.getOrThrow(), { window.isWindowFocused }) {
                    resident.fileBytes(ref, file, receipt, position)
                }
                feedback = R.string.resident_saved
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                feedback = R.string.resident_delivery_error
            } finally {
                saving = false
            }
        }
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Text(stringResource(R.string.resident_file_label, name, file.revision))
            if (drawing != null) {
                com.henry.dalapp.ui.screens.DrawingWithPortrait(resident, drawing, if (targets == null) ref.owner else null, targets.orEmpty(), load = {
                    val bytes = resident.fileBytes(ref, file, receipt, position)
                    withContext(Dispatchers.IO) {
                        val directory = java.io.File(context.cacheDir, "attachments")
                        check(directory.isDirectory || directory.mkdirs())
                        java.io.File(directory, drawing.sha256).apply { writeBytes(bytes) }
                    }
                })
            }
            Row {
                if (document != null) DocumentTextButton(name) {
                    resident.fileBytes(ref, file, receipt, position)
                }
                else if (drawing == null && (kind == "image" || kind == "text")) TextButton({
                    if (preview != null) preview = null else scope.launch {
                        try {
                            feedback = null
                            val bytes = resident.fileBytes(ref, file, receipt, position)
                            preview = withContext(Dispatchers.Default) { buildList { preview(kind, bytes) } }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            feedback = R.string.resident_delivery_error
                        }
                    }
                }, enabled = !saving) {
                    Text(stringResource(if (preview == null) R.string.resident_attached else R.string.tool_close))
                }
                TextButton({
                    saving = true
                    feedback = null
                    try {
                        save.launch(name.substringAfterLast('/'))
                    } catch (_: android.content.ActivityNotFoundException) {
                        saving = false
                        feedback = R.string.composer_file_picker_unavailable
                    }
                }, enabled = !saving) { Text(stringResource(R.string.resident_save_file)) }
            }
            preview?.let { items ->
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) { items.forEach { it.Render() } }
            }
            if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            feedback?.let { Text(stringResource(it)) }
        }
    }
}
