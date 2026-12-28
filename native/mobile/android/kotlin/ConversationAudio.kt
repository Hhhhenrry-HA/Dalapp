package com.henry.dalapp.mobile

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

@Composable internal fun ReadingControls(reading: PanelReader.Playback, stop: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        val status = when (reading.phase) {
            PanelReader.Phase.PREPARING -> R.string.panel_read_starting
            PanelReader.Phase.READING -> R.string.panel_read_playing
            PanelReader.Phase.PAUSED -> R.string.panel_read_paused
        }
        Text(stringResource(status), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        when (reading.phase) {
            PanelReader.Phase.PREPARING -> Unit
            PanelReader.Phase.READING -> TextButton(onClick = reading::pause) { Text(stringResource(R.string.panel_read_pause)) }
            PanelReader.Phase.PAUSED -> TextButton(onClick = reading::resume) { Text(stringResource(R.string.panel_read_resume)) }
        }
        TextButton(onClick = stop) { Text(stringResource(R.string.panel_read_stop)) }
    }
}

@Composable internal fun DictationControls(page: PanelActivity, draft: MutableState<String>, enabled: Boolean) {
    val input = page.dictation
    val window = page.windowTicket
    var permission by remember { mutableStateOf<Boolean?>(null) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permission = it }
    DisposableEffect(input, draft) { onDispose { input.cancel() } }
    val phase = input.phase
    BackHandler(enabled = phase != null, onBack = input::cancel)
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (phase == null) {
            TextButton(modifier = Modifier.action(PanelAction.DICTATE), enabled = enabled && window != null, onClick = {
                permission = null
                if (window != null) input.begin(window, draft) { request.launch(Manifest.permission.RECORD_AUDIO) }
            }) { Text(stringResource(R.string.panel_listen)) }
            when {
                input.error != 0 -> Problem(input.error)
                permission == false -> Problem(R.string.panel_listen_denied)
                permission == true -> Text(stringResource(R.string.panel_listen_granted), style = MaterialTheme.typography.bodySmall)
            }
        } else {
            val status = when (phase) {
                PanelDictation.Phase.PREPARING -> R.string.panel_listen_starting
                PanelDictation.Phase.LISTENING -> R.string.panel_listen_ready
                PanelDictation.Phase.FINISHING -> R.string.panel_listen_finishing
            }
            Text(stringResource(status), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            if (phase == PanelDictation.Phase.LISTENING) {
                TextButton(onClick = input::finish) { Text(stringResource(R.string.panel_listen_finish)) }
            }
            TextButton(onClick = input::cancel) { Text(stringResource(R.string.panel_cancel)) }
        }
    }
}
