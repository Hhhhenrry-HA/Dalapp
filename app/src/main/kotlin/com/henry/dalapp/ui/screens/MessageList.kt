package com.henry.dalapp.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.henry.dalapp.R
import com.henry.dalapp.agent.ChatPreview
import com.henry.dalapp.agent.PreviewKind
import com.henry.dalapp.feature.chat.R as ChatR
import com.henry.dalapp.feature.chat.hostedTaskStatusLabel
import com.henry.dalapp.feature.chat.taskRunStatusLabel
import com.henry.dalapp.tasks.InboxTaskReceipt
import com.henry.dalapp.ui.components.ChatAvatar
import com.henry.dalapp.ui.navigation.Route
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun shortCount(count: Int) = if (count > 99) "99+" else count.toString()

private val clock = DateTimeFormatter.ofPattern("HH:mm")
private val sameYear = DateTimeFormatter.ofPattern("M/d")
private val previousYear = DateTimeFormatter.ofPattern("yy/M/d")

@Composable
private fun moment(epoch: Long, today: LocalDate): String {
    val at = Instant.ofEpochMilli(epoch).atZone(ZoneId.systemDefault())
    return when (at.toLocalDate()) {
        today -> clock.format(at)
        today.minusDays(1) -> stringResource(R.string.inbox_yesterday)
        else -> (if (today.year == at.year) sameYear else previousYear).format(at)
    }
}

@Composable
internal fun MessageList(
    list: LazyListState, inbox: Inbox, ready: Boolean, onOpen: (String) -> Unit, onNavigate: (Route) -> Unit,
    onOpenJournal: (String) -> Unit, onTask: (String) -> Unit,
) {
    var today by remember { mutableStateOf(LocalDate.now()) }
    LifecycleResumeEffect(Unit) { today = LocalDate.now(); onPauseOrDispose { } }
    val rows = inbox.messages
    if ((!ready || inbox.loading) && rows.isEmpty() && !inbox.failed) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    LazyColumn(state = list, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        // No invented sender for reminders or retired assistants. A receipt opens the original run.
        inbox.globalTask?.let { run -> item(key = "tasks") { PhoneReceipt(run, onTask) } }
        if (rows.isEmpty() && !inbox.failed) item(key = "start") {
            val single = inbox.friends.singleOrNull()?.takeIf { inbox.groups.isEmpty() && !it.hidden }
            if (single != null) {
                Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ChatAvatar(single.key, single.target.name, Modifier.size(72.dp))
                    PrimaryName(single.target.name)
                    FilledTonalButton(onClick = { onOpen(single.key) }) { Text(stringResource(R.string.home_start_chat)) }
                }
            } else HomeHint(Icons.Rounded.Forum, R.string.home_no_messages, R.string.home_empty) {
                FilledTonalButton(onClick = { onNavigate(Route.Contacts) }) { Text(stringResource(R.string.home_contacts)) }
            }
        }
        items(rows, key = { "chat:${it.key}" }) { row ->
            MessageRow(row, inbox.actions, today, Modifier.animateItem(), onProfile = { onNavigate(Route.Contact(row.key)) }) {
                val journal = row.journal
                if (journal != null && row.attention) onOpenJournal(journal) else onOpen(row.key)
            }
        }
    }
}

/** Status can take precedence over the excerpt; it never changes the last-message time or order. */
@Composable
private fun InboxRow.caption(): String = when {
    reconnect -> stringResource(R.string.inbox_reconnect)
    attention -> stringResource(if (journal == null) R.string.inbox_approval else R.string.inbox_task_approval)
    awaitingImport -> stringResource(R.string.integration_draft_waiting)
    draft != null -> stringResource(R.string.inbox_draft, draft.text.ifBlank {
        stringResource(if (draft.hasAttachments) R.string.inbox_attachment else R.string.inbox_mention)
    })
    phase != null -> stringResource(R.string.inbox_busy)
    preview != null -> preview.excerpt()
    task != null -> stringResource(R.string.inbox_task, task.title)
    hostedTask != null -> stringResource(R.string.inbox_task, hostedTask.taskTitle)
    connection != null -> stringResource(R.string.inbox_unavailable)
    else -> stringResource(R.string.inbox_empty_history)
}

@Composable
private fun ChatPreview.excerpt(): String {
    val body = when (kind) {
        PreviewKind.TEXT -> text
        PreviewKind.IMAGE -> stringResource(R.string.inbox_image)
        PreviewKind.FILE -> stringResource(R.string.inbox_file, text)
        PreviewKind.VOICE -> stringResource(R.string.inbox_voice)
        PreviewKind.VIDEO -> stringResource(R.string.inbox_video)
        PreviewKind.ATTACHMENT -> if (text.isBlank()) stringResource(R.string.inbox_attachment) else stringResource(R.string.inbox_file, text)
    }
    return sender?.let { stringResource(R.string.inbox_from, it, body) } ?: body
}

