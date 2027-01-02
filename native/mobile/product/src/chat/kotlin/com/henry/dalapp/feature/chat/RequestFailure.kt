package com.henry.dalapp.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.WireFailure
import com.henry.dalapp.contract.resident.WireSummaryRejection

@Composable
internal fun WireFailure.explanation(): String {
    val label = if (summary) stringResource(R.string.usage_summary, model) else model
    val heading = status?.let { label + " · " + stringResource(R.string.usage_http_code, it) } ?: label
    val reason = error ?: stringResource(when (rejection) {
        WireSummaryRejection.Empty -> R.string.usage_summary_empty
        WireSummaryRejection.NoSavings -> R.string.usage_summary_no_savings
        WireSummaryRejection.Budget -> R.string.usage_summary_large
        null -> status?.let { code ->
            if (code in 200..299) R.string.usage_incomplete_reply else R.string.usage_no_detail
        } ?: R.string.usage_no_status
    })
    return "$heading\n$reason"
}
