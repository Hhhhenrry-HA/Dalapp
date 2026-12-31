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

@Composable
internal fun GroupTranscript(
    events: List<GroupEvent>,
    binding: GroupBinding,
    room: Long,
    older: (() -> Unit)?,
    list: LazyListState,
    modifier: Modifier,
    memberIds: List<String>,
    canMention: Boolean,
    onQuote: (Long) -> Unit,
    onMention: (String) -> Unit,
) {
    val owner = stringResource(R.string.group_owner)
    val mirrored = stringResource(R.string.remote_members_message)
    val members = memberIds.mapNotNull { id -> binding.names[id]?.let { GroupMember(id, it, binding.device) } }
    val photoTargets = members.associate { it.id to it.labelIn(members) }
    val speech = com.henry.dalapp.speech.LocalAudio.current
    val quotes = remember(events) { distantGroupQuotes(events) }
    val hasMessages = remember(events) { events.any { it.profile == null } }
    LazyColumn(
        state = list,
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (older != null) item("older") { TextButton(older) { Text(stringResource(R.string.resident_earlier)) } }
        items(events, key = { it.id }) { event ->
            val snapshot = event.profile
            if (snapshot != null) {
                val created = event.id == events.firstOrNull()?.id
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        stringResource(
                            if (created) R.string.group_created else R.string.group_profile_changed,
                            snapshot.title
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (snapshot.members.isNotEmpty()) {
                        Text(snapshot.members.joinToString("、") { it.labelIn(snapshot.members) }, style = MaterialTheme.typography.labelMedium)
                    }
                    if (snapshot.announcement.isNotBlank()) Text(snapshot.announcement, style = MaterialTheme.typography.bodySmall)
                    if (!hasMessages && event.id == events.lastOrNull()?.id) Text(
                        stringResource(R.string.group_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                }
            } else {
                val isOwner = event.sender == null && !event.mirrored
                Column(Modifier.fillMaxWidth(), horizontalAlignment = if (isOwner) Alignment.End else Alignment.Start) {
                    val sender = event.sender
                    val roster = event.roster
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (event.mirrored) {
                            Text(mirrored, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.labelLarge)
                            if (event.text.isNotBlank()) CopyMessageAction(event.text)
                        } else if (sender == null) {
                            if (event.text.isNotBlank()) CopyMessageAction(event.text)
                            val self = selfDisplayName()
                            Box(Modifier.padding(vertical = 8.dp).semantics { contentDescription = self }) {
                                ChatAvatar("self", self, Modifier.size(32.dp))
                            }
                        } else {
                            val canTarget = sender.id in memberIds
                            val name = if (canTarget) Modifier.clickable(
                                enabled = canMention,
                                onClickLabel = stringResource(R.string.group_mention),
                            ) { onMention(sender.id) } else Modifier
                            Row(
                                name.weight(1f, fill = false).padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                ChatAvatar(sender.id, sender.name, Modifier.size(28.dp))
                                Text(
                                    sender.approvalLabel(roster),
                                    Modifier.weight(1f, fill = false),
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = if (canTarget && canMention) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                                if (canTarget) Icon(Icons.Rounded.AlternateEmail, null, Modifier.size(16.dp))
                            }
                            if (event.text.isNotBlank()) CopyMessageAction(event.text)
                            if (event.text.isNotBlank()) {
                                val line = event.spokenLine()
                                IconButton({ speech.play(line, sender.id, event.speechDelivery(room)) }) {
                                    Icon(
                                        if (speech.player.active == line.id) Icons.Rounded.Stop else Icons.Rounded.VolumeUp,
                                        stringResource(R.string.resident_listen)
                                    )
                                }
                            }
                        }
                    }
                    quotes[event.id]?.let { target ->
                        val quotedAuthor = if (target.mirrored) mirrored else target.sender?.labelIn(target.roster) ?: owner
                        Text(
                            stringResource(R.string.group_quote, quotedAuthor, target.text.ifBlank {
                                if (target.delivery != null) stringResource(R.string.resident_released)
                                else stringResource(R.string.group_file_summary, target.attachments.size)
                            }),
                            Modifier.clickable { onQuote(target.id) }.padding(vertical = 2.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    val body: @Composable () -> Unit = {
                        val mentions = remember(event, roster) { event.mentionText() }
                        if (mentions.isNotEmpty()) Text(
                            mentions,
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge,
                        )
                        if (event.unavailable.isNotEmpty()) {
                            val skipped = roster.filter { it.id in event.unavailable }.joinToString("、") { it.labelIn(roster) }
                            Text(stringResource(R.string.resident_group_unavailable, skipped),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        if (event.text.isNotBlank()) {
                            if (isOwner) SelectionContainer { Text(event.text) } else MarkdownText(event.text)
                        }
                        com.henry.dalapp.ui.screens.ConversationAttachments(
                            event.attachments, isOwner, binding.resident, null, photoTargets
                        ) { binding.file(room, event.id, it) }
                        if (sender != null) event.speechDelivery(room)?.let { delivery ->
                            ReleasedParts(binding.resident, TurnRef(sender.id, delivery.run), delivery.audience, photoTargets,
                                withoutBody = event.spokenLine().takeIf { event.text.isBlank() })
                        }
                    }
                    if (isOwner) {
                        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) { body() }
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) { body() }
                    }
                }
            }
        }
    }
}

/** Default replies to the preceding public message need no second line. */
internal fun distantGroupQuotes(events: List<GroupEvent>): Map<Long, GroupEvent> = buildMap {
    val seen = mutableMapOf<Long, GroupEvent>()
    var previous: Long? = null
    for (event in events) {
        if (event.profile != null) continue
        event.replyTo?.takeIf { it != previous }?.let { id -> seen[id]?.let { put(event.id, it) } }
        seen[event.id] = event
        previous = event.id
    }
}

@Composable
internal fun GroupMember.approvalLabel(roster: List<GroupMember>): String {
    return stringResource(R.string.group_sender_at_device, nameIn(roster), device)
}
