package com.henry.dalapp.feature.chat

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.agent.publicVoiceTranscripts
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.storage.GroupDraft
import com.henry.dalapp.ui.components.ComposerAttachmentStrip
import kotlinx.coroutines.launch

private fun GroupMember.labelIn(roster: List<GroupMember>): String =
    if (roster.any { it.id != id && it.name == name }) "$name · $device" else name

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupChatScreen(
    thread: GroupThread,
    activity: GroupActivity?,
    candidates: List<GroupCandidate>,
    groups: GroupChat,
    onOpenDrawer: () -> Unit,
    onDeleted: () -> Unit,
    systemDraft: SystemDraft? = null,
    onSystemDraftConsumed: (String) -> Unit = {},
) {
    val profile = thread.profile
    val events = thread.events
    val byId = remember(events) { events.associateBy { it.id } }
    val availableIds = remember(candidates) { candidates.filter { it.available }.mapTo(hashSetOf()) { it.member.id } }
    val memberIds = profile.members.map { it.id }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = events.lastIndex.coerceAtLeast(0))
    val scope = rememberCoroutineScope()
    val draft = remember(groups, thread.id) { groups.composer(thread.id) }
    DisposableEffect(groups, draft) {
        groups.attach(draft)
        onDispose { groups.detach(draft) }
    }
    val value = draft.value
    var follow by remember { mutableStateOf(true) }
    val recipients = if (value.everyone) memberIds else value.mentions.filter { it in memberIds }
    val currentMembers = remember(candidates) { candidates.associate { it.member.id to it.member } }
    val authorizedRemotes = if (value.attachments.isEmpty()) emptyList() else profile.members
        .filter { it.id in recipients && HostedId.parse(it.id) != null }
        .map { currentMembers[it.id] ?: it }
    var pendingAttachmentConsent by remember(thread.id) { mutableStateOf<Pair<GroupDraft, List<GroupMember>>?>(null) }
    fun send(authorized: List<GroupMember>) {
        groups.send(draft, recipients, value.replyTo?.takeIf { byId[it]?.profile == null && it in byId },
            authorized.mapTo(mutableSetOf()) { it.id }) {
            follow = true
            scope.launch {
                val last = list.layoutInfo.totalItemsCount - 1
                if (last >= 0) list.scrollToItem(last)
            }
        }
    }
    var search by rememberSaveable { mutableStateOf(false) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var jumpingTo by remember { mutableStateOf<Int?>(null) }
    val importPicked: (List<android.net.Uri>) -> Unit = { groups.importInto(draft, it) }
    LaunchedEffect(systemDraft?.id, draft.loaded, draft.sending, draft.importing) {
        val offered = systemDraft ?: return@LaunchedEffect
        if (offered.target == "group:${thread.id}" && groups.importInto(draft, offered.files, offered.text)) {
            onSystemDraftConsumed(offered.id)
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), importPicked)
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(), importPicked)
    LaunchedEffect(events.lastOrNull()?.id, search) {
        if (!search && jumpingTo == null && follow && events.isNotEmpty() && !list.isScrollInProgress) list.scrollToItem(events.lastIndex)
    }
    LaunchedEffect(list.isScrollInProgress) {
        if (list.isScrollInProgress) follow = false
        else if (jumpingTo == null && list.layoutInfo.visibleItemsInfo.lastOrNull()?.index == list.layoutInfo.totalItemsCount - 1) follow = true
    }
    LaunchedEffect(jumpingTo, search) {
        if (search) return@LaunchedEffect
        val index = jumpingTo ?: return@LaunchedEffect
        follow = false
        list.scrollToItem(index)
        jumpingTo = null
    }
    BackHandler(search) { search = false; query = "" }

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onOpenDrawer) { Icon(Icons.Rounded.Menu, stringResource(R.string.group_drawer)) }
            Column(
                Modifier.weight(1f).clickable { settings = true }.padding(vertical = 8.dp, horizontal = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(profile.title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.group_member_count, profile.members.size), style = MaterialTheme.typography.labelMedium)
            }
            IconButton(onClick = { search = !search; if (!search) query = "" }) {
                Icon(Icons.Rounded.Search, stringResource(R.string.group_search))
            }
        }
        if (profile.announcement.isNotBlank()) {
            Text(profile.announcement, Modifier.fillMaxWidth().clickable { settings = true }.padding(12.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (search) {
            GroupSearch(events, query, { query = it }, { search = false; query = "" }, Modifier.weight(1f)) { index ->
                search = false
                query = ""
                jumpingTo = index
            }
        } else {
            GroupTranscript(events, byId, list, Modifier.weight(1f), onQuote = { id -> groups.updateDraft(draft) { it.copy(replyTo = id) } },
                onJump = { id -> events.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { jumpingTo = it } })
            if (!follow && list.canScrollForward) TextButton(
                onClick = { follow = true; scope.launch { list.scrollToItem(events.lastIndex) } },
                modifier = Modifier.align(Alignment.End),
            ) { Text(stringResource(R.string.group_latest)) }
        }
        GroupRunStatus(activity, profile.title, onStop = { groups.stop(thread.id) },
            onReconnect = { groups.reconnect(thread.id) }, onApprove = { id, allowed -> groups.approve(thread.id, id, allowed) })
        if (!search) {
            GroupMessageComposer(
                draft.input, { next ->
                    if (draft.canEdit) {
                        draft.input = next
                        groups.updateDraft(draft) { it.copy(text = next.text) }
                    }
                }, profile.members, availableIds,
                recipients, { ids -> groups.updateDraft(draft) { it.copy(mentions = ids, everyone = false) } },
                value.everyone, { all -> groups.updateDraft(draft) { it.copy(everyone = all, mentions = emptyList()) } },
                value.replyTo?.let(byId::get), { groups.updateDraft(draft) { it.copy(replyTo = null) } }, draft,
                onRetry = { groups.retry(draft) },
                onPick = { picker.launch(arrayOf("*/*")) },
                onPickImages = {
                    imagePicker.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                onRemove = { groups.removeAttachment(draft, it) },
                onSend = {
                    if (authorizedRemotes.isEmpty()) send(emptyList())
                    else pendingAttachmentConsent = value to authorizedRemotes
                },
            )
        }
    }
    pendingAttachmentConsent?.let { (confirmedDraft, targets) ->
        val unchanged = draft.value == confirmedDraft && authorizedRemotes == targets && draft.canEdit && !draft.importing
        AlertDialog(
            onDismissRequest = { pendingAttachmentConsent = null },
            title = { Text(stringResource(R.string.group_host_attachment_confirm)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.group_host_attachment_scope, confirmedDraft.attachments.size))
                    for (file in confirmedDraft.attachments) Text(file.name, style = MaterialTheme.typography.bodySmall)
                    for (target in targets) {
                        val label = stringResource(R.string.group_sender_at_device, target.name, target.device)
                        val ambiguous = targets.any { other -> other.id != target.id && other.name == target.name && other.device == target.device }
                        val key = if (ambiguous) HostedId.parse(target.id) else null
                        Text(if (key == null) label else "$label · ${key.server.takeLast(8)}/${key.assistant.takeLast(8)}")
                    }
                    if (!unchanged) Text(stringResource(R.string.group_host_attachment_changed))
                }
            },
            confirmButton = { TextButton(enabled = unchanged, onClick = {
                if (draft.value == confirmedDraft) {
                    pendingAttachmentConsent = null
                    send(targets)
                }
            }) { Text(stringResource(R.string.group_host_attachment_send)) } },
            dismissButton = {
                TextButton(onClick = { pendingAttachmentConsent = null }) { Text(stringResource(R.string.group_cancel)) }
            },
        )
    }
    val editable = activity?.canStop != true
    if (settings) GroupProfileDialog(candidates, profile, { settings = false }, { next ->
        if (next != profile) groups.update(thread.id, next)
        settings = false
    }, onDelete = { settings = false; confirmDelete = true }, editable = editable)
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text(stringResource(R.string.group_delete)) },
        text = { Text(stringResource(R.string.group_delete_body, profile.title)) },
        confirmButton = {
            TextButton(enabled = editable, onClick = { confirmDelete = false; groups.delete(thread.id, onDeleted) }) {
                Text(stringResource(R.string.group_delete), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.group_cancel)) } },
    )
}

