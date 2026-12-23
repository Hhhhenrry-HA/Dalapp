package com.henry.dalapp.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.R
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.agent.labelIn
import com.henry.dalapp.agent.rostersAtEvent
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.feature.chat.LocalChat
import com.henry.dalapp.feature.chat.SearchHitCard
import com.henry.dalapp.feature.chat.SystemDestination
import com.henry.dalapp.feature.chat.groupSearchExcerpt
import com.henry.dalapp.host.HostHistoryActions
import com.henry.dalapp.host.HostHistoryRequest
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.integration.SystemTarget
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.MessageSearchHit
import com.henry.dalapp.ui.components.SubPageScaffold
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val GROUP_HIT_LIMIT = 40

internal data class InboxSearchMatch(val hit: MessageSearchHit, val sender: String? = null)

internal fun inboxMatchingTargets(targets: List<SystemTarget>, keyword: String): List<SystemTarget> =
    if (keyword.isBlank()) emptyList()
    else targets.filter { it.name.contains(keyword, ignoreCase = true) || it.device.contains(keyword, ignoreCase = true) }

internal suspend fun inboxGroupMatches(
    groups: List<GroupThread>, ownerId: String?, keyword: String,
): List<InboxSearchMatch> {
    if (keyword.isBlank()) return emptyList()
    return withContext(Dispatchers.Default) {
        groups.asSequence().filter { ownerId == null || com.henry.dalapp.agent.groupConversation(it.id) == ownerId }.flatMap { group ->
            val title = group.profile.title
            val rosters = group.events.rostersAtEvent()
            val context = coroutineContext
            group.events.indices.reversed().asSequence().mapNotNull { index ->
                context.ensureActive()
                val event = group.events[index]
                val excerpt = event.groupSearchExcerpt(keyword, rosters.getValue(event.id)) ?: return@mapNotNull null
                val content = excerpt.ifBlank { event.sender?.name.orEmpty() }
                InboxSearchMatch(
                    MessageSearchHit(event.id, com.henry.dalapp.agent.groupConversation(group.id), title, index,
                        if (event.sender == null) MessageRole.USER.name else MessageRole.ASSISTANT.name,
                        content, event.createdAt, delegated = false),
                    sender = event.sender?.labelIn(rosters.getValue(event.id)),
                )
            }.take(GROUP_HIT_LIMIT)
        }.sortedWith(inboxMessageOrder).take(GROUP_HIT_LIMIT).toList()
    }
}

private val inboxMessageOrder = compareByDescending<InboxSearchMatch> { it.hit.createdAt }
    .thenBy { it.hit.conversationId }.thenByDescending { it.hit.position }

/** Neither a cached roster nor an SSH device name is an authorization to send a search term. */
internal fun inboxSearchHost(devices: Collection<HostDevice>, target: HostedId): HostDevice? =
    devices.singleOrNull { it.paired && it.serverId == target.server }?.takeIf { device ->
        device.confirmsAssistant(target.assistant)
    }

private data class SearchResults(val matches: List<InboxSearchMatch>, val more: Boolean = false)
private data class RemoteSearch(val target: SystemTarget, val host: HostedId, val sshId: String, val keyword: String)

