package com.henry.dalapp.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.nameIn
import com.henry.dalapp.agent.labelIn
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SectionCard
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date

@Composable
internal fun GroupContextScreen(
    thread: GroupThread,
    stats: GroupPublicStats?,
    context: GroupContextUi,
    editable: Boolean,
    onBack: () -> Unit,
    onRefresh: (GroupMember) -> Unit,
    onCompact: (GroupMember) -> Unit,
) {
    var confirmId by rememberSaveable { mutableStateOf<String?>(null) }
    var summaryId by rememberSaveable { mutableStateOf<String?>(null) }
    val roster = thread.profile.members
    val anchor = thread.events.lastOrNull()?.id
    val number = groupNumberFormat()
    BackHandler(onBack = onBack)
    SubPageScaffold(stringResource(R.string.group_context), onBack) { padding ->
        Column(Modifier.fillMaxSize().padding(padding), horizontalAlignment = Alignment.CenterHorizontally) {
            LazyColumn(
                Modifier.dalappPageWidth().fillMaxSize().padding(horizontal = DalappSpacing.Page),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = DalappSpacing.Page),
                verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page),
            ) {
                item {
                    SectionCard(stringResource(R.string.group_public_history), stringResource(R.string.group_public_history_note)) {
                        if (stats == null) GroupContextStatus(stringResource(R.string.group_context_reading)) else {
                            Text(stringResource(R.string.group_public_counts, number.format(stats.messages), number.format(stats.characters)))
                            Text(stringResource(R.string.group_public_attachments, number.format(stats.images), number.format(stats.audio), number.format(stats.files)))
                        }
                    }
                }
                item {
                    Text(stringResource(R.string.group_member_contexts), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.group_context_refresh_notice), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(roster, key = GroupMember::id) { member ->
                    val entry = context.entries[member.id]
                    val data = entry?.value
                    val reading = context.reading[member.id] == true
                    val compacting = context.compacting == member.id
                    val remote = HostedId.parse(member.id) != null
                    val stale = entry != null && data != null && (entry.anchor != anchor || entry.failed)
                    SectionCard(member.nameIn(roster), member.device) {
                        when {
                            compacting -> GroupContextStatus(stringResource(R.string.group_context_compacting))
                            reading -> GroupContextStatus(stringResource(R.string.group_context_reading))
                            entry?.failure == GroupContextUi.Failure.COMPACT -> GroupContextStatus(stringResource(R.string.group_compact_failed))
                            entry?.failed == true -> GroupContextStatus(stringResource(R.string.group_context_unavailable))
                            data == null -> GroupContextStatus(stringResource(if (remote) R.string.group_context_remote_pending else R.string.group_context_pending))
                        }
                        if (data != null) {
                            if (stale) GroupContextStatus(stringResource(R.string.group_context_stale))
                            GroupMemberUsage(data, stale)
                            if (!data.summary.isNullOrBlank()) TextButton(onClick = { summaryId = member.id }) {
                                Text(stringResource(R.string.group_context_summary))
                            }
                        }
                        TextButton(enabled = editable && !reading && context.compacting == null, onClick = { onRefresh(member) }) {
                            Text(stringResource(R.string.group_context_refresh))
                        }
                        val canCompact = data?.canCompact == true && !stale && !reading && editable && context.compacting == null
                        TextButton(enabled = canCompact, onClick = { confirmId = member.id }) {
                            Text(stringResource(R.string.context_compact_now))
                        }
                        when {
                            !editable -> GroupContextStatus(stringResource(R.string.group_edit_busy))
                            data != null && !data.canCompact -> GroupContextStatus(stringResource(R.string.context_compact_unavailable))
                        }
                    }
                }
            }
        }
    }
    roster.singleOrNull { it.id == confirmId }?.let { member ->
        val entry = context.entries[member.id]
        GroupConfirm(stringResource(R.string.context_compact_now), stringResource(R.string.group_compact_confirm, member.labelIn(roster)),
            editable && context.compacting == null && context.reading[member.id] != true &&
                entry?.value?.canCompact == true && entry.anchor == anchor && !entry.failed,
            onClose = { confirmId = null }, destructive = false) {
            confirmId = null
            onCompact(member)
        }
    }
    roster.singleOrNull { it.id == summaryId }?.let { member ->
        context.entries[member.id]?.value?.summary?.takeIf { it.isNotBlank() }?.let { summary ->
            AlertDialog(onDismissRequest = { summaryId = null },
                title = { Text(stringResource(R.string.group_member_summary, member.labelIn(roster))) },
                text = { SelectionContainer { Text(summary, Modifier.heightIn(max = 470.dp).verticalScroll(rememberScrollState())) } },
                confirmButton = { TextButton(onClick = { summaryId = null }) { Text(stringResource(R.string.group_close)) } })
        }
    }
}

