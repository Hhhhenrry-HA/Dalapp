package com.henry.dalapp.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.feature.chat.CompactionSettingsLink
import com.henry.dalapp.feature.chat.CompactionSettingsSummary
import com.henry.dalapp.mobile.AndroidResident
import com.henry.dalapp.ui.components.ChatAvatar
import com.henry.dalapp.ui.components.dalappPageWidth
import com.henry.dalapp.ui.navigation.Route

private data class Page(val route: Route, val title: Int, val icon: ImageVector)
private val pages = listOf(
    Page(Route.Messages, R.string.home_messages, Icons.Rounded.Forum),
    Page(Route.Contacts, R.string.home_contacts, Icons.Rounded.People),
    Page(Route.Me, R.string.home_me, Icons.Rounded.Person),
)

/** Keep each root list's position when visiting a chat, scrolling Contacts or rotating. */
internal class HomeLists(val messages: LazyListState, val contacts: LazyListState, val me: LazyListState)

@Composable
internal fun rememberHomeLists(): HomeLists {
    val messages = rememberLazyListState()
    val contacts = rememberLazyListState()
    val me = rememberLazyListState()
    return remember(messages, contacts, me) { HomeLists(messages, contacts, me) }
}

@Composable
internal fun HomeScreen(
    page: Route, lists: HomeLists, inbox: Inbox, resident: AndroidResident, ready: Boolean, draftFailure: Boolean, retryDrafts: () -> Unit,
    onNavigate: (Route) -> Unit, onOpen: (String) -> Unit, onAdd: () -> Unit, onGroup: () -> Unit,
    onDsh: () -> Unit,
    onMove: (String, Boolean) -> Unit,
    compactionSummary: CompactionSettingsSummary?,
    network: com.henry.dalapp.network.NetworkPageBinding,
) {
    val palette = MaterialTheme.colorScheme
    val selected = pages.single { it.route == page }
    val count = inbox.unread
    val devices = if (page == Route.Contacts) rememberDevices(resident, load = false) else null
    val remoteScope = rememberCoroutineScope()
    var remote by remember { mutableStateOf<Vps?>(null) }
    remote?.let { ui ->
        VpsPages(ui) { remote = null }
        return
    }
    Scaffold(
        topBar = {
            Surface {
                Row(Modifier.statusBarsPadding().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .dalappPageWidth().heightIn(min = 60.dp).padding(start = 18.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(if (page == Route.Messages && count > 0) stringResource(R.string.home_messages_count, count)
                        else stringResource(selected.title),
                        Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (page != Route.Me) {
                        IconButton(onClick = { onNavigate(Route.Search()) }) {
                            Icon(Icons.Rounded.Search, stringResource(R.string.inbox_search_title))
                        }
                        Box {
                            var show by remember { mutableStateOf(false) }
                            IconButton(onClick = { show = true }, enabled = ready) {
                                Icon(Icons.Rounded.Add, stringResource(R.string.drawer_new))
                            }
                            DropdownMenu(expanded = show, onDismissRequest = { show = false }, shape = MaterialTheme.shapes.large) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.home_new_friend)) },
                                    leadingIcon = { Icon(Icons.Rounded.PersonAdd, null) }, onClick = { show = false; onAdd() })
                                DropdownMenuItem(text = { Text(stringResource(R.string.home_create_group)) },
                                    leadingIcon = { Icon(Icons.Rounded.GroupAdd, null) }, onClick = { show = false; onGroup() })
                            }
                        }
                    }
                }
            }
        },
        bottomBar = {
            Surface(color = palette.surfaceContainerLow) {
                NavigationBar(Modifier.dalappPageWidth(), containerColor = palette.surfaceContainerLow, tonalElevation = 0.dp) {
                    pages.forEach { entry ->
                        NavigationBarItem(selected = page == entry.route, onClick = { onNavigate(entry.route) },
                            icon = {
                                BadgedBox(badge = {
                                    if (entry.route == Route.Messages && count > 0) Badge { Text(shortCount(count)) }
                                }) { Icon(entry.icon, contentDescription = null) }
                            },
                            label = { Text(stringResource(entry.title), maxLines = 1, overflow = TextOverflow.Ellipsis) })
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).dalappPageWidth()) {
            if (draftFailure) TextButton(onClick = retryDrafts, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.home_drafts_failed), color = palette.error)
            }
            if (inbox.failed) TextButton(onClick = inbox.retry, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.inbox_load_failed), color = palette.error)
            }
            when (page) {
                Route.Messages -> MessageList(lists.messages, inbox, ready, onOpen, onNavigate)
                Route.Contacts -> Directory(lists.contacts, inbox, onNavigate, onOpen, onGroup, ready, onMove,
                    checkNotNull(devices), remoteScope) { remote = it }
                Route.Me -> MeList(lists.me, inbox, compactionSummary, onNavigate, onDsh, network)
                else -> error("Not a home destination")
            }
        }
    }
}

