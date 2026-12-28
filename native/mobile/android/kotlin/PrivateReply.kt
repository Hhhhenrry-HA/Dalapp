package com.henry.dalapp.mobile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Order is part of the reply. A text part is never a filename, and an
 * attachment is identified by its original ordinal, even between two notes. */
internal sealed interface ReplyPart {
    data class Note(val text: String) : ReplyPart
    class Attachment(val position: Int, val file: ChatFile) : ReplyPart
}

private fun JSONArray.parts(run: Long): List<ReplyPart> = objects().mapIndexed { index, part ->
    if (part.has("text")) ReplyPart.Note(part.getString("text"))
    else ReplyPart.Attachment(index, ChatFile(run, part.getJSONObject("file")))
}

/** Read the whole proposed text before presenting a decision. These are the
 * owner's already committed writes, not a receipt for an as-yet unsent reply. */
internal data class ReplyPreview(val file: ChatFile?, val text: String)

internal suspend fun Phone.reviewReply(ref: ReviewRef, entries: JSONArray): List<ReplyPreview>? {
    return entries.parts(ref.run).map { part ->
        val preview = when (part) {
            is ReplyPart.Note -> ReplyPreview(null, part.text)
            is ReplyPart.Attachment -> ReplyPreview(part.file, writtenText(ref.who, part.file))
        }
        if (!preview.text.displayable()) return null
        preview
    }.takeIf { it.isNotEmpty() }
}

internal fun LazyListScope.proposedReply(who: Contact, parts: List<ReplyPreview>) {
    item {
        Text(stringResource(R.string.panel_reply_review, who.name), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.panel_reply_note), Modifier.padding(vertical = 12.dp))
    }
    for (part in parts) {
        item { HorizontalDivider(Modifier.padding(vertical = 10.dp)) }
        part.file?.let { file -> item { FileTitle(file) } }
        contents(part.text)
    }
}

internal class PrivateReply(private val who: Contact, run: Long, private val receipt: JSONObject) {
    init {
        require(receipt.getLong("run") == run && receipt.getString("audience") == "private")
    }
    val parts = receipt.getJSONArray("parts").parts(run)

    suspend fun download(phone: Phone, attachment: ReplyPart.Attachment): ByteArray {
        require(parts[attachment.position] === attachment && phone.home == who.home)
        return phone.verifiedBytes(attachment.file) { offset ->
            phone.request("download", who) {
                put("reply", receipt); put("position", attachment.position); put("offset", offset)
            } as JSONArray
        }
    }
}

internal suspend fun Phone.privateReply(who: Contact, run: Long) = PrivateReply(who, run,
    request("released", who) { put("run", run); put("audience", "private") } as JSONObject)

@Composable private fun FileTitle(file: ChatFile) {
    Text(stringResource(R.string.panel_work_version, file.path, file.revision), style = MaterialTheme.typography.titleMedium)
}

@Composable internal fun ColumnScope.ReplyPanel(phone: Phone, who: Contact, run: Long, back: () -> Unit) {
    val page = phone.page
    val window = page.windowTicket
    val focus = LocalWindowInfo.current
    val focused = window != null && focus.isWindowFocused
    val scope = rememberCoroutineScope()
    var reply by remember(window, focused) { mutableStateOf<PrivateReply?>(null) }
    var selected by remember(window, focused) { mutableStateOf<ReplyPart.Attachment?>(null) }
    var failed by remember(window, focused) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveResult by remember { mutableIntStateOf(0) }
    val attachment = selected
    val leave = { if (!saving) { if (attachment == null) back() else selected = null } }
    BackHandler(onBack = leave)
    TextButton(enabled = !saving, onClick = leave) {
        Text(stringResource(if (attachment == null) R.string.panel_work_return else R.string.panel_back))
    }
    if (!focused) return
    LaunchedEffect(window) {
        try { reply = phone.privateReply(who, run) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val current = reply
    if (saveResult != 0) {
        val message = stringResource(saveResult)
        val saved = saveResult == R.string.panel_reply_saved
        Text(message, Modifier.semantics {
            liveRegion = LiveRegionMode.Polite
            if (!saved) error(message)
        }, color = if (saved) LocalContentColor.current else MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium)
    }
    if (failed) { Problem(R.string.panel_reply_missing); return }
    if (current == null || saving) { LinearProgressIndicator(Modifier.fillMaxWidth()); return }
    if (attachment != null) {
        var body by remember(attachment) { mutableStateOf<String?>(null) }
        LaunchedEffect(attachment) {
            try {
                val bytes = current.download(phone, attachment)
                body = withContext(Dispatchers.Default) { bytes.decodeToString(throwOnInvalidSequence = true) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
        }
        FileTitle(attachment.file)
        val text = body
        if (text == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else LazyColumn(Modifier.weight(1f)) { contents(text) }
        return
    }
    LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        for (part in current.parts) when (part) {
            is ReplyPart.Note -> contents(part.text)
            is ReplyPart.Attachment -> item {
                FileTitle(part.file)
                Row {
                    if (part.file.kind == "text") TextButton(modifier = Modifier.action(PanelAction.REPLY_FILE),
                        onClick = { selected = part; saveResult = 0 }) { Text(stringResource(R.string.panel_reply_read)) }
                    OutlinedButton(modifier = Modifier.action(PanelAction.SAVE_REPLY), onClick = {
                        if (!saving) {
                            saving = true; saveResult = 0
                            scope.launch {
                                try {
                                    if (phone.saveAttachment(current, part, focus)) saveResult = R.string.panel_reply_saved
                                } catch (e: CancellationException) { throw e }
                                catch (_: SecurityException) { saveResult = R.string.panel_reply_save_denied }
                                catch (_: Exception) { saveResult = R.string.panel_reply_save_failed }
                                finally { saving = false }
                            }
                        }
                    }) { Text(stringResource(R.string.panel_reply_save)) }
                }
            }
        }
    }
}
