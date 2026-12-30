package com.henry.dalapp.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.storage.*
import com.henry.dalapp.ui.chat.*
import com.henry.dalapp.ui.components.*
import java.text.NumberFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
internal data class MemberReading(
    val assistant: String,
    val tokens: Int? = null,
    val limit: Int? = null,
    val trigger: Int? = null,
    val summary: String? = null,
    val compactions: Int = 0,
    val cache: Double? = null,
    val seen: JsonObject? = null,
    val model: String? = null,
) {
    val display get() = tokens?.let { ContextUsage.Ready(it) } ?: ContextUsage.Unavailable
}

@Serializable
internal data class GroupPublicStats(val messages: Long, val characters: Long, val images: Long, val audio: Long, val files: Long)

@Serializable
internal data class GroupUsage(
    val members: List<MemberReading>,
    val totals: GroupPublicStats?,
    val busy: Boolean,
    val history: JsonObject,
)

@Composable
internal fun GroupContextButton(
    roster: List<GroupMember>,
    recipients: List<String>,
    context: GroupUsage?,
    work: GroupActivity?,
    modifier: Modifier,
    onClick: () -> Unit
) {
    val relevant = if (recipients.isEmpty()) roster else roster.filter { it.id in recipients }
    val compacting = work?.active?.firstOrNull { it.flag("compacting") }?.string("assistant")
    val known = relevant.mapNotNull { member ->
        val data = context?.members?.find { it.assistant == member.id } ?: return@mapNotNull null
        val used = data.tokens ?: return@mapNotNull null
        val limit = data.limit?.takeIf { it > 0 } ?: return@mapNotNull null
        Triple(member, data, used.toDouble() / limit)
    }
    val top = known.maxByOrNull { it.third }
    val label = when {
        compacting != null -> stringResource(R.string.group_context_compacting_by, roster.first { it.id == compacting }.nameIn(roster))
        top != null -> {
            val source = when {
                relevant.size == 1 -> R.string.group_context_selected_estimate
                known.size == relevant.size -> R.string.group_context_highest
                else -> R.string.group_context_highest_known
            }
            stringResource(source, top.first.labelIn(roster), (top.third * 100).toInt())
        }
        relevant.size == 1 -> stringResource(R.string.group_context_selected_pending, relevant.single().name)
        else -> stringResource(R.string.group_context)
    }
    val data = top?.second
    ContextUsageButton(data?.display ?: ContextUsage.Unavailable, data?.limit ?: 0, data?.trigger, compacting != null,
        onClick, modifier, label, true)
}

private data class Confirmation(val member: GroupMember, val seen: JsonObject, val name: String, val provider: String)

@Composable
internal fun GroupContextScreen(
    binding: GroupBinding,
    shown: GroupHeader,
    usage: GroupUsage?,
    work: GroupActivity?,
    saving: Boolean,
    issue: Int?,
    back: () -> Unit,
    refresh: () -> Unit,
    compact: (JsonObject) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var confirmation by remember { mutableStateOf<Confirmation?>(null) }
    var summaryId by remember { mutableStateOf<String?>(null) }
    var serviceIssue by remember { mutableStateOf<Int?>(null) }
    val roster = shown.profile.members
    val number = remember { NumberFormat.getIntegerInstance() }
    val editable = usage?.busy == false && !saving && work?.running == false
    BackHandler(onBack = back)
    SubPageScaffold(stringResource(R.string.group_context), back) { padding ->
        Column(Modifier.fillMaxSize().padding(padding), horizontalAlignment = Alignment.CenterHorizontally) {
            LazyColumn(
                Modifier.dalappPageWidth().fillMaxSize().padding(horizontal = DalappSpacing.Page),
                contentPadding = PaddingValues(vertical = DalappSpacing.Page),
                verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page)
            ) {
                item {
                    (issue ?: serviceIssue)?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                    SectionCard(stringResource(R.string.group_public_history), stringResource(R.string.group_public_history_note)) {
                        val stats = usage?.totals
                        if (stats == null) Text(stringResource(R.string.group_context_reading)) else {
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
                    val data = usage?.members?.find { it.assistant == member.id }
                    val seen = data?.seen
                    val compacting = work?.active?.any { it.string("assistant") == member.id && it.flag("compacting") } == true
                    SectionCard(member.nameIn(roster), member.device) {
                        if (compacting) Text(stringResource(R.string.group_context_compacting))
                        if (data != null) {
                            ContextReadout(data.display, data.limit ?: 0, data.trigger, data.cache?.let(::CacheHits))
                            if (data.compactions > 0) Text(pluralStringResource(R.plurals.group_context_compactions, data.compactions, data.compactions))
                            if (!data.summary.isNullOrBlank()) TextButton({ summaryId = member.id }) {
                                Text(stringResource(R.string.group_context_summary))
                            }
                        }
                        TextButton({ serviceIssue = null; refresh() }, enabled = !saving) { Text(stringResource(R.string.group_context_refresh)) }
                        TextButton(enabled = editable && seen != null, onClick = {
                            if (seen != null) scope.launch {
                                try {
                                    serviceIssue = null
                                    confirmation = Confirmation(member, seen, checkNotNull(data.model), binding.summaryService(seen))
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    serviceIssue = R.string.group_compact_changed
                                }
                            }
                        }) { Text(stringResource(R.string.context_compact)) }
                        when {
                            work?.running == true && !compacting -> Text(stringResource(R.string.group_edit_busy))
                            data != null && data.model == null -> Text(stringResource(R.string.context_model_unavailable))
                            editable && data != null && seen == null -> Text(stringResource(R.string.context_compact_unavailable))
                        }
                    }
                }
            }
        }
    }
    confirmation?.let { ask ->
        GroupConfirm(stringResource(R.string.context_compact),
            stringResource(R.string.group_compact_confirm, ask.member.labelIn(roster), modelLabel(ask.name, ask.provider)),
            editable && usage.members.any { it.seen == ask.seen }, { confirmation = null }, destructive = false) {
            confirmation = null
            compact(ask.seen)
        }
    }
    roster.singleOrNull { it.id == summaryId }?.let { member ->
        usage?.members?.find { it.assistant == member.id }?.summary?.let { summary ->
            DocumentReader(stringResource(R.string.group_member_summary, member.labelIn(roster)), summary) { summaryId = null }
        }
    }
}
