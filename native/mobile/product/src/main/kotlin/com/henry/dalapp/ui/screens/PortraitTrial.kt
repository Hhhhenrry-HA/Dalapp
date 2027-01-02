package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.AttachmentImage
import kotlinx.coroutines.*

@Composable
internal fun PortraitTrial(
    resident: AndroidResident, owner: String, collection: WirePortraitCollection,
    settings: () -> Unit, use: (TrialDrawing) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val cache = LocalContext.current.cacheDir
    var open by remember { mutableStateOf(false) }
    var scene by remember { mutableStateOf("") }
    var channel by remember { mutableStateOf<WireChannelState?>(null) }
    var textOnly by remember { mutableStateOf(false) }
    var issue by remember { mutableIntStateOf(0) }
    var results by remember { mutableStateOf(emptyList<TrialDrawing>()) }
    val preview = remember(owner) { PreviewAction() }
    DisposableEffect(results) {
        val batch = results
        onDispose { batch.forEach { it.discard() } }
    }
    OutlinedButton({ open = true }, enabled = !preview.busy) { Text(stringResource(R.string.friend_trial)) }
    if (!open) return
    LaunchedEffect(collection, owner) {
        issue = 0
        textOnly = false
        channel = null
        try {
            val options = resident.read {
                WireChannelState.read(tools(WireToolCommand.Channels(WireKind.Image, recipient(owner))))
            }
            when (options.trial) {
                WireTrial.Allowed -> channel = options
                WireTrial.Unauthorized -> issue = R.string.draw_allow_friend
                WireTrial.Unavailable -> issue = R.string.friend_trial_no_config
                null -> issue = R.string.friend_trial_config_failed
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { issue = R.string.friend_trial_config_failed }
    }
    val available = channel
    val photos = collection.photos
    val count = minOf(photos.size, available?.portrait_limit ?: 0)
    val usePhotos = photos.isNotEmpty() && !textOnly
    val busy = preview.busy
    fun dismiss() { if (!preview.busy) { open = false; results = emptyList() } }
    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(stringResource(R.string.friend_trial)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (available != null) {
                    val service = checkNotNull(available.current)
                    val model = (service.config as WireToolFields.Image).profile.model
                    Text(stringResource(R.string.friend_trial_body, stringResource(service.provider.providerLabel), model))
                    OutlinedTextField(scene, { scene = it }, enabled = !busy,
                        label = { Text(stringResource(R.string.friend_trial_scene)) },
                        placeholder = { Text(stringResource(R.string.friend_trial_scene_hint)) })
                    if (photos.isNotEmpty()) {
                        if (count == 0) Text(stringResource(R.string.friend_trial_unsupported))
                        else if (usePhotos) {
                            Text(stringResource(R.string.friend_trial_send_refs, count))
                            if (available.surcharge) Text(stringResource(R.string.draw_novel_portrait_fee))
                        }
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Checkbox(textOnly, { textOnly = it }, enabled = !busy)
                            Text(stringResource(R.string.friend_trial_text_only))
                        }
                    }
                }
                if (busy) LinearProgressIndicator()
                if (issue != 0) Text(stringResource(issue), color = MaterialTheme.colorScheme.error)
                if (results.isNotEmpty()) Text(stringResource(R.string.friend_trial_result))
                for (drawing in results) {
                    AttachmentImage(drawing.attachment, 240.dp)
                    TextButton({ use(drawing) }, enabled = !busy) { Text(stringResource(R.string.friend_portrait_use)) }
                }
                TextButton({ dismiss(); settings() }, enabled = !busy) { Text(stringResource(R.string.friend_trial_settings)) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && scene.isNotBlank() && available != null && (!usePhotos || count > 0), onClick = {
                val config = checkNotNull(available)
                issue = 0
                preview.start(scope) {
                    try {
                        val request = resident.read {
                            WireToolPreview.Portrait(recipient(owner), collection.revision,
                                WireChannelSelection(config.selected, config.stamp), scene, usePhotos)
                        }
                        results = resident.trial(request, cache)
                    } catch (e: CancellationException) { issue = R.string.friend_trial_stopped; throw e }
                    catch (e: Exception) {
                        issue = when (e.bindingCode()) {
                            "stale" -> R.string.network_edit_stale
                            "denied" -> R.string.draw_allow_friend
                            "unconfirmed" -> R.string.ext_check
                            else -> R.string.friend_trial_failed
                        }
                    }
                }
            }) { Text(stringResource(R.string.friend_trial_start)) }
        },
        dismissButton = {
            TextButton({ if (preview.busy) preview.stop() else dismiss() }) {
                Text(stringResource(if (busy) R.string.friend_trial_stop else android.R.string.cancel))
            }
        }
    )
}
