package com.henry.dalapp.ui.screens

import android.graphics.BitmapFactory
import android.widget.Toast
import java.io.File
import androidx.compose.ui.unit.Dp
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.AttachmentKind
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.storage.resolveAttachment
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

private typealias PhotoSource = suspend () -> ByteArray

private suspend fun AndroidResident.collection(owner: String) = read {
    portraits(owner, buildJsonObject { put("action", "list") }).json().jsonObject
}

/** Shared long-press entry for a specific original, never the last photo in a chat. */
@Composable
internal fun DrawingWithPortrait(
    resident: AndroidResident,
    attachment: MessageAttachment,
    direct: String?,
    choices: Map<String, String>,
    maxSize: Dp = 320.dp,
    onLongClick: (() -> Unit)? = null,
    load: suspend () -> File,
) = key(attachment, direct) {
    val context = LocalContext.current
    var avatar by remember { mutableStateOf(false) }
    var pick by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    AttachmentImage(attachment, maxSize, onLongClick = onLongClick, resolveFile = load, extraImageActions = { dismiss ->
        for (useAvatar in listOf(true, false)) DropdownMenuItem(
            text = { Text(stringResource(if (useAvatar) R.string.chat_friend_photo_avatar else R.string.chat_friend_photo_portrait)) },
            enabled = direct != null || choices.isNotEmpty(),
            onClick = {
                dismiss()
                avatar = useAvatar
                if (direct == null) pick = true else selected = direct
            },
        )
    })
    if (pick) AlertDialog(
        onDismissRequest = { pick = false },
        title = { Text(stringResource(R.string.chat_friend_photo_recipient)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for ((id, name) in choices) TextButton({
                    pick = false
                    selected = id
                }, Modifier.fillMaxWidth()) { Text(name) }
            }
        },
        confirmButton = { TextButton({ pick = false }) { Text(stringResource(android.R.string.cancel)) } }
    )
    selected?.let { who ->
        if (who != direct && who !in choices) {
            LaunchedEffect(who) {
                selected = null
                Toast.makeText(context, R.string.chat_friend_photo_missing_target, Toast.LENGTH_LONG).show()
            }
        } else {
            val latest by rememberUpdatedState(load)
            val source = remember(attachment, who) {
                suspend { withContext(Dispatchers.IO) { latest().readBytes() } }
            }
            ConfirmPortrait(resident, who, source, avatar = avatar, dismiss = { selected = null }) {
                selected = null
                Toast.makeText(context, if (avatar) R.string.chat_friend_photo_avatar_saved else R.string.chat_friend_photo_portrait_saved, Toast.LENGTH_SHORT).show()
            }
        }
    }
}

@Composable
internal fun ConversationAttachments(
    attachments: List<MessageAttachment>,
    alignEnd: Boolean,
    resident: AndroidResident,
    direct: String?,
    choices: Map<String, String>,
    onLongClick: (() -> Unit)? = null,
    load: suspend (MessageAttachment) -> ByteArray,
) {
    val cache = LocalContext.current.cacheDir
    suspend fun original(attachment: MessageAttachment) = resolveAttachment(cache, attachment, load(attachment))
    Column(verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start) {
        for (attachment in attachments) key(attachment.id) {
            if (attachment.kind == AttachmentKind.IMAGE) {
                DrawingWithPortrait(resident, attachment, direct, choices, 260.dp, onLongClick) { original(attachment) }
            } else {
                MessageAttachmentsView(listOf(attachment), alignEnd, onLongClick = onLongClick, resolveFile = ::original)
                if (hasDocumentPreview(attachment.name, attachment.mimeType)) {
                    DocumentTextButton(attachment.name) { load(attachment) }
                }
            }
        }
    }
}

private suspend fun AndroidResident.editPhoto(
    owner: String, seen: JsonObject, action: String, hash: String?, bytes: ByteArray? = null
) = change {
    portraits(owner, buildJsonObject {
        put("action", action)
        put("revision", seen.number("revision"))
        if (hash != null) put(if (bytes != null) "replace" else "hash", hash)
    }, bytes).json().jsonObject
}

