package com.henry.dalapp.mobile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal data class ReviewRef(val who: Contact, val run: Long, val operation: String)
internal data class PreviousText(val revision: Long, val text: String)
internal data class PreviousMeta(val id: String, val revision: Long, val size: Long, val kind: String, val sha256: String)
internal data class FileEdit(val project: String, val shared: Boolean, val path: String,
    val before: PreviousText?, val after: String) {
    val html get() = (path.endsWith(".html", true) || path.endsWith(".htm", true)) && after.isNotBlank()
}
internal data class LargeFileEdit(val project: String, val shared: Boolean, val path: String,
    val previous: PreviousMeta?, val afterBytes: Long, val afterSha256: String, val reason: String)
internal data class MediaReplyPart(val position: Int, val kind: String, val path: String?,
    val revision: Long?, val bytes: Long, val sha256: String)
internal data class PrivateMediaReply(val parts: List<MediaReplyPart>, val totalBytes: Long, val partsSha256: String)

// Only plain text that can be shown in full. Do not turn an opaque base into a new file,
// interpret Markdown, or allow control characters to disguise the destination or content.
internal fun String.displayable() = none { char ->
    (char.isISOControl() && char != '\n' && char != '\t' && char != '\r') ||
        char in '\u202a'..'\u202e' || char in '\u2066'..'\u2069' ||
        char == '\u200e' || char == '\u200f' || char == '\u061c'
} && !replace("\r\n", "").contains('\r')

internal fun String.destinationLabel() = displayable() && none {
    it == '\u2028' || it == '\u2029' || it.category == CharCategory.FORMAT
}

private fun JSONObject.fileEdit(): FileEdit? {
    if (isNull("file")) return null
    val item = getJSONObject("file")
    val old = if (item.isNull("before")) null else item.getJSONObject("before").let {
        PreviousText(it.getLong("revision"), it.getString("text"))
    }
    return FileEdit(item.getString("project"), item.getBoolean("shared"), item.getString("path"),
        old, item.getString("after")).takeIf { edit ->
        edit.project.destinationLabel() && edit.path.destinationLabel() &&
            edit.after.displayable() && old?.text?.displayable() != false
    }
}

private fun JSONObject.largeFileEdit(): LargeFileEdit? {
    if (isNull("large_write")) return null
    val item = getJSONObject("large_write")
    val prev = if (item.isNull("previous")) null else item.getJSONObject("previous").let {
        PreviousMeta(it.getString("id"), it.getLong("revision"), it.getLong("size"),
            it.getString("kind"), it.getString("sha256"))
    }
    return LargeFileEdit(
        item.getString("project"),
        item.getBoolean("shared"),
        item.getString("path"),
        prev,
        item.getLong("after_bytes"),
        item.getString("after_sha256"),
        item.getString("reason"),
    ).takeIf { edit ->
        edit.project.destinationLabel() && edit.path.destinationLabel()
    }
}

private fun JSONObject.privateMediaReply(): PrivateMediaReply? {
    if (isNull("private_media")) return null
    val item = getJSONObject("private_media")
    val array = item.getJSONArray("parts")
    val parts = buildList {
        for (i in 0 until array.length()) {
            val row = array.getJSONObject(i)
            val path = if (row.isNull("path")) null else row.getString("path")
            if (path != null && !path.destinationLabel()) return null
            add(MediaReplyPart(
                row.getInt("position"),
                row.getString("kind"),
                path,
                if (row.isNull("revision")) null else row.getLong("revision"),
                row.getLong("bytes"),
                row.getString("sha256"),
            ))
        }
    }
    return PrivateMediaReply(parts, item.getLong("total_bytes"), item.getString("parts_sha256"))
}

internal sealed interface ReviewContent {
    data class Plain(val text: String) : ReviewContent
    class Picture(val bitmap: ImageBitmap) : ReviewContent
}

