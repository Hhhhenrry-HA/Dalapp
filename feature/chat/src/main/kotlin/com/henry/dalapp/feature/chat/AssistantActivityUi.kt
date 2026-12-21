package com.henry.dalapp.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CallSplit
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.session.GenerationPhase
import com.henry.dalapp.storage.DelegationReceipt
import com.henry.dalapp.storage.Delegation
import com.henry.dalapp.storage.DelegationStatus
import com.henry.dalapp.ui.components.MessageAttachmentsView

enum class AssistantPresence(val label: Int) {
    IDLE(R.string.assistant_idle), BUSY(R.string.assistant_busy), APPROVAL(R.string.assistant_waiting),
    OFFLINE(R.string.assistant_offline), CONNECTING(R.string.assistant_connecting), UPGRADE(R.string.assistant_upgrade);

    companion object {
        fun local(activity: AssistantActivity?) = when {
            activity == null -> IDLE
            activity.awaitingApproval -> APPROVAL
            else -> BUSY
        }

        fun hosted(run: com.henry.dalapp.host.HostRun?) = when {
            run == null -> IDLE
            run.status == "APPROVAL" -> APPROVAL
            else -> BUSY
        }
    }
}

@Composable
fun PresenceLabel(presence: AssistantPresence) {
    val colors = MaterialTheme.colorScheme
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).background(when (presence) {
            AssistantPresence.IDLE -> colors.outline
            AssistantPresence.BUSY -> colors.primary
            AssistantPresence.APPROVAL, AssistantPresence.UPGRADE -> colors.tertiary
            AssistantPresence.OFFLINE -> colors.error
            AssistantPresence.CONNECTING -> colors.outlineVariant
        }, CircleShape))
        Text(stringResource(presence.label), style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun AssistantWorkStatus(activity: AssistantActivity?, modifier: Modifier = Modifier, maxLines: Int = 2) {
    val color = MaterialTheme.colorScheme
    val topic = activity?.topic?.takeIf { it.isNotBlank() } ?: stringResource(R.string.assistant_work_default)
    val caption = when (activity?.phase) {
        null -> stringResource(R.string.assistant_idle)
        GenerationPhase.PREPARING -> stringResource(R.string.assistant_work_preparing, topic)
        GenerationPhase.GENERATING -> stringResource(R.string.assistant_work_active, topic)
        GenerationPhase.COMPACTING -> stringResource(R.string.assistant_work_compacting)
        GenerationPhase.APPROVAL -> stringResource(R.string.assistant_work_approval, topic)
    }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).background(when {
            activity == null -> color.outlineVariant
            activity.awaitingApproval || activity.fromName != null -> color.tertiary
            else -> color.primary
        }, CircleShape))
        // Reserve the issuer's own label: a long task can wrap or truncate, not displace it.
        Text(caption, modifier = Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall,
            color = color.onSurfaceVariant, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
        activity?.fromName?.let { issuer ->
            Text(stringResource(R.string.assistant_work_from, issuer), modifier = Modifier.widthIn(max = 96.dp),
                style = MaterialTheme.typography.labelSmall, color = color.tertiary,
                maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
        }
    }
}

/** Only a receipt paired with its own assistant call can anchor a card. */
internal fun ToolStep.delegationReceipt(): DelegationReceipt? = DelegationReceipt.from(call, receipt)

internal fun DelegationReceipt.current(ownerId: String?, snapshot: Map<String, Delegation>): Delegation? =
    snapshot[id]?.takeIf { it.ownerId == ownerId && it.receiptId == messageId && matches(it) }

/** A recipient can work for the same issuer again. Only the exact live handoff may
 * update an active card; neither archived results nor a normal chat inherit a later plan. */
internal class DelegationSnapshot(
    private val ownerId: String,
    private val records: Map<String, Delegation>,
    activities: Map<String, AssistantActivity>,
) {
    private val counts = buildMap {
        for ((target, activity) in activities) {
            val progress = activity.delegationProgress ?: continue
            val record = records[progress.delegationId] ?: continue
            if (activity.issuerId == ownerId && record.ownerId == ownerId && record.targetId == target &&
                activity.conversationId == target && record.status.active) put(record.id, progress)
        }
    }

    fun record(receipt: DelegationReceipt) = receipt.current(ownerId, records)
    fun progress(receipt: DelegationReceipt) = record(receipt)?.let { counts[it.id] }
}

internal class DelegationActivity(activity: ToolActivity?) {
    val cards = activity?.steps.orEmpty().mapNotNull(ToolStep::delegationReceipt).distinctBy(DelegationReceipt::id)
    // Leave unattached/unsuccessful receipts in tool history and keep any attachment access.
    val otherTools = if (cards.isEmpty()) activity else activity?.let { group ->
        val other = group.steps.filter { it.delegationReceipt() == null || it.receipt?.attachments.orEmpty().isNotEmpty() }
        if (other.isEmpty()) null else ToolActivity(other, other.filter { it.call != null }.map { it.batch.id }.distinct().size)
    }
}

