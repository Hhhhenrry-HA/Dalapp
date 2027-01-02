package com.henry.dalapp.feature.chat

import com.henry.dalapp.contract.resident.*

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
import androidx.lifecycle.repeatOnLifecycle
import com.henry.dalapp.ui.screens.vpsIssue

@Composable
internal fun GroupChatScreen(
    binding: GroupBinding,
    room: Long,
    draft: EditorDraft,
    candidates: List<GroupCandidate>,
    onBack: () -> Unit,
    warn: (Int) -> Unit,
    onSpeech: () -> Unit,
    hit: Long?,
    readThrough: (Long) -> Unit,
    preferences: @Composable () -> Unit
) {
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val focus = LocalFocusManager.current
    val editorFocus = remember { FocusRequester() }
    val audio = com.henry.dalapp.speech.LocalAudio.current
    val media = rememberComposerMedia(draft) { focus.clearFocus(force = true) }
    var header by remember { mutableStateOf<GroupHeader?>(null) }
    var events by remember { mutableStateOf(emptyList<WireGroupPost>()) }
    var work by remember { mutableStateOf<WireGroupWork?>(null) }
    var usage by remember { mutableStateOf<WireGroupUsage?>(null) }
    var usageUpdate by remember { mutableIntStateOf(0) }
    var usageIssue by remember { mutableStateOf<Int?>(null) }
    var older by remember { mutableStateOf<Long?>(null) }
    var query by remember { mutableStateOf("") }
    var search by remember { mutableStateOf(false) }
    var panel by rememberSaveable { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var location by remember(room, hit) { mutableStateOf(hit) }
    var bottom by remember { mutableIntStateOf(0) }
    var input by remember { mutableStateOf(TextFieldValue()) }
    val people = candidates.map { it.member.id }.toSet()
    fun submit(action: suspend () -> Unit) {
        if (saving) return
        saving = true
        error = null
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.chatIssue()
            } finally {
                saving = false
            }
        }
    }
    DisposableEffect(draft) { onDispose { draft.flush() } }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) { draft.flush() }
    val details = panel == "context"
    var readThroughId by remember(room, location) { mutableStateOf<Long?>(null) }
    fun newReplies(recent: List<WireGroupPost>) {
        val last = readThroughId
        readThroughId = recent.lastOrNull()?.id
        if (last == null || search || panel != null) return
        for (event in recent) {
            val sender = event.author ?: continue
            if (event.id > last) audio.readNew(event.spokenLine(), sender, event.speechDelivery(room))
        }
    }
    LaunchedEffect(room, refresh, location, details) {
        try {
            val current = binding.read(room)
            val prior = header
            header = current
            val initial = binding.activity(room)
            val loaded = location?.let { binding.locate(room, it) } ?: binding.page(room)
            val first = loaded.events
            if (location == null) newReplies(first)
            if (prior != current || location != null || events.isEmpty() || first.isEmpty() ||
                events.last().id > first.last().id || events.last().id < first.first().id
            ) {
                events = first
                older = loaded.earlier
                bottom++
            } else if (first != events.takeLast(first.size)) {
                events = events.takeWhile { it.id < first.first().id } + first
                if (!list.canScrollForward) bottom++
            }
            var active = initial
            do {
                val previous = work
                work = active
                // The terminal activity read must happen before the final usage read.
                // A quick summary can start and finish between two Compose frames.
                if (!active.running || (details && active === initial)) usageUpdate++
                if (location == null && (previous?.running == true || active.running)) {
                    val recent = binding.page(room).events
                    if (recent.isNotEmpty() && recent != events.takeLast(recent.size)) {
                        newReplies(recent)
                        events = events.takeWhile { it.id < recent.first().id } + recent
                        if (!list.canScrollForward) bottom++
                    }
                }
                if (!active.running) break
                delay(350)
                active = binding.activity(room)
            } while (true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.chatIssue()
        }
    }
    val shown = header
    if (shown == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val issue = error
            if (issue == null) CircularProgressIndicator()
            else TextButton({
                error = null
                refresh++
            }) { Text(stringResource(issue)) }
        }
        return
    }
    val profile = shown.profile
    val peers = rememberGroupPeers(binding.resident, room)
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var unlink by remember(room) { mutableStateOf(false) }
    LaunchedEffect(room, shown.revision, peers.wake, lifecycle) {
        lifecycle.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            do {
                if (peers.sync(shown)) refresh++
                if (!peers.ongoing) break
                delay(if (peers.problem == 0) 12_000L else 30_000L)
            } while (true)
        }
    }
    val remote = peers.participants
    val former = if (peers.host == null) shown.former else emptyList()
    val memberCount = profile.members.size + peers.memberCount
    val roster = profile.members + remote
    val remoteIds = remote.map { it.id }

    val editable = !saving && !draft.importing && work?.editable == true
    val everyone = draft.everyone
    val memberIds = profile.members.map { it.id }
    val requested = draft.mentions
    val planQuery = WirePeerOperation.RoomPlan(room, shown.revision, requested, everyone,
        draft.text.isNotBlank(), draft.files.isNotEmpty(), remoteIds.takeIf { peers.ready },
        peers.bindingSnapshot?.server_revision, people.toList())
    var plan by remember(planQuery, peers.bindingSnapshot, refresh, peers.wake) { mutableStateOf<WireRoomPlan?>(null) }
    LaunchedEffect(planQuery, peers.bindingSnapshot, refresh, peers.wake) {
        try {
            plan = peers.plan(planQuery)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = vpsIssue(e.bindingCode())
        }
    }
    val route = plan
    val recipients = route?.local.orEmpty().map { it.assistant }
    LaunchedEffect(usageUpdate, work?.running, draft.text, draft.files, recipients) {
        if (usageUpdate == 0 || (!details && work?.running != false)) return@LaunchedEffect
        if (!details && usage != null) delay(175)
        usageIssue = null
        try {
            usage = binding.usage(shown, details, draft, recipients, usage?.history)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            usage = null
            usageIssue = R.string.group_context_unavailable
        }
    }
    fun select(ids: List<String>, all: Boolean) = draft.recipients(ids, all)
    fun mention(id: String) {
        select(if (everyone) listOf(id) else (requested + id).distinct(), false)
    }
    fun locate(post: Long) {
        when {
            location != post -> location = post
            events.any { it.id == post } -> bottom++
            else -> refresh++
        }
    }
    if (panel == "details") {
        if (unlink) AlertDialog(
            onDismissRequest = { unlink = false },
            title = { Text(stringResource(R.string.peer_unlink)) },
            text = { Text(stringResource(R.string.remote_members_unlink)) },
            confirmButton = { TextButton({
                unlink = false
                submit { peers.disconnect(room) }
            }) { Text(stringResource(R.string.peer_unlink)) } },
            dismissButton = { TextButton({ unlink = false }) { Text(stringResource(R.string.group_cancel)) } }
        )
        GroupDetailsScreen(
            profile, memberCount, candidates, route, editable && !peers.waiting, saving, error?.let { stringResource(it) },
            { panel = null }, { next ->
                submit {
                    binding.save(shown, next)
                    refresh++
                }
            },
            {
                submit {
                    draft.sending()
                    binding.act(shown) { id, revision -> Command.ClearGroup(id, revision) }
                    location = null
                    refresh++
                }
            },
            {
                submit {
                    draft.sending()
                    withContext(NonCancellable) {
                        binding.act(shown) { id, revision -> Command.DeleteGroup(id, revision) }
                        draft.detach()
                        try {
                            peers.disconnect(room, deleted = true)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            warn(R.string.remote_members_cleanup)
                        } finally {
                            onBack()
                        }
                    }
                }
            },
            DocumentSave { original, draftText ->
                if (!editable || peers.waiting || original != profile.announcement) false else try {
                    binding.save(shown, profile.copy(announcement = draftText))
                    refresh++
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e.chatIssue()
                    false
                }
            },
            {
                preferences()
                SectionCard(stringResource(R.string.remote_members)) {
                    peers.host?.let { Text(it.id) }
                    if (former.isNotEmpty()) {
                        Text(stringResource(R.string.remote_members_historical))
                        val names = former.map { it.displayMember() }
                        names.forEach { Text(it.approvalLabel(names)) }
                    }
                    remote.forEach { Text(it.nameIn(remote)) }
                    if (peers.problem != 0 || peers.waiting) TextButton({ peers.retry() }) {
                        Text(stringResource(if (peers.problem != 0) peers.problem else R.string.remote_members_waiting),
                            color = MaterialTheme.colorScheme.error)
                    }
                    if (peers.host == null || peers.linked) InviteVpsFriends(peers, editable && !peers.waiting, peers.chosen, former) { selection ->
                        submit {
                            try {
                                peers.invite(shown, selection)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                error = vpsIssue(e.bindingCode())
                            }
                        }
                    }
                    if (peers.host != null) TextButton({ unlink = true }, enabled = editable) {
                        Text(stringResource(R.string.peer_unlink))
                    }
                }
            }
        )
        return
    }

    if (details) {
        GroupContextScreen(binding, shown, usage, work, saving, error ?: usageIssue,
            { panel = null }, { error = null; refresh++ }) { seen ->
            submit {
                binding.compact(shown, seen)
                refresh++
            }
        }
        return
    }
    BackHandler(search) {
        search = false
        query = ""
    }
    LaunchedEffect(bottom, search) {
        if (search || events.isEmpty()) return@LaunchedEffect
        val offset = if (older != null) 1 else 0
        val anchor = location
        if (anchor == null) list.jumpToTranscriptEnd(events.lastIndex + offset)
        else {
            val index = events.indexOfFirst { it.id == anchor }
            if (index >= 0) list.scrollToItem(index + offset)
        }
    }
    if (!search && location == null) {
        if (work != null && !draft.loading && panel == null) {
            com.henry.dalapp.integration.VisibleConversation(draft.address)
        }
        val last = events.lastOrNull { !it.profile }?.id
        ReadVisibleEnd(list, last, last, readThrough)
    }
    BoxWithConstraints(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding(),
        contentAlignment = Alignment.TopCenter
    ) {
        val availableHeight = maxHeight
        Column(Modifier.fillMaxHeight().widthIn(max = DalappSpacing.ContentMaxWidth).fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = chatHeaderPadding(availableHeight < 440.dp)),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ChatBackButton(onBack, 0)
                GroupChatHeading(profile.title, memberCount, Modifier.weight(1f)) { panel = "details" }
                GroupTopMenu({
                    search = !search
                    query = ""
                }, { panel = "details" })
            }
            com.henry.dalapp.network.BrowserEntry()
            if (profile.announcement.isNotBlank() && availableHeight >= 440.dp && !search) {
                Text(
                    profile.announcement,
                    Modifier.fillMaxWidth().clickable { panel = "details" }.padding(12.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (search) GroupSearch(
                binding, room, query, { query = it },
                { search = false; query = "" }, Modifier.weight(1f),
            ) {
                locate(it)
                search = false
                query = ""
            }
            else Box(Modifier.weight(1f).fillMaxWidth()) {
                GroupTranscript(
                    events, binding, room,
                    older?.let { before ->
                        {
                            submit {
                                val page = binding.page(room, before)
                                events = page.events + events
                                older = page.earlier
                            }
                        }
                    },
                    list, Modifier.fillMaxSize(), memberIds, !saving && !draft.loading && !draft.importing && location == null,
                    ::locate, {
                        mention(it)
                        editorFocus.requestFocus()
                    }
                )
                if (list.canScrollForward || location != null) FilledTonalButton(
                    {
                        location = null
                        bottom++
                    },
                    Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 8.dp)
                ) {
                    Text(stringResource(R.string.group_latest))
                }
            }
            ChatDock(editorOutset = 0.dp, notices = {
                ChatAudioControls(draft)
                if (former.isNotEmpty()) TextButton({ panel = "details" }) {
                    Text(stringResource(R.string.remote_members_reconnect, former.size))
                }
                if (peers.problem != 0 || peers.waiting || route?.blocked == WireRoomBlock.Waiting) {
                    val message = if (peers.problem != 0) peers.problem else R.string.remote_members_waiting
                    TextButton({
                        if (peers.needsConfirmation) panel = "details" else peers.retry()
                    }) { Text(stringResource(message), color = MaterialTheme.colorScheme.error) }
                }
                if (route?.blocked == WireRoomBlock.Changed) TextButton({ select(emptyList(), false) }) {
                    Text(stringResource(R.string.remote_members_all_changed))
                } else if (route?.blocked == WireRoomBlock.Missing) TextButton({ select(route.retained, false) }) {
                    Text(stringResource(R.string.remote_members_stale))
                } else if (route?.blocked == WireRoomBlock.TextOnly) Text(stringResource(R.string.remote_members_text))
                error?.let { issue ->
                    TextButton({
                        error = null
                        refresh++
                    }) {
                        Text(stringResource(issue), color = MaterialTheme.colorScheme.error)
                    }
                }
                GroupActions(binding, shown, work, saving) { action ->
                    submit {
                        action()
                        refresh++
                    }
                }
            }) {
                if (!search && location == null) GroupMessageComposer(
                    if (input.text == draft.text) input else TextFieldValue(draft.text, TextRange(draft.text.length)),
                    {
                        input = it
                        if (it.text != draft.text) draft.text = it.text
                    },
                    roster, people + remoteIds, candidates, requested, { select(it, false) },
                    everyone, {
                        val all = route?.explicit_all
                        if (it && all != null) select(all, false) else select(emptyList(), it)
                    }, editorFocus, ::mention, draft, saving || audio.capturing(),
                    chatComposerHeight(availableHeight, work?.running == true), { target ->
                        GroupContextButton(profile.members, usage, work, Modifier.size(target, DalappSpacing.TouchTarget)) {
                            panel = "context"
                        }
                    }, {
                        draft.error = null
                        if (draft.loading) draft.restore() else draft.flush()
                    }, route != null && route.blocked == null,
                    media, onSpeech, draft::remove
                ) {
                    val dispatch = route ?: return@GroupMessageComposer
                    focus.clearFocus(force = true)
                    submit {
                        try {
                            binding.send(shown, draft, peers, dispatch)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (dispatch.binding == null) throw e
                            error = vpsIssue(e.bindingCode())
                            peers.retry()
                            return@submit
                        }
                        input = TextFieldValue()
                        if (peers.linked) peers.retry()
                        refresh++
                        bottom++
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupTopMenu(onSearch: () -> Unit, onDetails: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.group_details)) }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.group_details)) }, onClick = {
                open = false
                onDetails()
            })

            DropdownMenuItem(text = { Text(stringResource(R.string.group_search)) }, onClick = {
                open = false
                onSearch()
            })
        }
    }
}

@Composable
private fun GroupSearch(
    binding: GroupBinding,
    room: Long,
    query: String,
    onQuery: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier,
    onResult: (Long) -> Unit,
) {
    Column(modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                query,
                onQuery,
                modifier = Modifier.weight(1f),
                singleLine = true,
                label = { Text(stringResource(R.string.group_search)) }
            )
            TextButton(onClick = onClose) { Text(stringResource(R.string.group_close)) }
        }
        JournalResults(binding.resident, query.trim(), room = room) { hit -> onResult(hit.seq) }
    }
}
