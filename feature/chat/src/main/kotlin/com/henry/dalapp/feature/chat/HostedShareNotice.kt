package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.ui.chat.ChatNotice

@Composable
internal fun HostedShareNotice(failure: HostedShareResult, onRetry: () -> Unit, onCancel: () -> Unit) {
    val message = when (failure) {
        HostedShareResult.Full -> R.string.host_share_capacity
        HostedShareResult.ImportFailed -> R.string.host_share_copy_failed
        HostedShareResult.SaveFailed -> R.string.host_share_save_failed
        else -> return
    }
    Column {
        ChatNotice(stringResource(message), true)
        Row {
            TextButton(onClick = onRetry) { Text(stringResource(R.string.host_share_retry)) }
            TextButton(onClick = onCancel) { Text(stringResource(R.string.host_share_cancel)) }
        }
    }
}
