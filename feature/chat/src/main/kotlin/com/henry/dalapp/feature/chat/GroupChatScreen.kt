package com.henry.dalapp.feature.chat

import com.henry.dalapp.designsystem.R as DesignR
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.ChatAvatar
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MoreVert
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.groupConversation
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.agent.publicVoiceTranscripts
import com.henry.dalapp.feature.chat.browser.BrowserChat
import com.henry.dalapp.feature.chat.browser.BrowserEntry
import com.henry.dalapp.feature.chat.browser.BrowserHost
import com.henry.dalapp.feature.chat.browser.BrowserWindow
import com.henry.dalapp.agent.withPublicName
import com.henry.dalapp.host.HostUpload
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.GroupDraft
import com.henry.dalapp.storage.HostFleet
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import com.henry.dalapp.ui.markdown.MarkdownText
import com.henry.dalapp.ui.components.ComposerAttachmentStrip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import com.henry.dalapp.agent.isChatMessage
import com.henry.dalapp.agent.labelIn
import com.henry.dalapp.agent.rostersAtEvent
import com.henry.dalapp.agent.nameIn
import com.henry.dalapp.agent.mentionText
import com.henry.dalapp.agent.messagePreview
import com.henry.dalapp.agent.PreviewKind
import com.henry.dalapp.agent.publicFileNames
import com.henry.dalapp.agent.writtenText

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupChatScreen(
    thread: GroupThread,
    activity: GroupActivity?,
    candidates: List<GroupCandidate>,
    groups: GroupChat,
    speech: ChatSpeech,
    onSpeech: () -> Unit,
    onBack: () -> Unit,
    onDeleted: () -> Unit,
    systemDraft: SystemDraft? = null,
    onSystemDraftConsumed: (String) -> Unit = {},
    unreadElsewhere: Int = 0,
    onReadThrough: (String) -> Unit = {},
    /** App-owned avatar, pin and mute rows shown at the top of the one group settings page. */
    preferences: @Composable () -> Unit = {},
    initialMessageId: String? = null,
    onInitialMessageConsumed: () -> Unit = {},
    portraitRepository: DalappRepository,
    portraitFleet: HostFleet,
) {
    val profile = thread.profile
    val events = thread.events
    val editorFocus = remember(thread.id) { FocusRequester() }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val leaveEditing: () -> Unit = { focus.clearFocus(); keyboard?.hide() }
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
    val scroll = remember(thread.id, events.first().id) {
        GroupScrollState().apply { enter(events, groups.readingPositions.anchor(thread.id)) }
    }
    val recipients = if (value.everyone) memberIds else value.mentions.filter { it in memberIds }
    val currentMembers = remember(candidates) { candidates.associate { it.member.id to it.member } }
    val authorizedRemotes = if (value.attachments.isEmpty()) emptyList() else profile.members
        .filter { it.id in recipients && HostedId.parse(it.id) != null }
        .map { currentMembers[it.id] ?: it }
    var pendingAttachmentConsent by remember(thread.id) { mutableStateOf<Pair<GroupDraft, List<GroupMember>>?>(null) }
    fun send(authorized: List<GroupMember>, expected: GroupDraft = value) {
        groups.send(draft, recipients, authorized.mapTo(mutableSetOf()) { it.id }, expectedDraft = expected)
    }
    var search by rememberSaveable { mutableStateOf(false) }
    var panel by rememberSaveable(thread.id) { mutableStateOf<String?>(null) }
    val contextDelivery by groups.contextDelivery.collectAsStateWithLifecycle(null)
    val context = remember(groups, thread.id, events.firstOrNull()?.id, memberIds, contextDelivery) { GroupContextUi() }
    val selection = recipients.singleOrNull()
    LaunchedEffect(context, selection) {
        val member = profile.members.singleOrNull { it.id == selection } ?: return@LaunchedEffect
        if (HostedId.parse(member.id) == null && context.entries[member.id] == null) {
            context.refresh(groups, thread, member, allowRemote = false)
        }
    }
    var query by rememberSaveable { mutableStateOf("") }
    val browserChat = BrowserChat.Group(thread.id)
    val appContext = androidx.compose.ui.platform.LocalContext.current
    val voiceOutput = LocalVoiceMessages.current?.output
    val speakingId by speech.speakingId.collectAsStateWithLifecycle()
    val conversationKey = groupConversation(thread.id)
    val media = rememberComposerMedia(draft, conversationKey, speech,
        canEdit = { draft.canImport && pendingAttachmentConsent == null }, leaveEditing = leaveEditing,
        onSpeech = { spoken -> groups.updateDraft(draft) { current ->
            current.copy(text = listOf(current.text, spoken).filter(String::isNotBlank).joinToString("\n"))
        } },
        onError = { android.widget.Toast.makeText(appContext, it, android.widget.Toast.LENGTH_LONG).show() })
    LaunchedEffect(scroll, initialMessageId) {
        val id = initialMessageId ?: return@LaunchedEffect
        search = false
        panel = null
        if (events.any { it.id == id && it.profile == null }) scroll.open(id, search = true)
        else android.widget.Toast.makeText(appContext, R.string.chat_search_missing, android.widget.Toast.LENGTH_SHORT).show()
        onInitialMessageConsumed()
    }
    val unread = groupUnread(list, events, scroll,
        visible = initialMessageId == null && !search && panel == null && BrowserHost.shown(browserChat) == null && pendingAttachmentConsent == null,
        positions = groups.readingPositions, owner = thread.id, onReadThrough = onReadThrough)
    BackHandler(search && panel == null) { search = false; query = "" }

    val recording = speech.inputInProgress()
    val managing = activity?.managing == true
    val editable = activity?.canStop != true && !draft.sending && !draft.importing && context.compacting == null &&
        context.reading.isEmpty() && !managing
    val browserLabel: @Composable (String) -> String? = { owner ->
        profile.members.firstOrNull { it.id == owner }?.let { member ->
            stringResource(R.string.group_browser_owner, member.approvalLabel(profile.members), profile.title)
        }
    }
    val chatContent: @Composable ColumnScope.(Dp) -> Unit = { availableHeight ->
        Row(Modifier.fillMaxWidth().padding(vertical = chatHeaderPadding(availableHeight < 440.dp)),
            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            ChatBackButton({ leaveEditing(); onBack() }, unreadElsewhere)
            GroupChatHeading(profile.title, profile.members.size, Modifier.weight(1f)) { leaveEditing(); panel = "details" }
            GroupTopMenu(onSearch = { leaveEditing(); search = !search; if (!search) query = "" },
                onDetails = { leaveEditing(); panel = "details" })
        }
        BrowserEntry(browserChat, leaveEditing, browserLabel)
        if (profile.announcement.isNotBlank() && availableHeight >= 440.dp && !search) {
            Text(profile.announcement, Modifier.fillMaxWidth().clickable { panel = "details" }.padding(12.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (search) {
            GroupSearch(events, query, { query = it }, { search = false; query = "" }, Modifier.weight(1f)) { eventId ->
                search = false
                query = ""
                scroll.open(eventId, search = true)
            }
        } else {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                GroupTranscript(events, list, Modifier.fillMaxSize().nestedScroll(scroll), memberIds, draft.canEdit,
                    speakingId = speakingId,
                    onSpeak = { text -> voiceOutput?.let { speech.toggleVisible(it, conversationKey, text) } },
                    onQuote = { scroll.open(it) },
                ) { member ->
                    groups.updateDraft(draft) { it.mention(member) }
                    editorFocus.requestFocus()
                }
                val aligningLatest = scroll.target?.let { it.alignBottom && it.id == events.last().id } == true
                if (unread.isNotEmpty() || list.canScrollForward && !aligningLatest) FilledTonalButton(
                    onClick = {
                        val firstUnread = unread.firstOrNull()
                        if (firstUnread != null) scroll.open(events[firstUnread].id)
                        else scroll.latest(events.last().id)
                    },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 8.dp),
                ) {
                    Text(if (unread.isEmpty()) stringResource(R.string.group_latest)
                        else pluralStringResource(R.plurals.group_new_messages, unread.size, unread.size))
                }
            }
        }
        ChatDock(editorOutset = 0.dp, notices = {
            ChatAudioBar(speech)
            DraftImportNotice(draft, systemDraft, { draft.canImport && pendingAttachmentConsent == null && !recording }, onSystemDraftConsumed) {
                groups.importInto(draft, it)
            }
            GroupRunStatus(activity, profile.title, profile.members, onStop = { groups.stop(thread.id) },
                onReconnect = { groups.reconnect(thread.id) }, onOpenDetails = leaveEditing,
                onApprove = { approval, decision -> groups.approve(thread.id, approval, decision) })
            if (!search && managing) Text(stringResource(R.string.group_management_working),
                modifier = Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }) {
            if (!search) GroupMessageComposer(
                draft.input, { next ->
                    if (draft.canEdit) {
                        draft.input = next
                        groups.updateDraft(draft) { it.copy(text = next.text) }
                    }
                }, profile.members, availableIds, candidates,
                recipients, { ids -> groups.updateDraft(draft) { it.copy(mentions = ids, everyone = false) } },
                value.everyone, { all -> groups.updateDraft(draft) { it.copy(everyone = all, mentions = emptyList()) } },
                editorFocus, { id -> groups.updateDraft(draft) { it.mention(id) } }, draft,
                textHeightBudget = chatComposerHeight(availableHeight, activity?.approvals?.isNotEmpty() == true),
                contextButton = { target ->
                    GroupContextButton(profile.members, recipients, context, activity, events.lastOrNull()?.id,
                        modifier = Modifier.size(target, DalappSpacing.TouchTarget)) {
                        panel = "context"
                    }
                },
                onRetry = { groups.retry(draft) }, sendingAllowed = !recording && !managing && context.compacting == null,
                media = media, onSpeech = { leaveEditing(); onSpeech() },
                onRemove = { groups.removeAttachment(draft, it) },
                onSend = {
                    if (authorizedRemotes.isEmpty()) send(emptyList())
                    else pendingAttachmentConsent = value to authorizedRemotes
                },
            )
        }
    }
    val photoDevices by portraitFleet.devices.collectAsStateWithLifecycle()
    val phoneLabel = stringResource(R.string.chat_friend_photo_phone)
    val photoTargets = remember(memberIds, currentMembers, availableIds, photoDevices, phoneLabel) {
        memberIds.mapNotNull { id ->
            val hosted = HostedId.parse(id)
            if (hosted == null) currentMembers[id]?.takeIf { it.id in availableIds }?.let {
                FriendPhotoTarget(it.id, it.name, phoneLabel)
            } else photoDevices.values.singleOrNull { it.paired && it.serverId == hosted.server }?.friendPhotoTarget(hosted)
        }
    }
    FriendPhotoHost(thread.id, photoTargets, portraitRepository, portraitFleet, groupId = thread.id) { BrowserWindow(browserChat, browserLabel) {
        when (panel) {
            "details" -> GroupDetailsScreen(profile, candidates, editable, managing, activity?.syncError, onBack = { panel = null },
                onUpdate = { groups.update(thread.id, it) }, onClear = { groups.clear(thread.id) },
                onDelete = { groups.delete(thread.id, onDeleted) },
                saveAnnouncement = com.henry.dalapp.ui.components.DocumentSave { original, draft -> groups.saveAnnouncement(thread.id, original, draft) },
                preferences = preferences)
            "context" -> {
                val stats by produceState<GroupPublicStats?>(null, events) {
                    this.value = withContext(Dispatchers.Default) { thread.publicStats() }
                }
                GroupContextScreen(thread, stats, context, editable,
                    onBack = { panel = null },
                    onRefresh = { member -> scope.launch { context.refresh(groups, thread, member, allowRemote = true) } },
                    onCompact = { member, target -> scope.launch { context.compact(groups, thread, member, target) } })
            }
            else -> BoxWithConstraints(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding(),
                contentAlignment = Alignment.TopCenter) {
                val availableHeight = maxHeight
                Column(Modifier.fillMaxHeight().widthIn(max = DalappSpacing.ContentMaxWidth).fillMaxWidth()) {
                    chatContent(availableHeight)
                }
            }
        }
    } }
    pendingAttachmentConsent?.let { (confirmedDraft, targets) ->
        val unchanged = draft.value == confirmedDraft && authorizedRemotes == targets && draft.canEdit && !draft.importing &&
            !managing && context.compacting == null
        val fits = HostUpload.accepts(confirmedDraft.attachments)
        AlertDialog(
            onDismissRequest = { pendingAttachmentConsent = null },
            title = { Text(stringResource(R.string.group_host_attachment_confirm)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!fits) Text(stringResource(R.string.group_host_attachment_limit, HostUpload.MAX_FILES,
                        HostUpload.MAX_BATCH_BYTES / 1024 / 1024), color = MaterialTheme.colorScheme.error)
                    else Text(stringResource(R.string.group_host_attachment_scope, confirmedDraft.attachments.size))
                    for (file in confirmedDraft.attachments) Text(file.withPublicName().name, style = MaterialTheme.typography.bodySmall)
                    val roster = profile.members.map { currentMembers[it.id] ?: it }
                    for (target in targets) Text(target.approvalLabel(roster))
                    if (!unchanged) Text(stringResource(R.string.group_host_attachment_changed))
                }
            },
            confirmButton = { TextButton(enabled = unchanged && fits, onClick = {
                if (draft.value == confirmedDraft) {
                    pendingAttachmentConsent = null
                    send(targets, confirmedDraft)
                }
            }) { Text(stringResource(R.string.group_host_attachment_send)) } },
            dismissButton = {
                TextButton(onClick = { pendingAttachmentConsent = null }) { Text(stringResource(R.string.group_cancel)) }
            },
        )
    }
}

@Composable
private fun GroupTopMenu(onSearch: () -> Unit, onDetails: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.group_details)) }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.group_details)) }, onClick = { open = false; onDetails() })

            DropdownMenuItem(text = { Text(stringResource(R.string.group_search)) }, onClick = { open = false; onSearch() })
        }
    }
}

