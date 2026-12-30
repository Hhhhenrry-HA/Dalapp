package com.henry.dalapp.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.R
import com.henry.dalapp.storage.RequestFailure

@Composable
internal fun RequestFailure.explanation(): String {
    val label = if (summary) stringResource(R.string.usage_summary, model) else model
    val heading = status?.let { label + " · " + stringResource(R.string.usage_http_code, it) } ?: label
    val reason = error ?: stringResource(when (rejection) {
        "Empty" -> R.string.usage_summary_empty
        "NoSavings" -> R.string.usage_summary_no_savings
        "Budget" -> R.string.usage_summary_large
        else -> if (status == null) R.string.usage_no_status else R.string.usage_no_detail
    })
    return "$heading\n$reason"
}
