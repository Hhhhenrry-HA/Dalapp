package com.henry.dalapp.feature.chat

import com.henry.dalapp.contract.resident.WireAction
import com.henry.dalapp.contract.resident.WireApproval
import com.henry.dalapp.contract.resident.WirePart
import com.henry.dalapp.contract.resident.WirePortraitEdit
import com.henry.dalapp.contract.resident.WireReviewDetail
import com.henry.dalapp.contract.resident.WireReviewedTransfer
import com.henry.dalapp.contract.resident.WireReviewIntent
import com.henry.dalapp.contract.resident.WireReviewView
import com.henry.dalapp.contract.resident.WireWriteSide

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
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
import kotlinx.coroutines.withContext

@Composable
internal fun ApprovalStrip(chat: LocalChat, frame: ReplyFrame, names: Map<String, String>) {
    val review = remember(frame.ref, frame.review, frame.delegation) {
        ChatReview(frame.ref, frame.review, frame.delegation)
    }
    var expanded by remember(review) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.Shield, null, tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(R.string.resident_reviewing), Modifier.weight(1f).padding(start = 8.dp))
        FilledTonalButton({ expanded = true }) { Text(stringResource(R.string.resident_review)) }
    }
    if (expanded) key(review) {
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { expanded = false },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(Modifier.fillMaxSize()) {
                InFocusedWindow { focused ->
                    DecisionPage(chat.resident, review, names, chat.saving, chat.error, { expanded = false }) { accepted ->
                        chat.decide(review, accepted, focused) { expanded = false }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DecisionPage(
    resident: AndroidResident,
    review: ChatReview,
    names: Map<String, String>,
    busy: Boolean,
    issue: Int?,
    close: () -> Unit,
    decide: (ReviewAnswer) -> Unit
) {
    var view by remember(review) { mutableStateOf<WireReviewView?>(null) }
    var contents by remember(review) { mutableStateOf<List<Material>?>(null) }
    var error by remember(review) { mutableStateOf<Int?>(null) }
    LaunchedEffect(review) {
        try {
            val delegation = review.delegation
            if (delegation != null) {
                if (delegation.reviewable) contents = delegation.present(names)
                else error = R.string.review_unsafe_material
            } else {
                val data = review.inspect(resident)
                view = data
                if (!data.reviewable) error = R.string.review_unsafe_material
                else {
                    contents = withContext(Dispatchers.Default) { review.present(resident, data, names) }
                    if (data.approval == null) error = R.string.review_incomplete_material
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.chatIssue()
        }
    }
    Column(Modifier.safeDrawingPadding().dalappPageWidth().padding(horizontal = DalappSpacing.Page)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChatBackButton(close, 0)
            Text(stringResource(R.string.resident_preview), style = MaterialTheme.typography.titleLarge)
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(contents.orEmpty()) { it.Render() }
            if (contents == null && error == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        }
        (error ?: issue)?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        val intent = view?.approval
        val ready = contents != null && (review.delegation != null || intent != null)
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton({ decide(ReviewAnswer.Refuse) }, enabled = !busy) {
                Text(stringResource(R.string.resident_refuse))
            }
            Button({ decide(intent?.let { ReviewAnswer.Inspected(it) } ?: ReviewAnswer.Ticket) }, enabled = ready && !busy) {
                Text(
                    stringResource(
                        when (intent) {
                            WireReviewIntent.ApproveChange -> R.string.review_agree_change
                            WireReviewIntent.ApproveWrite, is WireReviewIntent.ApproveLargeWrite -> R.string.resident_grant_write
                            WireReviewIntent.ApprovePrivateReply, is WireReviewIntent.ApprovePrivateMedia -> R.string.resident_share
                            is WireReviewIntent.ApproveScopedParts -> R.string.resident_prepare_delivery
                            is WireReviewIntent.Review, null -> R.string.resident_allow
                        }
                    )
                )
            }
        }
    }
}

private fun WireApproval.present(names: Map<String, String>): List<Material> = buildList {
    val delegate = action as WireAction.Delegate
    add(Material.Label(R.string.resident_delegate, names[delegate.target] ?: delegate.target))
    plain(delegate.instruction)
    add(Material.Label(if (delegate.follow) R.string.assistant_delegate_resume else R.string.assistant_delegate_collect))
}

private suspend fun ChatReview.present(
    resident: AndroidResident,
    data: WireReviewView,
    names: Map<String, String>
): List<Material> = buildList {
    data.forwarded_question?.let {
        add(Material.Label(R.string.resident_forward))
        plain(it)
    }
    val file = data.file
    val large = data.large_write
    val media = data.private_media ?: data.scoped_parts
    val reply = data.reply
    val summary = data.summary
    val change = summary.change
    val edit = file?.let { Triple(it.shared, it.project, it.path) } ?: large?.let { Triple(it.shared, it.project, it.path) }
    if (edit != null) {
        val (shared, project, path) = edit
        add(
            Material.Label(
                if (shared) R.string.resident_public_project else R.string.resident_project,
                project
            )
        )
        plain(path)
    }
    when {
        change != null -> presentChange(names.getValue(ref.owner), change)
        file != null -> {
            val before = file.before?.text
            val after = file.after
            if (before != null) {
                add(Material.Label(R.string.resident_previous))
                plain(before)
            }
            add(Material.Label(R.string.resident_replacement))
            plain(after)
            changes(before.orEmpty(), after)
        }

        large != null -> {
            val old = large.previous
            val previous = old?.let { proposed(resident, it.size.toLong(), it.sha256, WireWriteSide.Before) }
            val updated = proposed(resident, large.after_bytes.toLong(), large.after_sha256, WireWriteSide.After)
            if (old != null) {
                add(Material.Label(R.string.resident_previous))
                preview(old.kind, checkNotNull(previous))
            }
            add(Material.Label(R.string.resident_replacement))
            val after = updated.decodeToString(throwOnInvalidSequence = true)
            plain(after)
            if (old == null || old.kind == "text") {
                changes(previous?.decodeToString(throwOnInvalidSequence = true).orEmpty(), after)
            }
        }

        reply != null -> for ((i, part) in reply.withIndex()) when (part) {
            is WirePart.Text -> plain(part.value)
            is WirePart.File -> {
                add(Material.Version(part.value.path, part.value.revision))
                preview(part.value.kind, resident.fileBytes(ref, part.value, null, i))
            }
        }

        media != null -> for ((i, part) in media.parts.withIndex()) {
            check(part.position == i)
            part.file?.let { add(Material.Version(it.path, it.revision)) }
            preview(part.kind, proposed(resident, part.bytes.toLong(), part.sha256, null, i))
        }

        else -> {
            val call = data.call
            val type = call.name
            val detail = summary.detail
            if (detail is WireReviewDetail.Shell) {
                presentShell(detail.review)
                return@buildList
            }
            val title = when (type) {
                "browser_open" -> R.string.tool_browser_open
                "browser_read" -> R.string.tool_browser_read
                "browser_capture" -> R.string.tool_browser_capture
                "browser_files" -> R.string.tool_browser_files
                "browser_evaluate" -> R.string.tool_browser_evaluate
                "browser_act" -> R.string.tool_browser_act
                "browser_close" -> R.string.tool_browser_close
                "generate_image" -> R.string.tool_image_generate
                "generate_speech" -> R.string.tool_generate_speech
                "web_search" -> R.string.tool_web_search
                "web_fetch" -> R.string.ext_fetch
                else -> if (detail is WireReviewDetail.Mcp) R.string.tool_mcp else null
            }
            if (title == null) plain(type) else add(Material.Label(title))
            for (resource in summary.resources) {
                plain(resource.name)
            }
            when (detail) {
                is WireReviewDetail.Mcp -> {
                    detail.device?.let { device ->
                        plain(device.account)
                        plain(device.`package` + "@" + device.version + " · " + device.entry)
                    }
                    plain(detail.remote)
                    plain(call.arguments.toString())
                }
                is WireReviewDetail.Generate -> {
                    val prompt = detail.prompt
                    if (prompt == null) {
                        plain(call.arguments.toString())
                        return@buildList
                    }
                    add(Material.Label(R.string.tool_file_path, detail.path))
                    add(Material.Label(if (detail.preview) R.string.ext_private_image else R.string.ext_image_siblings))
                    plain(prompt)
                    if (detail.references.isNotEmpty()) {
                        add(Material.Label(R.string.ext_image_sources))
                        for (source in detail.references) plain(source.name)
                    }
                    detail.scene?.let { scene ->
                        add(Material.Label(R.string.draw_depicted))
                        if (scene.surcharge) add(Material.Label(R.string.draw_novel_portrait_fee))
                        for (person in scene.people) {
                            plain(person.name)
                            if (person.text_only) add(Material.Label(R.string.draw_description_only))
                            person.appearance.takeIf { it.isNotBlank() }?.let { plain(it) }
                            for (hash in person.photos) {
                                val bytes = resident.read { portraits(person.assistant, WirePortraitEdit.Read(hash)) }
                                preview("image", bytes)
                            }
                        }
                    }
                    detail.options?.let { plain(it) }
                }
                is WireReviewDetail.Speech -> {
                    add(Material.Label(R.string.tool_file_path, detail.path))
                    plain(detail.text)
                    for (option in detail.options) plain(option)
                }
                is WireReviewDetail.Browser -> {
                    detail.page?.let { add(Material.Label(R.string.web_page_number, it)) }
                    detail.url?.let { plain(it) }
                    if (detail.interactive) add(Material.Label(R.string.browser_keep))
                    if (detail.incognito) add(Material.Label(R.string.browser_confirm_incognito))
                    if (detail.private_network) add(Material.Label(R.string.browser_confirm_private))
                    detail.transfer?.let {
                        add(Material.Label(when (it) {
                            WireReviewedTransfer.Upload -> R.string.browser_confirm_upload
                            WireReviewedTransfer.WriteDownload -> R.string.web_write_download
                            WireReviewedTransfer.Download -> R.string.browser_confirm_download
                        }))
                    }
                    detail.path?.let { add(Material.Label(R.string.tool_file_path, it)) }
                    detail.source?.let { plain(it) }
                    detail.options?.let { plain(it) }
                }
                is WireReviewDetail.Fetch -> for (url in detail.urls) plain(url)
                is WireReviewDetail.Query -> if (type == "web_search") {
                    plain(detail.query)
                    detail.max_results?.let { add(Material.Label(R.string.ext_result_count, it.toString())) }
                } else plain(call.arguments.toString())
                else -> plain(call.arguments.toString())
            }
        }
    }
}
