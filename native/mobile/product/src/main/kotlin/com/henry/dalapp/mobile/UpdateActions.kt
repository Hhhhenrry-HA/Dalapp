package com.henry.dalapp.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.R
import kotlinx.serialization.json.jsonPrimitive

@Composable
internal fun UpdateNotice(updates: AndroidUpdates) {
    if (!updates.enabled) return
    LifecycleResumeEffect(updates) {
        updates.check(automatic = true)
        onPauseOrDispose { }
    }
    val status by updates.state.collectAsStateWithLifecycle()
    if (status.notice) AlertDialog(
        onDismissRequest = updates::dismiss,
        title = { Text(stringResource(R.string.apk_new_version)) },
        text = { UpdateActions(updates, dialog = true) },
        confirmButton = {
            TextButton(onClick = updates::dismiss) { Text(stringResource(R.string.apk_later)) }
        },
    )
}

@Composable
internal fun UpdateActions(updates: AndroidUpdates, dialog: Boolean = false) {
    if (!updates.enabled) return
    val status by updates.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(if (dialog) 0.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            status.checking -> LinearProgressIndicator(Modifier.fillMaxWidth())
            status.current -> Text(stringResource(R.string.apk_current))
            status.offer != null -> {
                val release = checkNotNull(status.offer)
                Text(stringResource(if (status.ready) R.string.apk_ready else R.string.apk_available,
                    release.getValue("version").jsonPrimitive.content))
                if (status.loading) {
                    val percent = status.percent
                    if (percent == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
                    TextButton(onClick = updates::cancel) { Text(stringResource(R.string.apk_cancel)) }
                } else {
                    Row {
                        if (status.ready) Button(onClick = updates::install) { Text(stringResource(R.string.apk_install)) }
                        else Button(onClick = updates::download) { Text(stringResource(R.string.apk_download)) }
                        TextButton(onClick = {
                            val view = android.content.Intent(android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(release.getValue("page").jsonPrimitive.content))
                            try { context.startActivity(view) }
                            catch (_: android.content.ActivityNotFoundException) {
                                android.widget.Toast.makeText(context, R.string.apk_browser, android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }) { Text(stringResource(R.string.apk_notes)) }
                    }
                    if (status.ready) TextButton(onClick = updates::remove) {
                        Text(stringResource(R.string.apk_remove))
                    }
                }
            }
        }
        status.issue?.let { issue ->
            Text(stringResource(issue) + status.http?.let { " (HTTP $it)" }.orEmpty(),
                color = MaterialTheme.colorScheme.error)
        }
        if (!dialog && !status.loading && !status.checking) TextButton(onClick = { updates.check() }) {
            Text(stringResource(R.string.apk_check))
        }
    }
}