@Composable
private fun PortraitPreview(identity: Any, label: String, size: Int, source: PhotoSource) = key(identity) {
    var failed by remember { mutableStateOf(false) }
    var bitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(identity) {
        try {
            val data = source()
            bitmap = withContext(Dispatchers.Default) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                bounds.inJustDecodeBounds = false
                bounds.inSampleSize = 1
                while (maxOf(bounds.outHeight, bounds.outWidth) / bounds.inSampleSize > 768) bounds.inSampleSize *= 2
                checkNotNull(BitmapFactory.decodeByteArray(data, 0, data.size, bounds))
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val photo = bitmap
    when {
        failed -> Text(stringResource(R.string.friend_portrait_read_error), color = MaterialTheme.colorScheme.error)
        photo == null -> CircularProgressIndicator(Modifier.size(24.dp))
        else -> Image(photo.asImageBitmap(), label, Modifier.size(size.dp))
    }
}

@Composable
private fun SavedPortrait(resident: AndroidResident, owner: String, row: JsonObject, index: Int) {
    val hash = row.string("hash")
    val label = if (index == 0) stringResource(R.string.friend_portrait_main)
        else stringResource(R.string.friend_portrait_number, index + 1)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        PortraitPreview(hash, label, 76) {
            resident.read { portraits(owner, buildJsonObject { put("action", "read"); put("hash", hash) }) }
        }
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
internal fun ConfirmPortrait(
    resident: AndroidResident,
    owner: String,
    source: PhotoSource,
    replace: String? = null,
    expected: JsonObject? = null,
    dismiss: () -> Unit,
    avatar: Boolean = false,
    saved: (JsonObject) -> Unit,
) = key(owner, source, avatar) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    var current by remember { mutableStateOf(expected) }
    var candidate by remember { mutableStateOf<ByteArray?>(null) }
    var selected by remember { mutableStateOf(replace) }
    var error by remember { mutableIntStateOf(0) }
    LaunchedEffect(owner) {
        try {
            if (current == null) current = resident.collection(owner)
            candidate = source()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = R.string.friend_portrait_import_error }
    }
    val row = current
    val data = candidate
    val photos = if (avatar) null else row?.get("photos")?.jsonArray
    val full = row != null && photos != null && photos.size.toLong() == row.number("limit")
    AlertDialog(
        onDismissRequest = { if (!working) dismiss() },
        title = { Text(stringResource(if (avatar) R.string.chat_friend_photo_avatar else R.string.friend_portrait_candidate)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (row != null) Text(stringResource(R.string.chat_friend_photo_disambiguation, row.string("name"),
                    stringResource(R.string.chat_friend_photo_phone)), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(if (avatar) R.string.chat_friend_photo_avatar_scope else R.string.chat_friend_photo_local_scope))
                if (data != null) PortraitPreview(data, stringResource(R.string.chat_friend_photo_preview), 200) { data }
                if (full && replace == null) Text(stringResource(R.string.chat_friend_photo_choose_replacement))
                photos?.forEachIndexed { index, photo ->
                    val hash = photo.jsonObject.string("hash")
                    if (hash == replace || full && replace == null) Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected == hash, { selected = hash }, enabled = !working)
                        SavedPortrait(resident, owner, photo.jsonObject, index)
                    }
                }
                if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
                if (working || data == null && error == 0) LinearProgressIndicator()
            }
        },
        confirmButton = {
            TextButton(enabled = !working && row != null && data != null && (!full || selected != null), onClick = {
                working = true
                scope.launch {
                    try {
                        if (avatar) {
                            resident.chatPhoto(context, owner, checkNotNull(data))
                            saved(checkNotNull(row))
                        } else saved(resident.editPhoto(owner, checkNotNull(row), "save", selected, checkNotNull(data)))
                    }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = when {
                        avatar -> R.string.chat_friend_photo_avatar_error
                        e.bindingCode() == "stale" -> R.string.profile_conflict
                        else -> R.string.friend_portrait_import_error
                    } }
                    finally { working = false }
                }
            }) { Text(stringResource(if (avatar) R.string.chat_friend_photo_save else R.string.friend_portrait_use)) }
        },
        dismissButton = { TextButton(dismiss, enabled = !working) { Text(stringResource(android.R.string.cancel)) } }
    )
}

