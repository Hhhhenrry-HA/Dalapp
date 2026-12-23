package com.henry.dalapp.feature.chat

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.agent.ContextBudget
import com.henry.dalapp.agent.ConversationUsage
import com.henry.dalapp.host.HostContext
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.storage.HostedModel

internal fun HostContext?.toContextUsage(): ContextUsage =
    this?.let { value -> value.estimate?.let { ContextUsage.Ready(it, value.reported) } } ?: ContextUsage.Unavailable

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HostedContextSheet(
    context: HostContext?, usage: ContextUsage, receipts: ConversationUsage, model: HostedModel?, run: HostRun?, clear: ClearHistoryAction?,
    manageable: Boolean, actionable: Boolean,
    onCompact: () -> Unit, onStop: () -> Unit, onDismiss: () -> Unit,
) {
    val label = model?.let { stringResource(R.string.context_model_with_provider, it.name, it.service) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        ContextSheetContent(
            contextUsage = usage, inputLimit = context?.limit ?: 0, trigger = context?.trigger,
            hasModel = model != null, modelLabel = label, receipts = receipts,
            canCompact = manageable && model != null && context?.canCompact == true,
            autoPercent = ContextBudget.DEFAULT_THRESHOLD, onChooseThreshold = null,
            isCompacting = run?.compacting == true, isGenerating = run != null && !run.compacting,
            onChooseModel = null, modelSetting = label ?: stringResource(R.string.context_model_missing), onCompact = onCompact,
            onStop = onStop.takeIf { actionable && run?.groupId.isNullOrEmpty() }, clear = clear,
            readOnlyPolicy = if (!actionable) stringResource(R.string.hosted_context_wait)
                else label?.let { stringResource(R.string.hosted_context_policy, it) },
        )
    }
}