@Composable
private fun GroupMemberUsage(data: GroupMemberContext, stale: Boolean) {
    val number = groupNumberFormat()
    val fraction = data.fraction
    val tokens = data.tokens
    val limit = data.limit
    if (fraction != null && tokens != null && limit != null) {
        val label = when {
            stale -> R.string.group_context_snapshot_usage
            data.reported -> R.string.context_measured_usage
            else -> R.string.context_usage
        }
        Text(stringResource(label, number.format(tokens), number.format(limit), (fraction * 100.0).toInt()))
        LinearProgressIndicator(progress = { fraction.toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
    } else {
        if (tokens != null) GroupContextStatus(stringResource(R.string.group_context_tokens_only, number.format(tokens)))
        if (limit != null) GroupContextStatus(stringResource(R.string.group_context_limit_only, number.format(limit)))
        if (tokens == null && limit == null) GroupContextStatus(stringResource(R.string.context_usage_unavailable))
    }
    data.threshold?.let { GroupContextStatus(stringResource(R.string.group_context_threshold, number.format(it))) }
    data.lastInput?.let { GroupContextStatus(stringResource(R.string.context_last_input, number.format(it))) }
    data.cache?.let { cache ->
        cache.last?.let { GroupContextStatus(stringResource(R.string.group_context_cache_last, number.format(it.hits), number.format(it.input))) }
        GroupContextStatus(stringResource(R.string.group_context_cache_total, number.format(cache.total.hits), number.format(cache.total.input)))
    }
    GroupContextStatus(stringResource(R.string.group_context_compactions, data.compactions))
    data.lastUpdatedAt?.let { time ->
        val locale = LocalConfiguration.current.locales[0]
        val date = remember(locale, time) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale).format(Date(time)) }
        GroupContextStatus(stringResource(R.string.group_context_updated, date))
    }
}

@Composable
private fun GroupContextStatus(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun groupNumberFormat(): NumberFormat {
    val locale = LocalConfiguration.current.locales[0]
    return remember(locale) { NumberFormat.getIntegerInstance(locale) }
}

@Composable
internal fun GroupContextButton(
    roster: List<GroupMember>,
    recipients: List<String>,
    context: GroupContextUi,
    activity: GroupActivity?,
    anchor: String?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val relevant = if (recipients.isEmpty()) roster else roster.filter { it.id in recipients }
    val compacting = roster.firstOrNull { it.id == context.compacting } ?: activity?.responders?.firstOrNull { it.compacting }?.member
    val measured = relevant.mapNotNull { member ->
        val entry = context.entries[member.id] ?: return@mapNotNull null
        val fraction = entry.value?.fraction ?: return@mapNotNull null
        Triple(member, entry, fraction)
    }
    val fresh = measured.filter { (_, entry, _) -> entry.anchor == anchor && !entry.failed }
    val top = fresh.ifEmpty { measured }.maxByOrNull { it.third }
    val label = when {
        compacting != null -> stringResource(R.string.group_context_compacting_by, compacting.name)
        top != null -> {
            val (member, entry, fraction) = top
            val latest = entry.anchor == anchor && !entry.failed
            val source = when {
                !latest -> R.string.group_context_last_snapshot
                relevant.size == 1 -> if (entry.value?.reported == true) R.string.group_context_selected_measured else R.string.group_context_selected_estimate
                relevant.all { context.entries[it.id]?.let { item -> item.anchor == anchor && !item.failed && item.value?.fraction != null } == true } -> R.string.group_context_highest
                else -> R.string.group_context_highest_known
            }
            stringResource(source, member.labelIn(roster), (fraction * 100.0).toInt())
        }
        relevant.size == 1 -> stringResource(R.string.group_context_selected_pending, relevant.single().name)
        else -> stringResource(R.string.group_context)
    }
    val data = top?.second?.value?.takeIf { fresh.isNotEmpty() }
    val usage = data?.tokens?.let { ContextUsage.Ready(it, data.reported) } ?: ContextUsage.Unavailable
    ContextUsageButton(usage, data?.limit ?: 0, data?.threshold, compacting != null, onClick,
        modifier = modifier, description = label, showUnavailable = true)
}
