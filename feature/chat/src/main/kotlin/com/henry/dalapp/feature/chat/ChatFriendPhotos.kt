package com.henry.dalapp.feature.chat

import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.media.preparePortrait
import com.henry.dalapp.storage.AssistantPersona
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.ui.components.ChatAvatar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class PhotoUse(val title: Int, val saved: Int) {
    Avatar(R.string.chat_friend_photo_avatar, R.string.chat_friend_photo_avatar_saved),
    Portrait(R.string.chat_friend_photo_portrait, R.string.chat_friend_photo_portrait_saved),
}

private data class FriendPhotoRequest(
    val load: suspend () -> File,
    val preferredTarget: String?,
    val use: PhotoUse,
)

private val LocalFriendPhotoRequest = staticCompositionLocalOf<((FriendPhotoRequest) -> Unit)?> { null }

@Composable
internal fun FriendPhotoHost(
    conversationKey: String,
    targets: List<FriendPhotoTarget>,
    repository: DalappRepository? = null,
    fleet: HostFleet? = null,
    groupId: String? = null,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val currentTargets by rememberUpdatedState(targets)
    val store = remember(context.applicationContext, repository, fleet, conversationKey) {
        FriendPhotoStorage(context.applicationContext, repository, fleet) { it in currentTargets }
    }
    var request by remember(conversationKey) { mutableStateOf<FriendPhotoRequest?>(null) }
    val open = remember(conversationKey, focus, keyboard) {
        { value: FriendPhotoRequest ->
            focus.clearFocus(force = true)
            keyboard?.hide()
            request = value
        }
    }.takeIf { targets.isNotEmpty() }
    CompositionLocalProvider(LocalFriendPhotoRequest provides open, content = content)
    request?.let { current -> key(current) {
        FriendPhotoDialog(current, targets, groupId != null, store, onClose = { request = null })
    } }
}

@Composable
internal fun friendPhotoActions(
    enabled: Boolean,
    preferredTarget: String?,
    load: suspend () -> File,
): (@Composable (dismiss: () -> Unit) -> Unit)? {
    val open = LocalFriendPhotoRequest.current ?: return null
    if (!enabled) return null
    return { dismiss ->
        for (use in PhotoUse.entries) {
            DropdownMenuItem(
                text = { Text(stringResource(use.title)) },
                leadingIcon = { Icon(if (use == PhotoUse.Avatar) Icons.Rounded.Person else Icons.Rounded.Image, null) },
                onClick = { dismiss(); open(FriendPhotoRequest(load, preferredTarget, use)) },
            )
        }
    }
}

private data class PreparedPhoto(val bytes: ByteArray, val ref: PortraitRef, val preview: ImageBitmap)

private fun thumbnail(bytes: ByteArray): ImageBitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val edge = maxOf(bounds.outWidth, bounds.outHeight)
    var sample = 1
    while (edge / sample > 256) sample *= 2
    return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
        BitmapFactory.Options().apply { inSampleSize = sample })).asImageBitmap()
}

