package com.henry.dalapp.feature.chat

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.agent.ContextBudget
import com.henry.dalapp.host.HostContext
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.storage.HostedModel

internal fun HostContext?.toContextUsage(): ContextUsage =
    this?.estimate?.let { ContextUsage.Ready(it) } ?: ContextUsage.Unavailable

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HostedContextSheet(
    context: HostContext, model: HostedModel, run: HostRun?,
    onCompact: () -> Unit, onStop: () -> Unit, onDismiss: () -> Unit,
) {
    val label = stringResource(R.string.context_model_with_provider, model.name, model.service)
    ModalBottomSheet(onDismissRequest = onDismiss) {
        ContextSheetContent(
            contextUsage = context.toContextUsage(), inputLimit = context.limit, trigger = context.trigger,
            hasModel = true, modelLabel = label, cache = null, canCompact = context.canCompact,
            autoPercent = ContextBudget.DEFAULT_THRESHOLD, onChooseThreshold = null,
            isCompacting = run?.compacting == true, isGenerating = run != null && !run.compacting,
            onChooseModel = null, modelSetting = label, onCompact = onCompact,
            onStop = onStop.takeIf { run?.groupId.isNullOrEmpty() },
            readOnlyPolicy = stringResource(R.string.hosted_context_policy, label),
        )
    }
}