internal fun GroupDraft.mention(member: String) = copy(
    mentions = if (everyone) listOf(member) else (mentions + member).distinct(),
    everyone = false, replyTo = null,
)

@Composable
private fun GroupTranscript(
    events: List<GroupEvent>,
    list: LazyListState,
    modifier: Modifier,
    memberIds: List<String>,
    canMention: Boolean,
    speakingId: String?,
    onSpeak: (ChatWrittenReply) -> Unit,
    onQuote: (String) -> Unit,
    onMention: (String) -> Unit,
) {
    val owner = stringResource(R.string.group_owner)
    val rosters = remember(events) { events.rostersAtEvent() }
    val quotes = remember(events) { distantGroupQuotes(events) }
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
                    val roster = rosters.getValue(event.id)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (sender == null) {
                            if (event.text.isNotBlank()) CopyMessageAction(event.text)
                            val self = stringResource(R.string.chat_self_name)
                            Box(Modifier.padding(vertical = 8.dp).semantics { contentDescription = self }) {
                                ChatAvatar("self", self, Modifier.size(32.dp))
                            }
                        } else {
                            val canTarget = sender.id in memberIds
                            val name = if (canTarget) Modifier.clickable(
                                enabled = canMention, onClickLabel = stringResource(R.string.group_mention),
                            ) { onMention(sender.id) } else Modifier
                            Row(name.weight(1f, fill = false).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                ChatAvatar(sender.id, sender.name, Modifier.size(28.dp))
                                Text(sender.approvalLabel(roster), Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = if (canTarget && canMention) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                                if (canTarget) Icon(Icons.Rounded.AlternateEmail, null, Modifier.size(16.dp))
                            }
                            if (event.text.isNotBlank()) CopyMessageAction(event.text)
                            event.writtenForSpeech()?.let { line ->
                                MessageReadAction(speakingId == line.id) { onSpeak(line) }
                            }
                        }
                    }
                    quotes[event.id]?.let { target ->
                        val quotedAuthor = target.sender?.labelIn(rosters.getValue(target.id)) ?: owner
                        Text(stringResource(R.string.group_quote, quotedAuthor, groupQuoteExcerpt(target)),
                            Modifier.clickable { onQuote(target.id) }.padding(vertical = 2.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    val body: @Composable () -> Unit = {
                        val mentions = remember(event, roster) { event.mentionText(roster) }
                        if (mentions.isNotEmpty()) Text(
                            mentions, color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge,
                        )
                        val layout = event.expression
                        if (layout != null) OrderedReply(layout, event.text, event.attachments, author = sender?.id)
                        else {
                            if (event.text.isNotBlank()) {
                                if (isOwner) SelectionContainer { Text(event.text) } else MarkdownText(event.text)
                            }
                            ChatAttachments(event.attachments, alignEnd = isOwner, showFileActions = true,
                                received = !isOwner, preferredFriendPhotoTarget = sender?.id, publicGroupFiles = !isOwner)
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
internal fun distantGroupQuotes(events: List<GroupEvent>): Map<String, GroupEvent> = buildMap {
    val seen = mutableMapOf<String, GroupEvent>()
    var previous: String? = null
    for (event in events) {
        if (!event.isChatMessage) continue
        event.replyTo?.takeIf { it != previous }?.let { id -> seen[id]?.let { put(event.id, it) } }
        seen[event.id] = event
        previous = event.id
    }
}

@Composable
private fun groupQuoteExcerpt(event: GroupEvent): String {
    val (kind, text) = messagePreview(event.text, event.attachments.firstOrNull(),
        event.attachmentNames.firstOrNull(), event.expression) ?: return stringResource(R.string.group_mention)
    return when (kind) {
        PreviewKind.TEXT -> text
        PreviewKind.IMAGE -> stringResource(R.string.group_add_images)
        PreviewKind.VOICE -> stringResource(R.string.chat_media_voice)
        else -> text.ifBlank { stringResource(R.string.group_add_files) }
    }
}

internal fun GroupEvent.groupExcerptText(): String? = writtenText().takeIf(String::isNotBlank)
    ?: publicVoiceTranscripts().firstOrNull()

/** Returns the matching text itself when the match is not in the written body. */
fun GroupEvent.groupSearchExcerpt(keyword: String, roster: List<GroupMember> = emptyList()): String? {
    if (!isChatMessage || keyword.isBlank()) return null
    fun String.matches() = contains(keyword, ignoreCase = true)
    if (text.matches()) return text
    publicVoiceTranscripts().firstOrNull { it.matches() }?.let { return it }
    if (mentions.isNotEmpty()) mentionText(roster).takeIf { it.matches() }?.let { return it }
    publicFileNames().firstOrNull { it.matches() }?.let { return it }
    return if (sender?.name?.matches() == true) groupExcerptText().orEmpty() else null
}

@Composable
private fun groupExcerpt(event: GroupEvent): String = event.groupExcerptText()
    ?: stringResource(R.string.group_file_summary, event.attachments.size)

@Composable
private fun GroupSearch(
    events: List<GroupEvent>, query: String, onQuery: (String) -> Unit, onClose: () -> Unit,
    modifier: Modifier, onResult: (String) -> Unit,
) {
    val rosters = remember(events) { events.rostersAtEvent() }
    val matches = remember(events, query) {
        val keyword = query.trim()
        events.mapNotNull { event ->
            event.groupSearchExcerpt(keyword, rosters.getValue(event.id))?.let { event to it }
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
            items(matches, key = { it.first.id }) { (event, excerpt) ->
                Column(Modifier.fillMaxWidth().clickable { onResult(event.id) }.padding(12.dp)) {
                    Text(event.sender?.labelIn(rosters.getValue(event.id)) ?: stringResource(R.string.group_owner), style = MaterialTheme.typography.labelLarge)
                    Text(excerpt.ifBlank { groupExcerpt(event) }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                HorizontalDivider()
            }
        }
    }
}

@Composable
internal fun GroupMember.approvalLabel(roster: List<GroupMember>): String {
    return stringResource(R.string.group_sender_at_device, nameIn(roster), device)
}

@Composable
private fun GroupRunStatus(
    activity: GroupActivity?, title: String, roster: List<GroupMember>, onStop: () -> Unit, onReconnect: () -> Unit,
    onOpenDetails: () -> Unit, onApprove: (GroupApproval, GroupDecision) -> Unit,
) {
    if (activity == null) return
    val active = activity.responders
    val waiting = activity.waiting
    val discussion = activity.discussing && active.isNotEmpty()
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        activity.error?.let { Text(it, Modifier.heightIn(max = 80.dp).verticalScroll(rememberScrollState()), color = MaterialTheme.colorScheme.error) }
        if (activity.canReconnect) TextButton(onClick = onReconnect) { Text(stringResource(R.string.group_reconnect)) }
        if (activity.canStop) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val upload = active.firstOrNull { it.uploadPercent != null }
                val activeMembers = active.map { it.member }
                val names = activeMembers.joinToString("、") { it.labelIn(roster) }
                val status = when {
                    upload != null -> stringResource(R.string.group_host_attachment_uploading, upload.member.labelIn(roster), checkNotNull(upload.uploadPercent))
                    discussion -> stringResource(R.string.group_discussing, names)
                    active.isNotEmpty() -> stringResource(DesignR.string.status_replying_named, names)
                    else -> null
                }
                val queued = if (waiting.isEmpty()) null else stringResource(R.string.group_waiting, waiting.joinToString("、") { it.labelIn(roster) })
                Text(listOfNotNull(status, queued).joinToString(" · "), Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                IconButton(onClick = onStop) {
                    Icon(Icons.Rounded.Stop, stringResource(when {
                        discussion -> R.string.group_stop_discussion
                        active.size == 1 && waiting.isEmpty() -> DesignR.string.status_stop_replying
                        else -> R.string.group_stop_all
                    }), tint = MaterialTheme.colorScheme.error)
                }
            }
        }
        if (activity.approvals.isNotEmpty()) {
            // Multiple members may ask together. Open only the request the user picked.
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 144.dp)) {
                items(activity.approvals.entries.toList(), key = { it.key.id }) { (member, approval) ->
                    androidx.compose.runtime.key(approval) {
                        val requester = stringResource(R.string.group_approval, member.approvalLabel(roster), title)
                        val decide: (GroupDecision) -> Unit = { onApprove(approval, it) }
                        when (approval) {
                            is GroupApproval.Tool -> ToolApprovalInlineCard(
                                approvalKey = approval, call = approval.call, preview = approval.preview,
                                requester = requester, groupMembers = roster, speakerId = member.id, compact = true, autoShow = false, onOpenDetails = onOpenDetails,
                                onApprove = { decide(GroupDecision.ALLOW) }, onDecline = { decide(GroupDecision.DENY) },
                                onRememberSite = if (HostedId.parse(member.id) == null) {
                                    { decide(GroupDecision.REMEMBER_SITE) }
                                } else null,
                            )
                            is GroupApproval.Media -> GroupFileReview(requester, approval.names,
                                R.string.group_review_media, R.string.group_recover_media, R.string.group_publish_media,
                                onOpenDetails, decide)
                            is GroupApproval.Upload -> GroupFileReview(requester, listOf(
                                stringResource(R.string.group_upload_origin,
                                    java.text.DateFormat.getDateTimeInstance().format(java.util.Date(approval.sentAt)), approval.index),
                                approval.name),
                                R.string.group_review_upload, R.string.group_review_upload_scope, R.string.group_upload_once,
                                onOpenDetails, decide)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupFileReview(
    requester: String, names: List<String>, title: Int, explanation: Int, confirm: Int,
    onOpenDetails: () -> Unit, decide: (GroupDecision) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    ApprovalReviewButton(stringResource(title), requester) { onOpenDetails(); open = true }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(requester, style = MaterialTheme.typography.titleSmall)
                Text(stringResource(explanation))
                SelectionContainer { Column { for (name in names) Text(name) } }
            }
        },
        confirmButton = { Button(onClick = { open = false; decide(GroupDecision.ALLOW) }) { Text(stringResource(confirm)) } },
        dismissButton = {
            TextButton(onClick = { open = false; decide(GroupDecision.DENY) }) { Text(stringResource(R.string.group_skip_media)) }
        },
    )
}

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
private fun GroupMessageComposer(
    input: TextFieldValue, onInput: (TextFieldValue) -> Unit,
    members: List<GroupMember>, availableIds: Set<String>, candidates: List<GroupCandidate>, mentions: List<String>, onMentions: (List<String>) -> Unit,
    everyone: Boolean, onEveryone: (Boolean) -> Unit,
    editorFocus: FocusRequester, onMention: (String) -> Unit, draft: GroupComposer,
    textHeightBudget: Dp, contextButton: @Composable (Dp) -> Unit, onRetry: () -> Unit, sendingAllowed: Boolean,
    media: ComposerMedia, onSpeech: () -> Unit, onRemove: (String) -> Unit, onSend: () -> Unit,
) {
    var choosing by remember { mutableStateOf(false) }
    var marker by remember { mutableStateOf<Int?>(null) }
    val enabled = draft.canEdit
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
            groupMentionInsertion(input.text, next)?.let { at -> marker = at; choosing = true }
        }, readOnly = !enabled, editorFocus = editorFocus, attachments = {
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
        if (unavailable.isNotEmpty()) Text(stringResource(R.string.group_offline_hint, unavailable.joinToString("、") { it.labelIn(members) }),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (draft.files.isNotEmpty() && members.any { it.id in mentions && HostedId.parse(it.id) != null }) {
            Text(stringResource(R.string.group_host_attachment_notice), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
        }
        if (draft.loadFailed || draft.saveFailed) {
            Text(stringResource(if (draft.loadFailed) R.string.group_draft_load_error else R.string.group_draft_save_error),
                color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onRetry) { Text(stringResource(R.string.group_draft_retry)) }
        } else if (!draft.loaded) Text(stringResource(R.string.group_draft_loading))
            if (draft.files.isNotEmpty() || draft.importing) {
                Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (draft.importing) androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    ComposerAttachmentStrip(draft.files, onRemove)
                }
            }
        }, leading = { target ->
                Box {
                    ComposerMoreMenu(target, enabled && !draft.importing, media.pickImages, media.pickFiles,
                        onVoiceInput = media.voiceInput, onOpenSpeech = onSpeech,
                        onMention = { marker = null; choosing = true }, canMention = enabled && members.isNotEmpty())
                    DropdownMenu(expanded = enabled && choosing, onDismissRequest = { choosing = false; marker = null }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.group_everyone)) },
                            enabled = members.isNotEmpty(), onClick = { chooseMember(null) })
                        for (member in members) DropdownMenuItem(
                            text = {
                                Column {
                                    Text(member.nameIn(members))
                                    val detail = if (member.id in availableIds) member.device else
                                        "${member.device} · ${stringResource(R.string.group_unavailable)}"
                                    Text(detail, style = MaterialTheme.typography.bodySmall)
                                }
                            }, trailingIcon = if (candidates.any { it.member.id == member.id && it.fullPermission }) ({ FullPermissionTag() }) else null,
                            onClick = { chooseMember(member.id) },
                        )
                    }
                }
        }, trailing = { target ->
                contextButton(target)
                if (draft.sending) {
                    val label = stringResource(R.string.group_sending)
                    Box(Modifier.size(target, DalappSpacing.TouchTarget).semantics { contentDescription = label },
                        contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    }
                } else ComposerSendButton(running = false, target = target, onClick = onSend,
                    enabled = sendingAllowed && enabled && !draft.importing && !draft.saveFailed &&
                        (input.text.isNotBlank() || mentions.isNotEmpty() || draft.files.isNotEmpty()))
        })
    }
}