@Composable
private fun GroupTranscript(
    events: List<GroupEvent>,
    byId: Map<String, GroupEvent>,
    list: LazyListState,
    modifier: Modifier,
    onQuote: (String) -> Unit,
    onJump: (String) -> Unit,
) {
    val owner = stringResource(R.string.group_owner)
    // Resolve point-in-time names from the profile valid at that event, never the current roster.
    val historicalNames = remember(events) {
        buildMap<String, Map<String, String>> {
            var names = emptyMap<String, String>()
            for (event in events) {
                event.profile?.let { profile ->
                    names = profile.members.associate { member -> member.id to member.labelIn(profile.members) }
                }
                if (event.mentions.isNotEmpty()) put(event.id, names)
            }
        }
    }
    val hasMessages = remember(events) { events.any { it.profile == null } }
    LazyColumn(state = list, modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(events, key = { it.id }) { event ->
            val snapshot = event.profile
            if (snapshot != null) {
                val created = event.id == events.firstOrNull()?.id
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(if (created) R.string.group_created else R.string.group_profile_changed,
                        snapshot.title), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(snapshot.members.joinToString("、") { it.labelIn(snapshot.members) }, style = MaterialTheme.typography.labelMedium)
                    if (snapshot.announcement.isNotBlank()) Text(snapshot.announcement, style = MaterialTheme.typography.bodySmall)
                    if (!hasMessages && event.id == events.lastOrNull()?.id) Text(stringResource(R.string.group_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 12.dp))
                }
            } else {
                val isOwner = event.sender == null
                Column(Modifier.fillMaxWidth(), horizontalAlignment = if (isOwner) Alignment.End else Alignment.Start) {
                    val sender = event.sender
                    val attribution = if (sender == null) owner else stringResource(R.string.group_sender_at_device, sender.name, sender.device)
                    Text(attribution, style = MaterialTheme.typography.labelLarge)
                    Surface(shape = MaterialTheme.shapes.medium,
                        color = if (isOwner) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            event.replyTo?.let { id ->
                                val quoted = byId[id]
                                if (quoted == null) Text(stringResource(R.string.group_reply_missing), style = MaterialTheme.typography.labelMedium)
                                else Text(stringResource(R.string.group_reply_summary, quoted.sender?.name ?: owner, groupExcerpt(quoted)),
                                    Modifier.clickable { onJump(id) }, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelMedium)
                            }
                            val mentionedNames = event.mentions.mapNotNull { historicalNames[event.id]?.get(it) }
                            if (mentionedNames.isNotEmpty()) Text(
                                mentionedNames.joinToString("  ") { "@$it" }, color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.labelLarge,
                            )
                            if (event.text.isNotBlank()) SelectionContainer { Text(event.text) }
                            ChatAttachments(event.attachments, alignEnd = isOwner, shareImages = !isOwner)
                        }
                    }
                    TextButton(onClick = { onQuote(event.id) }) { Text(stringResource(R.string.group_reply)) }
                }
            }
        }
    }
}

