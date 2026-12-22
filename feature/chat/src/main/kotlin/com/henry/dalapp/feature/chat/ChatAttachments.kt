package com.henry.dalapp.feature.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.hostedAttachmentExtension
import com.henry.dalapp.ui.components.AttachmentFileChip
import com.henry.dalapp.speech.PlaybackPhase
import com.henry.dalapp.ui.components.DalappIconButton
import com.henry.dalapp.ui.components.FileDelivery
import com.henry.dalapp.ui.components.FileDeliveryDialog
import com.henry.dalapp.ui.components.MessageAttachmentsView
import kotlinx.coroutines.CancellationException
import java.io.File
import kotlin.math.roundToLong

internal val MessageAttachment.isVoiceMessage: Boolean
    get() = kind == AttachmentKind.BINARY && (mimeType == "audio/mpeg" || mimeType == "audio/wav")

/** Only valid descriptors without a local file can be resolved by the hosted attachment loader. */
internal val MessageAttachment.isHostedMedia: Boolean
    get() = hostedAttachmentExtension() != null

@Composable
internal fun ChatAttachments(
    attachments: List<MessageAttachment>,
    alignEnd: Boolean = false,
    onSaveImage: ((MessageAttachment) -> Unit)? = null,
    shareImages: Boolean = false,
    deliverFiles: Boolean = false,
) {
    if (attachments.isEmpty()) return
    val hostedLoader = LocalHostedMedia.current
    val player = LocalVoiceMessages.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start) {
        for (attachment in attachments) key(attachment.id) {
            val hosted = attachment.isHostedMedia
            val loader = if (hosted) hostedLoader else ::localMediaFile
            when {
                loader == null -> AttachmentFileChip(attachment)
                deliverFiles && !hosted && attachment.kind != AttachmentKind.IMAGE ->
                    AttachmentFileActions(attachment, loader, showFileName = true)
                attachment.isVoiceMessage && player != null && (!hosted || attachment.transcript.isNotBlank()) ->
                    VoiceBubble(attachment, player, loader)
                hosted && attachment.kind == AttachmentKind.IMAGE -> HostedImage(attachment, loader, alignEnd)
                hosted -> AttachmentFileActions(attachment, loader, showFileName = true)
                else -> {
                    MessageAttachmentsView(listOf(attachment), alignEnd, onSaveImage)
                    if (shareImages && attachment.kind == AttachmentKind.IMAGE) AttachmentFileActions(attachment, loader)
                }
            }
        }
    }
}

@Composable
private fun HostedImage(attachment: MessageAttachment, loader: ChatMediaLoader, alignEnd: Boolean) = key(loader) {
    var attempt by remember(attachment.id) { mutableStateOf(0) }
    val result by produceState<Result<File>?>(null, attachment, attempt) {
        value = null
        value = try { Result.success(loader(attachment)) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
    }
    val file = result?.getOrNull()
    if (file != null) {
        MessageAttachmentsView(listOf(attachment.copy(localPath = file.absolutePath)), alignEnd)
    } else if (result == null) {
        Text(stringResource(R.string.chat_media_loading), style = MaterialTheme.typography.labelMedium)
    } else {
        TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.chat_media_retry)) }
    }
    AttachmentFileActions(attachment, loader)
}

@Composable
private fun VoiceBubble(attachment: MessageAttachment, player: VoiceMessages, load: ChatMediaLoader) {
    val state = player.state.takeIf { it.sourceId == attachment.id }
    val phase = state?.phase
    var transcript by rememberSaveable(attachment.id) { mutableStateOf(false) }
    var scrub by remember(attachment.id, phase) { mutableStateOf<Float?>(null) }
    val duration = state?.durationMs ?: 0L
    val position = state?.positionMs ?: 0L
    val playing = phase == PlaybackPhase.PLAYING
    val loading = phase == PlaybackPhase.LOADING
    val progress = scrub ?: if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val action = when (phase) {
                    PlaybackPhase.PLAYING -> R.string.chat_media_pause
                    PlaybackPhase.PAUSED -> R.string.chat_media_resume
                    PlaybackPhase.LOADING -> R.string.chat_speech_cancel
                    else -> R.string.chat_media_play
                }
                DalappIconButton(when {
                    playing -> Icons.Rounded.Pause
                    loading -> Icons.Rounded.Close
                    else -> Icons.Rounded.PlayArrow
                }, stringResource(action), { player.toggle(attachment, load) })
                Text(stringResource(R.string.chat_media_voice), Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall)
                if (duration > 0L) {
                    Text(speechClock((progress * duration).roundToLong()) + " / " + speechClock(duration),
                        style = MaterialTheme.typography.labelMedium)
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (duration > 0 && (playing || phase == PlaybackPhase.PAUSED)) {
                val progressLabel = stringResource(R.string.chat_media_progress)
                val progressValue = speechClock((progress * duration).roundToLong())
                Slider(value = progress, onValueChange = { scrub = it }, onValueChangeFinished = {
                    scrub?.let { player.seekTo((it * duration).roundToLong()) }
                    scrub = null
                }, modifier = Modifier.semantics {
                    contentDescription = progressLabel
                    stateDescription = progressValue
                })
            }
            if (phase == PlaybackPhase.ERROR) Text(stringResource(R.string.chat_media_error),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
            Row {
                if (attachment.transcript.isNotBlank()) {
                    TextButton(onClick = { transcript = !transcript }) {
                        Text(stringResource(if (transcript) R.string.chat_media_hide_text else R.string.chat_media_show_text))
                    }
                }
                AttachmentFileActions(attachment, load)
            }
            if (transcript && attachment.transcript.isNotBlank()) SelectionContainer {
                Text(attachment.transcript, Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun AttachmentFileActions(attachment: MessageAttachment, load: ChatMediaLoader, showFileName: Boolean = false) {
    val context = LocalContext.current
    var delivery by rememberSaveable(attachment.id, load) { mutableStateOf(false) }
    val actionLabel = stringResource(R.string.chat_media_save_share)
    if (showFileName) {
        AttachmentFileChip(attachment, Modifier.clickable(role = Role.Button, onClickLabel = actionLabel) { delivery = true })
    } else {
        TextButton(onClick = { delivery = true }) { Text(actionLabel) }
    }
    if (delivery) FileDeliveryDialog(attachment.name, load = {
        val source = load(attachment)
        FileDelivery.stage(context, attachment.name, attachment.mimeType) { output ->
            source.inputStream().use { FileDelivery.copy(it, output) }
        }
    }, onDismiss = { delivery = false })
}
