package com.henry.dalapp.feature.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.agent.ApiHttpRisk

@Composable
internal fun ApiHttpNotice(risk: ApiHttpRisk?, networkHttpSupported: Boolean = true) {
    val notice = when (risk) {
        ApiHttpRisk.LOOPBACK -> R.string.settings_http_loopback
        ApiHttpRisk.NETWORK -> if (networkHttpSupported) R.string.settings_http_network else R.string.settings_http_speech_network
        null -> return
    }
    Text(stringResource(notice), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
