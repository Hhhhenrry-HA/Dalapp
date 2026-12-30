package com.henry.dalapp.feature.chat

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
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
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
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

private fun Char?.isGroupMentionMarker() = this == '@' || this == '＠'

internal fun groupMentionInsertion(previous: String, next: TextFieldValue): Int? {
    val at = next.selection.start - 1
    return at.takeIf {
        next.selection.collapsed && next.text.length == previous.length + 1 &&
            next.text.getOrNull(at).isGroupMentionMarker() && next.text.removeRange(at, at + 1) == previous
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupMessageComposer(
    input: TextFieldValue,
    onInput: (TextFieldValue) -> Unit,
    members: List<GroupMember>,
    availableIds: Set<String>,
    candidates: List<GroupCandidate>,
    mentions: List<String>,
    onMentions: (List<String>) -> Unit,
    everyone: Boolean,
    onEveryone: (Boolean) -> Unit,
    editorFocus: FocusRequester,
    onMention: (String) -> Unit,
    draft: EditorDraft,
    saving: Boolean,
    textHeightBudget: Dp,
    contextButton: @Composable (Dp) -> Unit,
    onRetry: () -> Unit,
    sendingAllowed: Boolean,
    media: ComposerMedia,
    onSpeech: () -> Unit,
    onRemove: (String) -> Unit,
    onSend: () -> Unit,
) {
    var choosing by remember { mutableStateOf(false) }
    var marker by remember { mutableStateOf<Int?>(null) }
    val enabled = !draft.loading && !saving
    fun chooseMember(id: String?) {
        if (id == null) onEveryone(true) else onMention(id)
        val at = marker
        if (at != null && input.text.getOrNull(at).isGroupMentionMarker()) {
            onInput(TextFieldValue(input.text.removeRange(at, at + 1), TextRange(at)))
        }
        choosing = false
        marker = null
        editorFocus.requestFocus()
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = ComposerPageGutter)) {
        val colors = MaterialTheme.colorScheme
        ComposerFrame(textHeightBudget, input, onValueChange = { next ->
            onInput(next)
            groupMentionInsertion(input.text, next)?.let { at ->
                marker = at
                choosing = true
            }
        }, readOnly = !enabled, editorFocus = editorFocus, attachments = {
            if (everyone) FilterChip(
                selected = true,
                enabled = enabled,
                onClick = { onEveryone(false) },
                label = { Text(stringResource(R.string.group_mention_chip, stringResource(R.string.group_everyone))) }
            )
            else if (mentions.isNotEmpty()) {
                androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(members.filter { it.id in mentions }, key = { it.id }) { member ->
                        FilterChip(
                            selected = true,
                            enabled = enabled,
                            onClick = { onMentions(mentions - member.id) },
                            label = { Text(stringResource(R.string.group_mention_chip, member.labelIn(members))) }
                        )
                    }
                }
            }
            val unavailable = members.filter { it.id in mentions && it.id !in availableIds }
            if (unavailable.isNotEmpty()) Text(
                stringResource(R.string.group_offline_hint, unavailable.joinToString("、") { it.labelIn(members) }),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
            if (draft.error != null) {
                Text(
                    stringResource(if (draft.loading) R.string.group_draft_load_error else R.string.group_draft_save_error),
                    color = MaterialTheme.colorScheme.error
                )
                TextButton(onClick = onRetry) { Text(stringResource(R.string.group_draft_retry)) }
            } else if (draft.loading) Text(stringResource(R.string.group_draft_loading))
            if (draft.files.isNotEmpty() || draft.importing) {
                Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (draft.importing) androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    ComposerAttachmentStrip(draft.files, onRemove)
                }
            }
        }, leading = { target ->
            Box {
                ComposerMoreMenu(
                    target, enabled && !draft.importing, media.pickImages, media.pickFiles, media.takePhoto,
                    onVoiceInput = media.voiceInput, onOpenSpeech = onSpeech,
                    onMention = {
                        marker = null
                        choosing = true
                    }, canMention = enabled && members.isNotEmpty()
                )
                DropdownMenu(expanded = enabled && choosing, onDismissRequest = {
                    choosing = false
                    marker = null
                }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.group_everyone)) },
                        enabled = members.isNotEmpty(),
                        onClick = { chooseMember(null) }
                    )
                    for (member in members) {
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(member.nameIn(members))
                                    val detail = if (member.id in availableIds) member.device else
                                        "${member.device} · ${stringResource(R.string.group_unavailable)}"
                                    Text(detail, style = MaterialTheme.typography.bodySmall)
                                }
                            },
                            trailingIcon = if (candidates.any { it.member.id == member.id && it.fullPermission }) ({ FullPermissionTag() }) else null,
                            onClick = { chooseMember(member.id) },
                        )
                    }
                }
            }
        }, trailing = { target ->
            contextButton(target)
            if (saving) {
                val label = stringResource(R.string.group_sending)
                Box(
                    Modifier.size(target, DalappSpacing.TouchTarget).semantics { contentDescription = label },
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            } else ComposerSendButton(
                running = false,
                target = target,
                onClick = onSend,
                enabled = sendingAllowed && enabled && !draft.importing && draft.error == null &&
                    (input.text.isNotBlank() || mentions.isNotEmpty() || draft.files.isNotEmpty())
            )
        })
    }
}
