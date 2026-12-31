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
import com.henry.dalapp.designsystem.R as DesignR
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
) {
    var today by remember { mutableStateOf(LocalDate.now()) }
    LifecycleResumeEffect(Unit) { today = LocalDate.now(); onPauseOrDispose { } }
    val rows = inbox.messages
    if ((!ready || inbox.loading) && rows.isEmpty() && !inbox.failed) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    LazyColumn(state = list, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        if (rows.isEmpty() && !inbox.failed) item(key = "start") {
            val single = inbox.directory.singleOrNull()?.takeIf { inbox.groups.isEmpty() && !it.hidden }
            if (single != null) {
                Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ChatAvatar(single.key, single.name, Modifier.size(72.dp))
                    PrimaryName(single.name)
                    FilledTonalButton(onClick = { onOpen(single.key) }) { Text(stringResource(R.string.home_start_chat)) }
                }
            } else HomeHint(Icons.Rounded.Forum, R.string.home_no_messages, R.string.home_empty) {
                FilledTonalButton(onClick = { onNavigate(Route.Contacts) }) { Text(stringResource(R.string.home_contacts)) }
            }
        }
        items(rows, key = { "chat:${it.key}" }) { row ->
            MessageRow(row, inbox.actions, today, Modifier.animateItem(), onProfile = { onNavigate(Route.Contact(row.key)) }) {
                onOpen(row.key)
            }
        }
    }
}

/** Status can take precedence over the excerpt; it never changes the last-message time or order. */
@Composable
private fun InboxRow.caption(): String = when {
    attention -> stringResource(DesignR.string.status_waiting_for_you)
    draft != null -> stringResource(R.string.inbox_draft, draft.ifBlank { stringResource(R.string.inbox_attachment) })
    active -> stringResource(DesignR.string.status_replying)
    excerpt.isNotBlank() -> excerpt
    else -> stringResource(R.string.inbox_empty_history)
}

@Composable
private fun MessageRow(
    row: InboxRow, actions: InboxActions, today: LocalDate, modifier: Modifier, onProfile: () -> Unit, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    var menu by remember { mutableStateOf(false) }
    val options = row.options(actions, onProfile)
    val muted = row.muted
    val unread = if (row.unread) 1 else 0
    val title = row.name
    Box(modifier) {
        Row(Modifier.fillMaxWidth().background(if (row.pinned) colors.surfaceContainerLow else colors.surface)
            .combinedClickable(role = Role.Button, onClick = onClick,
                onLongClickLabel = stringResource(R.string.home_chat_options),
                onLongClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); menu = true })
            .semantics { customActions = options.map { option -> CustomAccessibilityAction(option.label) { option.go(); true } } }
            .heightIn(min = 78.dp).padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box {
                ChatAvatar(row.key, row.name, Modifier.size(50.dp))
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
                    if (row.pinned) Icon(Icons.Rounded.PushPin, stringResource(R.string.inbox_pin),
                        Modifier.size(14.dp), tint = colors.outline)
                    row.at.takeIf { it > 0 }?.let {
                        Text(moment(it, today), style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant, maxLines = 1)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(row.caption().replace('\n', ' ').replace('\r', ' '), modifier = Modifier.weight(1f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                        color = when {
                            row.attention -> colors.tertiary
                            row.draft != null || row.active -> colors.primary
                            else -> colors.onSurfaceVariant
                        })
                    if (muted) Icon(Icons.Rounded.NotificationsOff, stringResource(R.string.inbox_mute),
                        Modifier.size(15.dp), tint = colors.outline)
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
    options += Option(stringResource(if (pinned) R.string.inbox_unpin else R.string.inbox_pin)) {
        actions.pin(key, !pinned)
    }
    val read = unread
    if (stamp != 0L) options += Option(stringResource(if (read) R.string.inbox_mark_read else R.string.inbox_mark_unread)) {
        actions.read(key, if (read) stamp else 0)
    }
    options += Option(stringResource(if (muted) R.string.inbox_unmute else R.string.inbox_mute)) {
        actions.mute(key, !muted)
    }
    if (!group && host == null) options += Option(stringResource(R.string.home_contact), onProfile)
    if (!attention && !active) options += Option(stringResource(R.string.inbox_hide)) {
        actions.hide(key, stamp)
    }
    return options
}