internal fun GroupEvent.groupExcerptText(): String? = text.takeIf(String::isNotBlank)
    ?: publicVoiceTranscripts().firstOrNull()

/** Returns the matching text itself when the match is not in the written body. */
internal fun GroupEvent.groupSearchExcerpt(keyword: String): String? {
    if (profile != null || keyword.isBlank()) return null
    fun String.matches() = contains(keyword, ignoreCase = true)
    return when {
        text.matches() -> text
        else -> publicVoiceTranscripts().firstOrNull { it.matches() }
            ?: if (sender?.name?.matches() == true || attachments.any { it.name.matches() }) {
                groupExcerptText().orEmpty()
            } else null
    }
}

@Composable
private fun groupExcerpt(event: GroupEvent): String = event.groupExcerptText()
    ?: stringResource(R.string.group_file_summary, event.attachments.size)

@Composable
private fun GroupSearch(
    events: List<GroupEvent>, query: String, onQuery: (String) -> Unit, onClose: () -> Unit,
    modifier: Modifier, onResult: (Int) -> Unit,
) {
    val matches = remember(events, query) {
        val keyword = query.trim()
        events.mapIndexedNotNull { index, event ->
            event.groupSearchExcerpt(keyword)?.let { Triple(index, event, it) }
        }.asReversed()
    }
    Column(modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(query, onQuery, modifier = Modifier.weight(1f), singleLine = true,
                label = { Text(stringResource(R.string.group_search)) })
            TextButton(onClick = onClose) { Text(stringResource(R.string.group_close)) }
        }
        LazyColumn {
            if (query.isNotBlank() && matches.isEmpty()) item {
                Text(stringResource(R.string.group_search_empty), Modifier.padding(12.dp))
            }
            items(matches, key = { it.second.id }) { (index, event, excerpt) ->
                Column(Modifier.fillMaxWidth().clickable { onResult(index) }.padding(12.dp)) {
                    Text(event.sender?.name ?: stringResource(R.string.group_owner), style = MaterialTheme.typography.labelLarge)
                    Text(excerpt.ifBlank { groupExcerpt(event) }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun GroupRunStatus(
    activity: GroupActivity?, title: String, onStop: () -> Unit, onReconnect: () -> Unit, onApprove: (String, Boolean) -> Unit,
) {
    if (activity == null) return
    val active = activity.responders
    val waiting = activity.waiting
    val reviewing = activity.approvals.entries.firstOrNull()
    val discussion = activity.discussing && active.isNotEmpty()
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        activity.error?.let { Text(it, Modifier.heightIn(max = 80.dp).verticalScroll(rememberScrollState()), color = MaterialTheme.colorScheme.error) }
        if (activity.canReconnect) TextButton(onClick = onReconnect) { Text(stringResource(R.string.group_reconnect)) }
        if (activity.canStop) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    if (active.isNotEmpty()) Text(when {
                        discussion -> stringResource(R.string.group_discussing, active.joinToString("、") { it.member.name })
                        active.size > 1 -> stringResource(R.string.group_multiple, active.size)
                        else -> stringResource(R.string.group_active, active.single().member.name)
                    }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    for (upload in active) upload.uploadPercent?.let { percent ->
                        Text(stringResource(R.string.group_host_attachment_uploading, upload.member.name, percent),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (waiting.isNotEmpty()) Text(stringResource(R.string.group_waiting, waiting.joinToString("、") { it.name }),
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                TextButton(onClick = onStop) { Text(stringResource(when {
                    discussion -> R.string.group_stop_discussion
                    active.size == 1 && waiting.isEmpty() -> R.string.group_stop
                    else -> R.string.group_stop_all
                })) }
            }
        }
        if (reviewing == null && active.any { it.draft.isNotEmpty() }) SelectionContainer {
            Column(Modifier.fillMaxWidth().heightIn(max = 120.dp).verticalScroll(rememberScrollState())) {
                for (reply in active) if (reply.draft.isNotEmpty()) {
                    if (active.size > 1) Text(reply.member.name, style = MaterialTheme.typography.labelLarge)
                    Text(reply.draft)
                }
            }
        }
        if (reviewing != null) androidx.compose.runtime.key(reviewing.value.id) {
            val (member, approval) = reviewing
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.group_approval, stringResource(R.string.group_sender_at_device, member.name, member.device), title),
                    style = MaterialTheme.typography.titleSmall)
                Text(if (approval.recovering) stringResource(R.string.group_recover_media) else approval.tool,
                    style = MaterialTheme.typography.labelLarge)
                SelectionContainer {
                    Text(approval.arguments, Modifier.fillMaxWidth().heightIn(max = 128.dp).verticalScroll(rememberScrollState()))
                }
                var submitted by remember(approval.id, activity.error) { mutableStateOf(false) }
                Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                    TextButton(enabled = !submitted, onClick = { submitted = true; onApprove(approval.id, false) }) {
                        Text(stringResource(if (approval.recovering) R.string.group_skip_media else R.string.group_deny))
                    }
                    Button(enabled = !submitted, onClick = { submitted = true; onApprove(approval.id, true) }) {
                        Text(stringResource(if (approval.recovering) R.string.group_publish_media else R.string.group_approve))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GroupMessageComposer(
    input: TextFieldValue, onInput: (TextFieldValue) -> Unit,
    members: List<GroupMember>, availableIds: Set<String>, mentions: List<String>, onMentions: (List<String>) -> Unit,
    everyone: Boolean, onEveryone: (Boolean) -> Unit,
    quote: GroupEvent?, onClearQuote: () -> Unit, draft: GroupComposer, onRetry: () -> Unit,
    onPick: () -> Unit, onPickImages: () -> Unit, onRemove: (String) -> Unit, onSend: () -> Unit,
) {
    var choosing by remember { mutableStateOf(false) }
    var marker by remember { mutableStateOf<Int?>(null) }
    val enabled = draft.canEdit
    fun chooseMember(id: String?) {
        if (id == null) onEveryone(true) else if (!everyone) onMentions((mentions + id).distinct())
        val at = marker
        if (at != null && input.text.getOrNull(at) == '@') {
            onInput(TextFieldValue(input.text.removeRange(at, at + 1), TextRange(at)))
        }
        choosing = false
        marker = null
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        if (quote != null) Row(verticalAlignment = Alignment.CenterVertically) {
            val name = quote.sender?.name ?: stringResource(R.string.group_owner)
            Text(stringResource(R.string.group_reply_to, name), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            TextButton(enabled = enabled, onClick = onClearQuote) { Text(stringResource(R.string.group_cancel)) }
        }
        if (everyone) FilterChip(selected = true, enabled = enabled, onClick = { onEveryone(false) },
            label = { Text(stringResource(R.string.group_mention_chip, stringResource(R.string.group_everyone))) })
        else if (mentions.isNotEmpty()) {
            androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(members.filter { it.id in mentions }, key = { it.id }) { member ->
                    FilterChip(selected = true, enabled = enabled, onClick = { onMentions(mentions - member.id) },
                        label = { Text(stringResource(R.string.group_mention_chip, member.labelIn(members))) })
                }
            }
        }
        val unavailable = members.filter { it.id in mentions && it.id !in availableIds }
        if (unavailable.isNotEmpty()) Text(stringResource(R.string.group_offline_hint, unavailable.joinToString("、") { it.name }),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (draft.files.isNotEmpty() && members.any { it.id in mentions && HostedId.parse(it.id) != null }) {
            Text(stringResource(R.string.group_host_attachment_notice), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
        }
        ComposerAttachmentStrip(draft.files, onRemove)
        if (draft.importing) Text(stringResource(R.string.group_importing))
        if (draft.importFailed) Text(stringResource(R.string.group_import_error), color = MaterialTheme.colorScheme.error)
        if (draft.loadFailed || draft.saveFailed) {
            Text(stringResource(if (draft.loadFailed) R.string.group_draft_load_error else R.string.group_draft_save_error),
                color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onRetry) { Text(stringResource(R.string.group_draft_retry)) }
        } else if (!draft.loaded) Text(stringResource(R.string.group_draft_loading))
        OutlinedTextField(input, { next ->
            onInput(next)
            val at = next.selection.start - 1
            if (next.selection.collapsed && next.text.length == input.text.length + 1 && next.text.getOrNull(at) == '@') {
                marker = at
                choosing = true
            }
        }, modifier = Modifier.fillMaxWidth(), enabled = enabled, maxLines = 5,
            label = { Text(stringResource(R.string.group_message)) })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box {
                TextButton(enabled = enabled, onClick = { marker = null; choosing = true }) {
                    Text(stringResource(R.string.group_mention))
                }
                DropdownMenu(expanded = enabled && choosing, onDismissRequest = { choosing = false; marker = null }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.group_everyone)) },
                        enabled = members.isNotEmpty(), onClick = { chooseMember(null) })
                    for (member in members) DropdownMenuItem(
                        text = {
                            Column {
                                Text(member.name)
                                val detail = if (member.id in availableIds) member.device else
                                    "${member.device} · ${stringResource(R.string.group_unavailable)}"
                                Text(detail, style = MaterialTheme.typography.bodySmall)
                            }
                        }, onClick = { chooseMember(member.id) },
                    )
                }
            }
            TextButton(enabled = enabled && !draft.importing, onClick = onPickImages) { Text(stringResource(R.string.group_add_images)) }
            TextButton(enabled = enabled && !draft.importing, onClick = onPick) { Text(stringResource(R.string.group_add_files)) }
            Box(Modifier.weight(1f))
            Button(enabled = enabled && !draft.importing && !draft.saveFailed && (input.text.isNotBlank() || mentions.isNotEmpty() || draft.files.isNotEmpty()), onClick = onSend) {
                Text(stringResource(if (draft.sending) R.string.group_sending else R.string.group_send))
            }
        }
    }
}