@Composable
private fun MessageRow(
    row: InboxRow, actions: InboxActions, today: LocalDate, modifier: Modifier, onProfile: () -> Unit, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    var menu by remember { mutableStateOf(false) }
    val options = row.options(actions, onProfile)
    val muted = row.prefs.muted
    val unread = row.unread
    val title = row.target.chatTitle(androidx.compose.ui.platform.LocalContext.current)
    Box(modifier) {
        Row(Modifier.fillMaxWidth().background(if (row.prefs.pinned) colors.surfaceContainerLow else colors.surface)
            .combinedClickable(role = Role.Button, onClick = onClick,
                onLongClickLabel = stringResource(R.string.home_chat_options),
                onLongClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); menu = true })
            .semantics { customActions = options.map { option -> CustomAccessibilityAction(option.label) { option.go(); true } } }
            .heightIn(min = 78.dp).padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box {
                ChatAvatar(row.key, row.target.name, Modifier.size(50.dp))
                if (unread > 0) {
                    val label = stringResource(R.string.inbox_badge, unread)
                    val badge = Modifier.align(Alignment.TopEnd).offset(4.dp, (-3).dp).clearAndSetSemantics { contentDescription = label }
                    if (muted) Box(badge.size(10.dp).background(colors.outline, CircleShape))
                    else Badge(modifier = badge) { Text(shortCount(unread)) }
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PrimaryName(title, Modifier.weight(1f))
                    if (row.prefs.pinned) Icon(Icons.Rounded.PushPin, stringResource(R.string.inbox_pin),
                        Modifier.size(14.dp), tint = colors.outline)
                    row.preview?.createdAt?.takeIf { it > 0 }?.let {
                        Text(moment(it, today), style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant, maxLines = 1)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(row.caption().replace('\n', ' ').replace('\r', ' '), modifier = Modifier.weight(1f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                        color = when {
                            row.attention -> colors.tertiary
                            row.draft != null || row.phase != null -> colors.primary
                            else -> colors.onSurfaceVariant
                        })
                    row.connection?.let { Text(stringResource(it.label), style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    if (muted) Icon(Icons.Rounded.NotificationsOff, stringResource(R.string.inbox_mute),
                        Modifier.size(15.dp), tint = colors.outline)
                }
                if (row.preview != null && row.taskIsLatest && row.phase == null && !row.reconnect) {
                    val task = row.task
                    val remote = row.hostedTask
                    if (task != null || remote != null) Text(
                        stringResource(R.string.inbox_task_status,
                            stringResource(if (task != null) taskRunStatusLabel(task.status) else hostedTaskStatusLabel(requireNotNull(remote).status)),
                            task?.title ?: remote?.taskTitle.orEmpty()),
                        color = colors.primary, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, shape = MaterialTheme.shapes.large) {
            options.forEach { option ->
                DropdownMenuItem(text = { Text(option.label) }, onClick = { menu = false; option.go() })
            }
        }
    }
}

private class Option(val label: String, val go: () -> Unit)

@Composable
private fun InboxRow.options(actions: InboxActions, onProfile: () -> Unit): List<Option> {
    val options = mutableListOf<Option>()
    options += Option(stringResource(if (prefs.pinned) R.string.inbox_unpin else R.string.inbox_pin)) {
        actions.change(key) { it.copy(pinned = !prefs.pinned) }
    }
    val read = unread > 0
    if (preview != null || read) options += Option(stringResource(if (read) R.string.inbox_mark_read else R.string.inbox_mark_unread)) {
        actions.markRead(key, read, preview, prefs)
    }
    options += Option(stringResource(if (prefs.muted) R.string.inbox_unmute else R.string.inbox_mute)) {
        actions.change(key) { it.copy(muted = !prefs.muted) }
    }
    options += Option(stringResource(if (group) R.string.home_group_preferences else R.string.home_contact), onProfile)
    if (!attention && !awaitingImport && phase == null) options += Option(stringResource(R.string.inbox_hide)) {
        actions.change(key) { it.copy(hiddenUntilId = lastId) }
    }
    return options
}

internal fun InboxRow.localReceipt(onTask: (String) -> Unit): (@Composable () -> Unit)? {
    val run = task?.takeIf { taskIsLatest && phase == null } ?: return null
    return { PhoneReceipt(run, onTask) }
}

internal fun InboxRow.hostedReceipt(): (@Composable (((com.henry.dalapp.host.HostTaskReceipt) -> Unit)?) -> Unit)? {
    val run = hostedTask?.takeIf { taskIsLatest && phase == null } ?: return null
    return { onOpen ->
        Receipt(run.taskTitle, stringResource(hostedTaskStatusLabel(run.status)),
            stringResource(ChatR.string.local_tasks_run_started, moment(run.startedAt, LocalDate.now())),
            if (onOpen == null) stringResource(R.string.inbox_offline_note) else null, onOpen?.let { open -> { open(run) } })
    }
}

@Composable
private fun PhoneReceipt(run: InboxTaskReceipt, onTask: (String) -> Unit) {
    Receipt(run.title, stringResource(if (run.isReminder) ChatR.string.local_tasks_kind_reminder else taskRunStatusLabel(run.status)),
        moment(run.finishedAt, LocalDate.now()), run.detail.takeIf { it.isNotBlank() }) { onTask(run.runId) }
}

@Composable
private fun Receipt(title: String, status: String, time: String, detail: String?, onClick: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = MaterialTheme.shapes.large, color = colors.surfaceContainerLow) {
        Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(role = Role.Button,
            onClickLabel = stringResource(ChatR.string.local_tasks_run_details), onClick = onClick) else Modifier)
            .padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Rounded.Schedule, stringResource(R.string.home_tasks), Modifier.size(22.dp), tint = colors.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(R.string.inbox_task_status, status, time), style = MaterialTheme.typography.labelMedium,
                    color = colors.primary)
                PrimaryName(title)
                if (detail != null) Text(detail, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (onClick != null) Icon(Icons.Rounded.ChevronRight, null, tint = colors.outline)
        }
    }
}
