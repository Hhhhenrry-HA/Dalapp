package com.henry.dalapp.feature.chat

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.agent.ConversationUsage
import com.henry.dalapp.host.HostContext
import com.henry.dalapp.host.HostRun

internal fun HostContext?.toContextUsage(): ContextUsage =
    this?.let { value -> value.estimate?.let { ContextUsage.Ready(it, value.reported) } } ?: ContextUsage.Unavailable

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HostedContextSheet(
    context: HostContext?, usage: ContextUsage, receipts: ConversationUsage, model: ChatModelControl, run: HostRun?,
    clear: ClearHistoryAction?, compactModel: String?, compactModelKey: Any?, compactionProblem: String?,
    settingsSummary: CompactionSettingsSummary, onCompactionSettings: () -> Unit, manageable: Boolean, actionable: Boolean,
    onCompact: () -> Unit, onStop: () -> Unit, onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        ContextSheetContent(
            model = model,
            contextUsage = usage, inputLimit = context?.limit ?: 0, trigger = context?.trigger,
            cache = receipts.cache?.total,
            canCompact = manageable && compactModel != null && context?.canCompact == true,
            compactModel = compactModel,
            compactModelKey = compactModelKey,
            compactionProblem = compactionProblem,
            isCompacting = run?.compacting == true, isGenerating = run != null && !run.compacting,
            onCompact = onCompact,
            onStop = onStop.takeIf { actionable && run?.groupId.isNullOrEmpty() },
            compactionSettingsSummary = settingsSummary,
            onCompactionSettings = onCompactionSettings,
            clear = clear,
            notice = if (!actionable) stringResource(R.string.hosted_context_wait) else null,
        )
    }
}