private suspend fun <T> photoResult(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (cancel: CancellationException) {
    // Avatar writes may be superseded by a second picker without canceling this UI coroutine.
    if (!currentCoroutineContext().isActive) throw cancel
    Result.failure(cancel)
} catch (failure: Exception) {
    Result.failure(failure)
}

@Composable
private fun FriendPhotoDialog(
    request: FriendPhotoRequest,
    targets: List<FriendPhotoTarget>,
    canChoose: Boolean,
    store: FriendPhotoStorage,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val portrait = request.use == PhotoUse.Portrait
    var selectedId by remember {
        mutableStateOf(if (canChoose) request.preferredTarget?.takeIf { id -> targets.any { it.id == id } }
            else targets.singleOrNull()?.id)
    }
    val target = targets.singleOrNull { it.id == selectedId }
    var sourceResult by remember { mutableStateOf<Result<PreparedPhoto>?>(null) }
    var sourceAttempt by remember { mutableIntStateOf(0) }
    var profileResult by remember(target) { mutableStateOf<Result<AssistantPersona>?>(null) }
    var profileAttempt by remember(target) { mutableIntStateOf(0) }
    var replacement by remember(target, profileAttempt) { mutableStateOf<String?>(null) }
    var primary by remember(target, profileAttempt) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveNotice by remember(target) { mutableStateOf<Int?>(null) }
    var needsReview by remember(target) { mutableStateOf(false) }
    LaunchedEffect(sourceAttempt) {
        sourceResult = null
        sourceResult = photoResult {
            val file = request.load()
            withContext(Dispatchers.IO) {
                val bytes = file.inputStream().use { preparePortrait(it) }
                PreparedPhoto(bytes, PortraitRef.from(bytes), thumbnail(bytes))
            }
        }
    }
    LaunchedEffect(target, portrait, profileAttempt, store) {
        if (target == null || !portrait) return@LaunchedEffect
        profileResult = null
        profileResult = photoResult { store.persona(target) }
    }

    val photo = sourceResult?.getOrNull()
    val expected = profileResult?.getOrNull()
    val refs = expected?.expression?.portraits.orEmpty()
    val existing = photo?.let { input -> refs.firstOrNull { it.id == input.ref.id } }
    val replace = expected != null && refs.size >= FriendExpression.MAX_PORTRAITS && existing == null
    val keepsFirst = existing != null && refs.firstOrNull() == existing ||
        refs.isEmpty() || replace && replacement != null && refs.firstOrNull()?.id == replacement
    val next = if (photo == null || expected == null || needsReview) null
        else revisedPortraits(refs, photo.ref, replacement, primary)
    val unchanged = next != null && next == refs
    val confirmEnabled = !saving && target != null && photo != null && (!portrait || next != null)
    val sendsImage = portrait && target?.hosted != null && existing == null
    val confirmedLabel = if (unchanged) R.string.chat_friend_photo_done
        else if (sendsImage) R.string.chat_friend_photo_send
        else R.string.chat_friend_photo_save
    fun review() {
        needsReview = false
        saveNotice = null
        profileResult = null
        profileAttempt++
    }

    AlertDialog(
        onDismissRequest = { if (!saving) onClose() },
        icon = { Icon(if (portrait) Icons.Rounded.Image else Icons.Rounded.Person, null) },
        title = { Text(stringResource(request.use.title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (photo != null) {
                    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Box(Modifier.fillMaxWidth().heightIn(min = 96.dp, max = 140.dp).padding(8.dp), contentAlignment = Alignment.Center) {
                            Image(photo.preview, stringResource(R.string.chat_friend_photo_preview),
                                modifier = if (portrait) Modifier.fillMaxWidth().height(116.dp)
                                    else Modifier.size(84.dp).clip(CircleShape),
                                contentScale = if (portrait) ContentScale.Fit else ContentScale.Crop)
                        }
                    }
                } else if (sourceResult == null) {
                    FriendPhotoStatus(R.string.chat_friend_photo_loading_image)
                } else {
                    RetryPhoto(R.string.chat_friend_photo_image_error, R.string.chat_friend_photo_retry, enabled = !saving) {
                        sourceResult = null
                        sourceAttempt++
                    }
                }
                TargetPicker(target, targets, canChoose, !saving) { selectedId = it }
                if (target != null) {
                    val policy = when {
                        !portrait -> R.string.chat_friend_photo_avatar_scope
                        sendsImage -> R.string.chat_friend_photo_remote_scope
                        target.hosted != null -> R.string.chat_friend_photo_remote_existing_scope
                        else -> R.string.chat_friend_photo_local_scope
                    }
                    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
                        Text(stringResource(policy), Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                }
                if (portrait && target != null && !needsReview) {
                    when {
                        profileResult == null -> FriendPhotoStatus(R.string.chat_friend_photo_loading_profile)
                        expected == null -> RetryPhoto(R.string.chat_friend_photo_profile_error, R.string.chat_friend_photo_retry,
                            enabled = !saving, action = ::review)
                        photo != null -> {
                            Text(stringResource(R.string.chat_friend_photo_count, refs.size, FriendExpression.MAX_PORTRAITS),
                                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
                            if (existing != null) {
                                Text(stringResource(R.string.chat_friend_photo_already_present), style = MaterialTheme.typography.bodySmall)
                            } else if (replace) {
                                Text(stringResource(R.string.chat_friend_photo_choose_replacement), style = MaterialTheme.typography.bodySmall)
                                for ((index, ref) in refs.withIndex()) key(target.id, ref.id, profileAttempt) {
                                    ReplacePhotoRow(target, index, ref, replacement == ref.id, !saving, store) { replacement = ref.id }
                                }
                            }
                            Row(Modifier.fillMaxWidth().toggleable(checked = keepsFirst || primary,
                                enabled = !saving && !keepsFirst, role = Role.Checkbox, onValueChange = { primary = it })
                                .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Checkbox(checked = keepsFirst || primary, onCheckedChange = null, enabled = !saving && !keepsFirst)
                                Text(stringResource(R.string.chat_friend_photo_primary), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
                if (saving) FriendPhotoStatus(R.string.chat_friend_photo_saving)
                saveNotice?.let { notice ->
                    if (needsReview) RetryPhoto(notice, R.string.chat_friend_photo_review, enabled = !saving, action = ::review)
                    else Text(stringResource(notice), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = confirmEnabled, onClick = save@{
                val chosen = target ?: return@save
                val input = photo ?: return@save
                if (saving) return@save
                if (unchanged) { onClose(); return@save }
                saving = true
                saveNotice = null
                scope.launch {
                    try {
                        val result = photoResult {
                            if (portrait) store.changePortrait(chosen, checkNotNull(expected), checkNotNull(next),
                                if (existing == null) mapOf(input.ref.id to input.bytes) else emptyMap())
                            else { store.changeAvatar(chosen, input.bytes); true }
                        }
                        when {
                            result.getOrNull() == true -> {
                                Toast.makeText(context, request.use.saved, Toast.LENGTH_SHORT).show()
                                onClose()
                            }
                            result.getOrNull() == false -> {
                                saveNotice = R.string.chat_friend_photo_conflict
                                needsReview = true
                            }
                            portrait && chosen.hosted != null -> {
                                saveNotice = R.string.chat_friend_photo_remote_unknown
                                needsReview = true
                            }
                            portrait -> {
                                saveNotice = R.string.chat_friend_photo_local_error
                                needsReview = true
                            }
                            else -> saveNotice = R.string.chat_friend_photo_avatar_error
                        }
                    } finally { saving = false }
                }
            }) { Text(stringResource(confirmedLabel)) }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onClose) { Text(stringResource(R.string.chat_friend_photo_cancel)) } },
    )
}

@Composable
private fun TargetPicker(
    selected: FriendPhotoTarget?,
    targets: List<FriendPhotoTarget>,
    canChoose: Boolean,
    enabled: Boolean,
    onChoose: (String) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.chat_friend_photo_recipient), style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface)
        Box {
            if (canChoose && targets.isNotEmpty()) {
                Surface(onClick = { menu = true }, enabled = enabled, modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.weight(1f)) { TargetLabel(selected, targets) }
                        Icon(Icons.Rounded.ExpandMore, null)
                    }
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    for (target in targets) key(target.id) {
                        DropdownMenuItem(text = { TargetLabel(target, targets) }, trailingIcon = {
                            if (selected == target) Icon(Icons.Rounded.Check, null)
                        }, onClick = { menu = false; onChoose(target.id) })
                    }
                }
            } else if (selected != null) {
                Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Box(Modifier.padding(10.dp)) { TargetLabel(selected, targets) }
                }
            } else {
                Text(stringResource(R.string.chat_friend_photo_missing_target), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun TargetLabel(target: FriendPhotoTarget?, roster: List<FriendPhotoTarget>) {
    if (target == null) {
        Text(stringResource(R.string.chat_friend_photo_pick_target), style = MaterialTheme.typography.bodyMedium)
        return
    }
    val hosted = target.hosted
    val device = if (hosted != null) stringResource(R.string.chat_friend_photo_vps, target.deviceLabel) else target.deviceLabel
    val duplicates = roster.filter { it.name == target.name && it.deviceLabel == target.deviceLabel && (it.hosted == null) == (hosted == null) }
    val label = if (duplicates.size > 1) {
        val suffix = target.id.takeLast(8)
        val identity = if (duplicates.count { it.id.endsWith(suffix) } == 1) suffix else target.id
        stringResource(R.string.chat_friend_photo_disambiguation, device, identity)
    } else device
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        ChatAvatar(target.id, target.name, Modifier.size(34.dp))
        Column {
            Text(target.name, style = MaterialTheme.typography.titleSmall)
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ReplacePhotoRow(
    target: FriendPhotoTarget,
    index: Int,
    ref: PortraitRef,
    selected: Boolean,
    enabled: Boolean,
    store: FriendPhotoStorage,
    select: () -> Unit,
) {
    var retry by remember { mutableIntStateOf(0) }
    val result by produceState<Result<ImageBitmap>?>(null, target, ref, retry) {
        value = null
        value = photoResult {
            val bytes = store.readPortrait(target, ref)
            withContext(Dispatchers.IO) { thumbnail(bytes) }
        }
    }
    val preview = result?.getOrNull()
    Surface(shape = MaterialTheme.shapes.medium, color = if (selected) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.fillMaxWidth().selectable(selected, enabled = enabled && preview != null, role = Role.RadioButton, onClick = select)
            .padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Surface(Modifier.size(44.dp), shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                Box(contentAlignment = Alignment.Center) {
                    if (preview != null) Image(preview, null, Modifier.size(44.dp), contentScale = ContentScale.Crop)
                    else if (result == null) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    else Icon(Icons.Rounded.Image, null, Modifier.size(18.dp))
                }
            }
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.chat_friend_photo_slot, index + 1), style = MaterialTheme.typography.bodyMedium)
                if (index == 0) Text(stringResource(R.string.chat_friend_photo_current_primary), style = MaterialTheme.typography.labelSmall)
            }
            if (result?.isFailure == true) {
                TextButton(enabled = enabled, onClick = { retry++ }) { Text(stringResource(R.string.chat_friend_photo_retry)) }
            } else RadioButton(selected, onClick = null, enabled = enabled && preview != null)
        }
    }
}

@Composable
private fun FriendPhotoStatus(message: Int) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        Text(stringResource(message), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun RetryPhoto(message: Int, label: Int, enabled: Boolean, action: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.errorContainer) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
            Text(stringResource(message), color = MaterialTheme.colorScheme.onErrorContainer,
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
            TextButton(enabled = enabled, onClick = action) { Text(stringResource(label)) }
        }
    }
}