@Composable
private fun Directory(
    list: LazyListState, inbox: Inbox, onNavigate: (Route) -> Unit, onOpen: (String) -> Unit,
    onGroup: () -> Unit, ready: Boolean, onMove: (String, Boolean) -> Unit,
    devices: DeviceList, remoteScope: kotlinx.coroutines.CoroutineScope, openVps: (Vps) -> Unit,
) {
    var groups by rememberSaveable { mutableStateOf(false) }
    var counts by remember { mutableStateOf<Map<Long, Int>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    if (groups && inbox.groups.isNotEmpty()) {
        LaunchedEffect(inbox.actions, retry) {
            failed = false
            try {
                counts = inbox.actions.linkedMembers()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                counts = null
                failed = true
            }
        }
    }
    val remoteRows = if (groups || !ready) null else vpsDirectory(devices, remoteScope, openVps) { onNavigate(Route.Ssh) }
    LazyColumn(state = list, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item(key = "filter") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !groups, onClick = { groups = false }, label = { Text(stringResource(R.string.home_friends)) })
                FilterChip(selected = groups, onClick = { groups = true }, label = { Text(stringResource(R.string.home_groups)) })
            }
        }
        val rows = if (groups) inbox.groups else inbox.friends
        if (groups && failed) item(key = "retry_counts") {
            TextButton({ retry++ }) { Text(stringResource(R.string.remote_members_retry_count)) }
        }
        if (groups && rows.isEmpty()) item(key = "no_groups") {
            HomeHint(Icons.Rounded.GroupAdd, R.string.home_no_groups, R.string.home_new_group_hint) {
                FilledTonalButton(enabled = ready, onClick = onGroup) { Text(stringResource(R.string.home_create_group)) }
            }
        }
        itemsIndexed(rows, key = { _, row -> "contact:${row.key}" }) { index, row ->
            Row(Modifier.fillMaxWidth().animateItem().clickable(role = Role.Button) {
                if (row.group) onOpen(row.key) else onNavigate(Route.Contact(row.key))
            }.heightIn(min = 68.dp).padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                ChatAvatar(row.key, row.name, Modifier.size(46.dp))
                Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                    PrimaryName(row.name)
                    val linked = counts
                    val info = when {
                        row.room == null -> stringResource(R.string.resident_local)
                        linked == null || (row.members == 0 && row.room !in linked) -> stringResource(R.string.group_details)
                        else -> stringResource(R.string.home_group_count, row.members + (linked[row.room] ?: 0))
                    }
                    Text(info, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (!row.group && rows.size > 1) Box {
                    var show by remember { mutableStateOf(false) }
                    IconButton(onClick = { show = true }, enabled = ready) {
                        Icon(Icons.Rounded.MoreHoriz, stringResource(R.string.drawer_conversation_actions, row.name),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    DropdownMenu(expanded = show, onDismissRequest = { show = false }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.drawer_assistant_move_up)) }, enabled = index > 0,
                            leadingIcon = { Icon(Icons.Rounded.ArrowUpward, null) }, onClick = { show = false; onMove(row.key, true) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.drawer_assistant_move_down)) }, enabled = index < rows.lastIndex,
                            leadingIcon = { Icon(Icons.Rounded.ArrowDownward, null) }, onClick = { show = false; onMove(row.key, false) })
                    }
                }
            }
        }
        remoteRows?.invoke(this)
    }
}

@Composable
private fun MeList(list: LazyListState, inbox: Inbox, compactionSummary: CompactionSettingsSummary?, onNavigate: (Route) -> Unit, onDsh: () -> Unit, network: com.henry.dalapp.network.NetworkPageBinding) {
    val name = com.henry.dalapp.ui.components.LocalChatAvatarCatalog.current.titles["self"] ?: stringResource(R.string.home_me)
    LazyColumn(Modifier.fillMaxSize(), state = list,
        verticalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 24.dp)) {
        item {
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { onNavigate(Route.MyProfile) }
                .padding(start = 2.dp, end = 12.dp, top = 8.dp, bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                ChatAvatar("self", name, Modifier.size(68.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(stringResource(R.string.home_profile), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                NextIcon()
            }
        }
        item {
            PreferenceBlock {
                LinkRow(Icons.Rounded.Bookmarks, R.string.home_shared_memory) { onNavigate(Route.SharedMemory) }
                LinkRow(Icons.Rounded.Schedule, R.string.home_tasks) { onNavigate(Route.Tasks()) }
            }
        }
        item {
            PreferenceBlock {
                LinkRow(Icons.Rounded.Devices, R.string.assistant_drawer_devices) { onNavigate(Route.Environments) }
                LinkRow(Icons.Rounded.Hub, R.string.resident_family) { onNavigate(Route.Family) }
                LinkRow(Icons.Rounded.Web, R.string.home_dsh, onClick = onDsh)
                NetworkHomeEntry(network) { onNavigate(Route.Network) }
            }
        }
        item {
            PreferenceBlock {
                if (compactionSummary != null) CompactionSettingsLink(compactionSummary, { onNavigate(Route.CompactionSettings) },
                    icon = Icons.Rounded.Compress)
                LinkRow(Icons.Rounded.Settings, R.string.assistant_drawer_settings) { onNavigate(Route.Settings) }
                LinkRow(Icons.Rounded.Info, R.string.home_about) { onNavigate(Route.About) }
            }
        }
    }
}

@Composable
internal fun PrimaryName(name: String, modifier: Modifier = Modifier) {
    Text(name, modifier, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun PreferenceBlock(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(content = content)
    }
}

@Composable
internal fun LinkRow(icon: ImageVector, label: Int, summary: String? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
        .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(label), if (summary == null) Modifier.weight(1f) else Modifier,
            style = MaterialTheme.typography.bodyLarge)
        if (summary != null) {
            Text(summary, Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.End,
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        NextIcon()
    }
}

@Composable
private fun NextIcon() {
    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.outline)
}

@Composable
internal fun HomeHint(icon: ImageVector, heading: Int, hint: Int, action: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.secondaryContainer) {
            Icon(icon, null, Modifier.padding(18.dp).size(30.dp))
        }
        Text(stringResource(heading), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(hint), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        action()
    }
}