internal suspend fun previewContent(kind: String, data: ByteArray): ReviewContent? = withContext(Dispatchers.Default) {
    when (kind) {
        "text" -> data.decodeToString(throwOnInvalidSequence = true).takeIf { it.displayable() }?.let(ReviewContent::Plain)
        "image" -> {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, options)
            if (options.outMimeType == "image/jpeg") return@withContext ReviewContent.Picture(photoPreview(data))
            if (options.outMimeType != "image/png" || options.outWidth <= 0 || options.outHeight <= 0)
                return@withContext null
            options.inJustDecodeBounds = false
            options.inSampleSize = 1
            while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 1024) {
                options.inSampleSize *= 2
            }
            BitmapFactory.decodeByteArray(data, 0, data.size, options)?.let { ReviewContent.Picture(it.asImageBitmap()) }
        }
        else -> null
    }
}

private fun LazyListScope.showContent(preview: ReviewContent?, name: String?) {
    when (preview) {
        is ReviewContent.Plain -> contents(preview.text)
        is ReviewContent.Picture -> item { Image(preview.bitmap, name, modifier = Modifier.fillMaxWidth()) }
        null -> item { Problem(R.string.panel_review_unavailable) }
    }
}

/** A reviewed view, not a transferable capability. Every new window must read the request again. */
internal class PanelReview private constructor(private val phone: Phone, val ref: ReviewRef,
    private val window: AtomicBoolean, val file: FileEdit?, val forwardedQuestion: String?,
    val reply: List<ReplyPreview>? = null, val largeWrite: LargeFileEdit? = null,
    val privateMedia: PrivateMediaReply? = null) {
    companion object {
        suspend fun open(phone: Phone, ref: ReviewRef): PanelReview {
            val window = phone.page.ticket()
            val view = phone.request("inspect_review", ref.who) {
                put("run", ref.run); put("operation", ref.operation)
            } as JSONObject
            val target = view.getJSONObject("target")
            check(target.getString("home") == phone.home && target.getString("assistant") == ref.who.id &&
                view.getLong("run") == ref.run && view.getString("operation") == ref.operation)
            val question = if (view.isNull("forwarded_question")) null else view.getString("forwarded_question")
            if (question != null && !question.displayable()) return PanelReview(phone, ref, window, null, null)
            val reply = view.optJSONArray("reply")?.let { phone.reviewReply(ref, it) }
            if (window !== phone.page.ticket()) throw AccessExpired()
            return PanelReview(
                phone, ref, window, view.fileEdit(), question, reply,
                view.largeFileEdit(), view.privateMediaReply(),
            )
        }
    }
    fun canPreview(page: PanelActivity) = phone.page === page && file?.html == true && page.focused(window)

    var contents: List<ReviewContent?> = emptyList()
        private set

    val complete get() = when {
        largeWrite != null || privateMedia != null -> contents.isNotEmpty() && contents.all { it != null }
        else -> file != null || reply != null
    }

    suspend fun loadContents() {
        if (!phone.page.focused(window)) throw AccessExpired()
        suspend fun read(kind: String, size: Long, hash: String, side: String? = null, index: Int? = null): ReviewContent? {
            val data = phone.verifiedBytes(size, hash) { offset ->
                phone.request(if (side == null) "read_review_reply" else "read_review_write", ref.who) {
                    put("run", ref.run); put("operation", ref.operation)
                    if (side == null) put("position", requireNotNull(index)) else put("side", side)
                    put("offset", offset); put("limit", 64 * 1024)
                } as JSONArray
            }
            return previewContent(kind, data)
        }
        val previews = when {
            largeWrite != null -> buildList<ReviewContent?> {
                largeWrite.previous?.let { add(read(it.kind, it.size, it.sha256, side = "before")) }
                add(read("text", largeWrite.afterBytes, largeWrite.afterSha256, side = "after"))
            }
            privateMedia != null -> privateMedia.parts.mapIndexed { index, part ->
                check(part.position == index)
                read(part.kind, part.bytes, part.sha256, index = index)
            }
            else -> return
        }
        if (!phone.page.focused(window)) throw AccessExpired()
        contents = previews
    }

    suspend fun decide(allow: Boolean) {
        if (!phone.page.focused(window) || phone.page.preview != null) throw AccessExpired()
        if (!allow) {
            phone.request("review", ref.who) {
                put("run", ref.run); put("operation", ref.operation); put("approve", false)
            }
            return
        }
        if (!complete) throw AccessExpired()
        // Dedicated approval paths only; never fall back to generic approval.
        val action = when {
            file != null && reply == null -> "approve_write"
            reply != null && file == null -> "approve_private_reply"
            largeWrite != null -> "approve_large_write"
            privateMedia != null -> "approve_private_media"
            else -> throw AccessExpired()
        }
        phone.request(action, ref.who) {
            put("run", ref.run); put("operation", ref.operation)
            largeWrite?.let { write ->
                put("after_sha256", write.afterSha256)
                write.previous?.let { put("previous_id", it.id) }
            }
            privateMedia?.let { put("parts_sha256", it.partsSha256) }
        }
    }
}