@Composable
internal fun FriendPortraits(resident: AndroidResident, owner: String, profile: JsonObject, settings: () -> Unit, changed: (JsonObject) -> Unit) = key(owner) {
    val context = LocalContext.current
    val avatar = LocalChatAvatarCatalog.current.photos[owner]
    val scope = rememberCoroutineScope()
    var current by remember { mutableStateOf<JsonObject?>(null) }
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableIntStateOf(0) }
    var replace by remember { mutableStateOf<String?>(null) }
    var source by remember { mutableStateOf<PhotoSource?>(null) }
    var remove by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) source = {
            withContext(Dispatchers.IO) {
                checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val part = ByteArray(32768)
                    while (true) {
                        val n = input.read(part)
                        if (n < 0) break
                        require(n > 0 && out.size() + n <= checkNotNull(current).number("maxBytes"))
                        out.write(part, 0, n)
                    }
                    out.toByteArray()
                }
            }
        }
    }
    fun pick(hash: String?) {
        issue = 0
        replace = hash
        try { picker.launch("image/*") }
        catch (_: android.content.ActivityNotFoundException) { issue = R.string.composer_file_picker_unavailable }
    }
    LaunchedEffect(profile) {
        try { current = resident.collection(owner).also { check(it["revision"] == profile["revision"]) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { current = null; issue = R.string.profile_conflict }
    }
    fun update(next: JsonObject) {
        current = next
        changed(JsonObject(profile + ("revision" to next.getValue("revision"))))
        source = null
        issue = 0
    }
    fun change(action: String, hash: String) {
        busy = true
        scope.launch {
            try { update(resident.editPhoto(owner, checkNotNull(current), action, hash)) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { issue = R.string.profile_save_failed }
            finally { busy = false }
        }
    }
    val row = current
    Text(stringResource(R.string.friend_portraits), style = MaterialTheme.typography.titleMedium)
    if (issue != 0) Text(stringResource(issue), color = MaterialTheme.colorScheme.error)
    if (row != null) {
        val photos = row.getValue("photos").jsonArray
        val limit = row.number("limit").toInt()
        Text(stringResource(R.string.friend_portraits_hint, limit), style = MaterialTheme.typography.bodySmall)
        for ((i, item) in photos.withIndex()) {
            val hash = item.jsonObject.string("hash")
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SavedPortrait(resident, owner, item.jsonObject, i)
                Column {
                    if (i != 0) TextButton({ change("prefer", hash) }, enabled = !busy) { Text(stringResource(R.string.friend_portrait_promote)) }
                    Row {
                        TextButton({ pick(hash) }, enabled = !busy) { Text(stringResource(R.string.friend_portrait_replace)) }
                        TextButton({ remove = hash }, enabled = !busy) { Text(stringResource(R.string.friend_portrait_remove)) }
                    }
                }
            }
        }
        if (photos.size < limit) {
            Row {
                TextButton({ pick(null) }, enabled = !busy) { Text(stringResource(R.string.friend_portrait_album)) }
                TextButton({
                    if (avatar == null) issue = R.string.friend_portrait_no_avatar else {
                        replace = null
                        source = { withContext(Dispatchers.IO) { avatar.readBytes() } }
                    }
                }, enabled = !busy) { Text(stringResource(R.string.friend_portrait_avatar)) }
            }
        }
        PortraitTrial(resident, owner, row, settings) { trial ->
            replace = null
            source = { withContext(Dispatchers.IO) { trial.file.readBytes() } }
        }
        source?.let { ConfirmPortrait(resident, owner, it, replace, row, { source = null }, saved = ::update) }
        remove?.let { hash ->
            AlertDialog(onDismissRequest = { remove = null },
                title = { Text(stringResource(R.string.friend_portrait_remove)) },
                text = {
                    val index = photos.indexOfFirst { it.jsonObject.string("hash") == hash }
                    if (index >= 0) SavedPortrait(resident, owner, photos[index].jsonObject, index)
                },
                confirmButton = { TextButton({ remove = null; change("remove", hash) }) { Text(stringResource(R.string.friend_portrait_remove)) } },
                dismissButton = { TextButton({ remove = null }) { Text(stringResource(android.R.string.cancel)) } })
        }
    }
}