@Composable
internal fun DelegationCards(
    cards: List<DelegationReceipt>,
    snapshot: DelegationSnapshot,
    onOpenRecipient: (String) -> Unit,
    onSaveImage: (MessageAttachment) -> Unit,
) {
    if (cards.isEmpty()) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (receipt in cards) key(receipt.id) {
            DelegationCard(receipt, snapshot.record(receipt), snapshot.progress(receipt), onOpenRecipient, onSaveImage)
        }
    }
}

@Composable
internal fun DelegationCard(
    receipt: DelegationReceipt,
    record: Delegation?,
    progress: DelegationProgress?,
    onOpen: (String) -> Unit,
    onSaveImage: (MessageAttachment) -> Unit,
) {
    val status = record?.status
    val result = when (status) {
        DelegationStatus.SUCCEEDED, DelegationStatus.FAILED, DelegationStatus.INTERRUPTED, DelegationStatus.STOPPED -> record?.detail.orEmpty()
        else -> ""
    }
    val color = MaterialTheme.colorScheme
    val statusColor = when (status) {
        DelegationStatus.APPROVAL -> color.tertiary
        DelegationStatus.FAILED, DelegationStatus.INTERRUPTED -> color.error
        DelegationStatus.RUNNING, DelegationStatus.SUCCEEDED -> color.primary
        else -> color.onSurfaceVariant
    }
    var showResult by rememberSaveable { mutableStateOf(false) }
    val name = record?.targetName ?: receipt.assistant
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = color.surfaceContainerLow) {
        Column(Modifier.padding(start = 14.dp, end = 10.dp, top = 12.dp, bottom = 2.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.CallSplit, contentDescription = null, modifier = Modifier.size(20.dp), tint = statusColor)
                Column {
                    Text(stringResource(R.string.assistant_delegated_to, name), style = MaterialTheme.typography.labelMedium,
                        color = color.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(receipt.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(status?.labelRes() ?: R.string.assistant_delegate_unknown),
                    style = MaterialTheme.typography.labelMedium, color = statusColor)
                if (progress != null) Text(stringResource(R.string.plan_count, progress.done, progress.total),
                    style = MaterialTheme.typography.labelMedium, color = color.onSurfaceVariant)
            }
            if (progress != null) LinearProgressIndicator(
                progress = { progress.done.toFloat() / progress.total }, modifier = Modifier.fillMaxWidth(), color = statusColor,
            )
            if (result.isNotBlank()) Text(result, style = MaterialTheme.typography.bodyMedium,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            MessageAttachmentsView(record?.images.orEmpty(), alignEnd = false, onSaveImage = onSaveImage)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                TextButton(onClick = { onOpen(receipt.assistantId) }) {
                    Text(stringResource(if (status == DelegationStatus.APPROVAL) R.string.assistant_delegate_review else R.string.assistant_delegate_open))
                }
                if (result.isNotBlank()) TextButton(onClick = { showResult = true }) {
                    Text(stringResource(R.string.assistant_delegate_result))
                }
            }
        }
    }
    if (showResult && result.isNotBlank()) AlertDialog(
        onDismissRequest = { showResult = false },
        title = { Text(receipt.title) },
        text = {
            SelectionContainer {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    Text(result)
                }
            }
        },
        confirmButton = { TextButton(onClick = { showResult = false }) { Text(stringResource(R.string.tool_close)) } },
    )
}

private fun DelegationStatus.labelRes() = when (this) {
    DelegationStatus.QUEUED -> R.string.assistant_delegate_queued
    DelegationStatus.RUNNING -> R.string.assistant_delegate_running
    DelegationStatus.APPROVAL -> R.string.assistant_delegate_approval
    DelegationStatus.SUCCEEDED -> R.string.assistant_delegate_succeeded
    DelegationStatus.FAILED -> R.string.assistant_delegate_failed
    DelegationStatus.INTERRUPTED -> R.string.assistant_delegate_interrupted
    DelegationStatus.STOPPED -> R.string.assistant_delegate_stopped
}

@Composable
internal fun SelectAssistantPrompt(onOpenDrawer: () -> Unit, onCreate: () -> Unit) {
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(24.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(22.dp)) {
                Icon(Icons.Rounded.PersonAdd, null, Modifier.padding(17.dp).size(28.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
            }
            Text(stringResource(R.string.assistant_choose_title), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.assistant_choose_message), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onOpenDrawer) { Text(stringResource(R.string.assistant_choose_action)) }
                Button(onClick = onCreate) { Text(stringResource(R.string.assistant_create_action)) }
            }
        }
    }
}