@Composable
internal fun InboxSearch(
    ownerId: String?,
    targets: List<SystemTarget>,
    groups: List<GroupThread>,
    chat: LocalChat,
    onOpen: (String) -> Unit,
    onHit: (MessageSearchHit) -> Unit,
    onBack: () -> Unit,
) {
    val fleet = chat.fleet
    val devices by fleet.devices.collectAsStateWithLifecycle()
    val targetsByKey = remember(targets) { targets.associateBy { it.id } }
    val remoteTargets = remember(targets) { targets.filter { it.destination == SystemDestination.HOST } }
    var query by rememberSaveable(ownerId) { mutableStateOf("") }
    var choosing by rememberSaveable(ownerId) { mutableStateOf(false) }
    var remoteKey by rememberSaveable(ownerId) { mutableStateOf<String?>(null) }
    val targetKey = ownerId ?: remoteKey
    val target = targetKey?.let(targetsByKey::get)
    val remoteId = HostedId.parse(targetKey)
    val remoteDevice = remoteId?.let { inboxSearchHost(devices.values, it) }
    val keyword = query.trim()
    val localMode = !choosing && remoteId == null && (targetKey == null || target != null)
    val titleMatches = remember(targets, keyword, targetKey) {
        if (targetKey == null) inboxMatchingTargets(targets, keyword) else emptyList()
    }
    var localAttempt by remember(keyword, targetKey) { mutableStateOf(0) }
    var phoneMatches by remember(keyword, targetKey, localAttempt) { mutableStateOf<List<InboxSearchMatch>?>(null) }
    var groupMatches by remember(keyword, targetKey) { mutableStateOf<List<InboxSearchMatch>?>(null) }
    var localFailed by remember(keyword, targetKey, localAttempt) { mutableStateOf(false) }
    val searchPhone = localMode && (target == null || target.destination == SystemDestination.PHONE)
    val searchGroups = localMode && (target == null || target.destination == SystemDestination.GROUP)
    LaunchedEffect(keyword, targetKey, localAttempt, searchPhone) {
        if (!searchPhone || keyword.isEmpty()) return@LaunchedEffect
        delay(250)
        try {
            phoneMatches = chat.searchMessages(keyword, targetKey).filter { hit ->
                targetKey == null || targetKey == hit.conversationId
            }.map { InboxSearchMatch(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            localFailed = true
        }
    }
    LaunchedEffect(keyword, targetKey, searchGroups, groups) {
        if (!searchGroups || keyword.isEmpty()) return@LaunchedEffect
        delay(250)
        groupMatches = inboxGroupMatches(groups, targetKey, keyword)
    }
    val localLoading = localMode && keyword.isNotEmpty() &&
        ((searchPhone && phoneMatches == null && !localFailed) || (searchGroups && groupMatches == null))
    val localMatches = remember(phoneMatches, groupMatches, targetsByKey, searchPhone, searchGroups) {
        ((if (searchPhone) phoneMatches.orEmpty() else emptyList()) +
            (if (searchGroups) groupMatches.orEmpty() else emptyList()))
            .filter { it.hit.conversationId in targetsByKey }.sortedWith(inboxMessageOrder)
    }

    var request by remember(keyword, targetKey, remoteDevice?.sshId) { mutableStateOf<RemoteSearch?>(null) }
    var remoteMatches by remember(request) { mutableStateOf<SearchResults?>(null) }
    var remoteError by remember(request) { mutableStateOf<Int?>(null) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val focusRequester = remember { FocusRequester() }
    fun leaveEditing() { focus.clearFocus(); keyboard?.hide() }
    fun startRemoteSearch() {
        if (keyword.isEmpty() || target == null || remoteId == null || remoteDevice == null) return
        leaveEditing()
        request = RemoteSearch(target, remoteId, remoteDevice.sshId, keyword)
    }
    var remoteAttempt by remember(request) { mutableStateOf(0) }
    LaunchedEffect(request, remoteAttempt) {
        val search = request ?: return@LaunchedEffect
        remoteError = null
        try {
            if (inboxSearchHost(fleet.devices.value.values, search.host)?.sshId != search.sshId) {
                remoteError = R.string.inbox_search_remote_offline
                return@LaunchedEffect
            }
            val reply = fleet.request(search.sshId, HostRequest(HostHistoryActions.SEARCH,
                serverId = search.host.server, assistantId = search.host.assistant,
                history = HostHistoryRequest(query = search.keyword)))
            if (inboxSearchHost(fleet.devices.value.values, search.host)?.sshId != search.sshId) {
                remoteError = R.string.inbox_search_remote_offline
                return@LaunchedEffect
            }
            val history = checkNotNull(reply.history)
            remoteMatches = SearchResults(history.hits.map { hit ->
                InboxSearchMatch(MessageSearchHit(hit.messageId, search.target.id, search.target.name,
                    hit.sequence.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(), hit.role.name, hit.excerpt,
                    hit.createdAt, delegated = false))
            }, history.moreHits)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            remoteError = when ((e as? HostFailure)?.code) {
                "AUTH", "NOT_FOUND" -> R.string.inbox_search_missing
                else -> if (inboxSearchHost(fleet.devices.value.values, search.host)?.sshId != search.sshId)
                    R.string.inbox_search_remote_offline else R.string.inbox_search_failed
            }
        }
    }

    fun back() {
        leaveEditing()
        if (choosing) choosing = false
        else if (remoteKey != null) remoteKey = null
        else onBack()
    }
    BackHandler(ownerId == null && (choosing || remoteKey != null), onBack = ::back)
    LaunchedEffect(Unit) { if (!choosing && (targetKey == null || target != null)) focusRequester.requestFocus() }
    val matches = if (remoteId == null) localMatches else remoteMatches?.matches.orEmpty()
    val loading = if (remoteId == null) localLoading
        else remoteDevice != null && request != null && remoteMatches == null && remoteError == null
    val error = if (remoteId == null && localFailed) R.string.inbox_search_failed else remoteError

    SubPageScaffold(stringResource(R.string.inbox_search_title), ::back) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().padding(horizontal = 16.dp)) {
            if (!choosing && (targetKey == null || target != null)) {
                OutlinedTextField(
                    query, { query = it }, modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    trailingIcon = if (loading) {
                        { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) }
                    } else null,
                    label = { Text(stringResource(if (targetKey == null) R.string.inbox_search_local_hint
                        else R.string.inbox_search_history_hint), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        if (remoteId == null) leaveEditing() else if (request == null) startRemoteSearch()
                    }),
                )
            }
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when {
                    choosing -> {
                        item("remote-title") { InboxSearchHeading(stringResource(R.string.inbox_search_remote_choose)) }
                        item("remote-policy") { Text(stringResource(R.string.inbox_search_remote_explain)) }
                        if (remoteTargets.isEmpty()) item("no-targets") { Text(stringResource(R.string.inbox_search_empty)) }
                        items(remoteTargets, key = { it.id }) { item ->
                            InboxSearchTarget(item, offline = HostedId.parse(item.id)?.let {
                                inboxSearchHost(devices.values, it)
                            } == null) { remoteKey = item.id; choosing = false }
                        }
                    }
                    targetKey != null && target == null -> item("missing") { Text(stringResource(R.string.inbox_search_missing)) }
                    remoteId != null && target != null -> {
                        item("target") {
                            InboxSearchHeading(stringResource(R.string.inbox_search_target_label, target.displayName, target.device))
                        }
                        if (remoteDevice == null) item("offline") { Text(stringResource(R.string.inbox_search_remote_offline)) }
                        else if (request == null) item("remote-send") {
                            Text(stringResource(R.string.inbox_search_remote_explain))
                            TextButton(onClick = ::startRemoteSearch, enabled = keyword.isNotEmpty()) {
                                Text(stringResource(R.string.inbox_search_remote_send))
                            }
                        }
                    }
                    targetKey == null -> {
                        if (remoteTargets.isNotEmpty()) item("remote") {
                            TextButton(onClick = { leaveEditing(); choosing = true }) {
                                Text(stringResource(R.string.inbox_search_remote_choose))
                            }
                        }
                        item("scope") { Text(stringResource(R.string.inbox_search_local_scope), style = MaterialTheme.typography.bodySmall) }
                        if (titleMatches.isNotEmpty()) item("contacts") { InboxSearchHeading(stringResource(R.string.inbox_search_contacts)) }
                        items(titleMatches, key = { "target:${it.id}" }) { item ->
                            InboxSearchTarget(item) { leaveEditing(); onOpen(item.id) }
                        }
                    }
                    target != null -> item("target") {
                        InboxSearchHeading(stringResource(R.string.inbox_search_target_label, target.displayName, target.device))
                    }
                }
                if (!choosing && (targetKey == null || target != null) && (remoteId == null || remoteDevice != null)) {
                    if (error != null) item("error") {
                        Text(stringResource(error), color = MaterialTheme.colorScheme.error)
                        if (error == R.string.inbox_search_failed) TextButton(onClick = {
                            if (remoteId == null) localAttempt++ else remoteAttempt++
                        }) { Text(stringResource(R.string.inbox_search_retry)) }
                    }
                    val finished = if (remoteId == null) keyword.isNotEmpty() && !loading && !localFailed else remoteMatches != null
                    if (finished && error == null && matches.isEmpty() && titleMatches.isEmpty()) {
                        item("empty") { Text(stringResource(R.string.inbox_search_empty)) }
                    }
                    if (matches.isNotEmpty()) {
                        item("messages") { InboxSearchHeading(stringResource(R.string.inbox_search_messages)) }
                        items(matches, key = { "hit:${it.hit.conversationId}:${it.hit.messageId}" }) { result ->
                            val hit = result.hit
                            targetsByKey[hit.conversationId]?.let { item ->
                                SearchHitCard(hit.copy(conversationTitle = item.displayName), keyword, item.device, result.sender) { leaveEditing(); onHit(hit) }
                            }
                        }
                    }
                    if (remoteId != null && remoteMatches?.more == true) {
                        item("more") { Text(stringResource(R.string.inbox_search_remote_more)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun InboxSearchHeading(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
}

@Composable
private fun InboxSearchTarget(item: SystemTarget, offline: Boolean = false, onClick: () -> Unit) {
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(item.displayName, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(item.device, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (offline) Text(stringResource(R.string.inbox_search_remote_offline), style = MaterialTheme.typography.bodySmall)
        }
    }
}