internal fun LazyListScope.contents(value: String) {
    if (value.isEmpty()) {
        item { Text(stringResource(R.string.panel_review_empty)) }
        return
    }
    // Bound each layout without ellipsizing, dropping blank lines or splitting a surrogate.
    val blocks = buildList {
        for (lines in value.lineSequence().chunked(40)) {
            val text = lines.joinToString("\n")
            var start = 0
            while (text.length - start > 512) {
                var end = start + 512
                if (text[end].isLowSurrogate()) end--
                add(text.substring(start, end))
                start = end
            }
            add(text.substring(start))
        }
    }
    items(blocks) { Text(it, style = MaterialTheme.typography.bodyMedium) }
}

@Composable internal fun ColumnScope.ReviewPanel(phone: Phone, ref: ReviewRef, busy: Boolean,
    back: () -> Unit, submit: (PanelReview, Boolean) -> Unit) {
    val page = phone.page
    val preview = page.preview?.takeIf { it.ref == ref }
    val list = rememberLazyListState()
    DisposableEffect(page, ref) {
        onDispose { page.preview?.takeIf { it.ref == ref }?.let(page::closePreview) }
    }
    // Re-inspect on both transitions, even if the operation is still pending.
    var review by remember(ref, preview) { mutableStateOf<PanelReview?>(null) }
    var error by remember(ref, preview) { mutableIntStateOf(0) }
    LaunchedEffect(ref, preview) {
        try { review = PanelReview.open(phone, ref) }
        catch (e: CancellationException) { throw e }
        catch (_: Rejected) { error = R.string.panel_review_changed }
        catch (_: Exception) { error = R.string.panel_failed }
    }
    if (preview != null) {
        BackHandler { page.closePreview(preview) }
        TextButton(modifier = Modifier.action(PanelAction.CLOSE_PREVIEW), onClick = { page.closePreview(preview) }) {
            Text(stringResource(R.string.panel_preview_back))
        }
        val current = review
        when {
            error != 0 -> Problem(error)
            current == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            !current.canPreview(page) -> Problem(R.string.panel_review_changed)
            else -> with(preview) { Content(requireNotNull(current.file)) }
        }
        return
    }
    BackHandler { if (!busy) back() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = !busy, onClick = back) { Text(stringResource(R.string.panel_back)) }
        Text(stringResource(R.string.panel_review_open), style = MaterialTheme.typography.titleLarge)
    }
    val pending = review
    if (error != 0) { Problem(error); return }
    if (pending == null) { LinearProgressIndicator(Modifier.fillMaxWidth()); return }
    val file = pending.file
    val largeWrite = pending.largeWrite
    val privateMedia = pending.privateMedia
    val enabled = !busy && LocalWindowInfo.current.isWindowFocused
    val needsPreview = largeWrite != null || privateMedia != null
    var loaded by remember(pending) { mutableStateOf(!needsPreview) }
    var failed by remember(pending) { mutableStateOf(false) }
    LaunchedEffect(pending) {
        if (needsPreview) {
            try {
                pending.loadContents()
                loaded = true
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
        }
    }
    if (failed) Problem(R.string.panel_review_read_failed)
    else if (!loaded) LinearProgressIndicator(Modifier.fillMaxWidth())
    LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list, contentPadding = PaddingValues(bottom = 20.dp)) {
        pending.forwardedQuestion?.let { original ->
            item { Text(stringResource(R.string.panel_forward_review), style = MaterialTheme.typography.titleMedium) }
            contents(original)
            item { HorizontalDivider() }
        }
        if (pending.reply != null) proposedReply(ref.who, pending.reply)
        else if (largeWrite != null) {
            item {
                Text(stringResource(R.string.panel_review_large_write, ref.who.name), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(if (largeWrite.shared) R.string.panel_review_shared else R.string.panel_review_private, largeWrite.project))
                Text(largeWrite.path, color = MaterialTheme.colorScheme.primary)
            }
            largeWrite.previous?.let { old ->
                item { Text(stringResource(R.string.panel_review_previous, old.revision, old.size),
                    style = MaterialTheme.typography.labelLarge) }
                if (loaded) showContent(pending.contents.first(), largeWrite.path)
            }
            item {
                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Text(stringResource(R.string.panel_review_next, largeWrite.afterBytes), style = MaterialTheme.typography.labelLarge)
            }
            if (loaded) showContent(pending.contents.last(), largeWrite.path)
        } else if (privateMedia != null) {
            item {
                Text(stringResource(R.string.panel_review_media_reply, ref.who.name), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.panel_file_size, privateMedia.totalBytes))
            }
            for (part in privateMedia.parts) {
                item {
                    HorizontalDivider(Modifier.padding(vertical = 12.dp))
                    if (part.path != null) Text(stringResource(R.string.panel_work_version, part.path, requireNotNull(part.revision)),
                        style = MaterialTheme.typography.titleMedium)
                }
                if (loaded) showContent(pending.contents[part.position], part.path)
            }
        } else if (file == null) item { Problem(R.string.panel_review_unavailable) }
        else {
            item {
                Text(stringResource(if (file.before == null) R.string.panel_review_new else R.string.panel_review_update,
                    ref.who.name), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(if (file.shared) R.string.panel_review_shared else R.string.panel_review_private, file.project))
                Text(file.path, color = MaterialTheme.colorScheme.primary)
            }
            file.before?.let { old ->
                item { Text(stringResource(R.string.panel_review_previous, old.revision, old.text.toByteArray().size),
                    Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.labelLarge) }
                contents(old.text)
            }
            item {
                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Text(stringResource(R.string.panel_review_next, file.after.toByteArray().size), Modifier.padding(bottom = 12.dp),
                    style = MaterialTheme.typography.labelLarge)
                if (file.html) OutlinedButton(modifier = Modifier.action(PanelAction.PREVIEW_HTML), enabled = enabled,
                    onClick = { page.showPreview(pending) }) {
                    Text(stringResource(R.string.panel_preview_open))
                }
            }
            contents(file.after)
        }
        item {
            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            TextButton(modifier = Modifier.fillMaxWidth().action(PanelAction.DECLINE), enabled = enabled, onClick = { submit(pending, false) }) {
                Text(stringResource(R.string.panel_review_decline))
            }
            if (pending.reply != null || privateMedia != null) Button(modifier = Modifier.fillMaxWidth().action(PanelAction.APPROVE_REPLY),
                enabled = enabled && loaded && pending.complete, onClick = { submit(pending, true) }) {
                Text(stringResource(R.string.panel_reply_approve))
            } else if (file != null || largeWrite != null) Button(modifier = Modifier.fillMaxWidth().action(PanelAction.APPROVE_WRITE), enabled = enabled && loaded && pending.complete, onClick = { submit(pending, true) }) {
                Text(stringResource(R.string.panel_review_allow))
            }
        }
    }
}
