package com.henry.dalapp.feature.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.*
import com.henry.dalapp.ui.chat.GeneratingIndicator
import com.henry.dalapp.ui.markdown.MarkdownText

/** Shared between both hosts, old answer versions and the public group timeline. */
@Composable
internal fun OrderedReply(layout: ReplyLayout, body: String, files: List<MessageAttachment>,
    pending: Boolean = false, toggle: (() -> Unit)? = null, author: String? = null,
) {
    val sequence = remember(layout, body, files, pending) {
        val count = if (pending) layout.parts.count { it.kind == ReplyKind.IMAGE || it.kind == ReplyKind.VOICE } else files.size
        layout.slices(body, count)
    }
    val action = toggle?.takeUnless { pending }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (sequence == null) {
            Text(stringResource(R.string.expression_missing), color = MaterialTheme.colorScheme.error)
            if (body.isNotBlank()) MarkdownText(body)
            ChatAttachments(files)
        } else for (slice in sequence) when (slice.kind) {
            ReplyKind.TEXT -> Box(if (action == null) Modifier else Modifier.fillMaxWidth().clickable(onClick = action)) {
                MarkdownText(slice.text)
            }
            ReplyKind.IMAGE, ReplyKind.VOICE -> {
                if (pending) GeneratingIndicator(stringResource(if (slice.kind == ReplyKind.IMAGE) R.string.expression_drawing else R.string.expression_speaking))
                else ChatAttachments(listOf(files[checkNotNull(slice.fileIndex)]), onLongClick = action, preferredFriendPhotoTarget = author)
            }
            ReplyKind.IMAGE_FAILED, ReplyKind.VOICE_FAILED -> {
                val voice = slice.kind == ReplyKind.VOICE_FAILED
                val warning = slice.failure?.let { reason ->
                    stringResource(if (voice) R.string.expression_no_voice else R.string.expression_no_image) + reason.explanation
                } ?: stringResource(if (voice) R.string.expression_voice_failed else R.string.expression_image_failed)
                Column(if (action != null) Modifier.fillMaxWidth().clickable(onClick = action) else Modifier) {
                    Text(warning, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    if (voice) SelectionContainer { Text(slice.text) }
                }
            }
        }
    }
}
