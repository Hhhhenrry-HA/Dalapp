package com.henry.dalapp.feature.environment

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import com.henry.dalapp.env.SshRemoteWorkspace
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.env.SshHostChanged
import com.henry.dalapp.storage.HostFleet
import kotlinx.coroutines.CancellationException

/** Probe without credentials. The caller must pin this exact key before login. */
@Composable
internal fun VerifySshHost(host: String, port: Int, dismiss: () -> Unit, confirm: (String) -> Unit) {
    var result by remember(host, port) { mutableStateOf<Result<String>?>(null) }
    LaunchedEffect(host, port) {
        result = try {
            Result.success(SshRemoteWorkspace.hostFingerprint(host, port))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
    }
    val key = result?.getOrNull()
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.workspace_ssh_verify_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("$host:$port")
                Text(stringResource(when {
                    result == null -> R.string.workspace_ssh_verify_wait
                    key == null -> R.string.workspace_ssh_verify_failed
                    else -> R.string.workspace_ssh_verify_note
                }))
                if (key != null) SelectionContainer { Text(key, fontFamily = FontFamily.Monospace) }
            }
        },
        confirmButton = {
            if (key != null) TextButton(onClick = { confirm(key) }) {
                Text(stringResource(R.string.workspace_ssh_verify_accept))
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.workspace_ssh_verify_cancel)) } },
    )
}

/** Wait for the saved identity to reach observers before navigating to a terminal or workspace. */
@Composable
internal fun VerifySavedHost(fleet: HostFleet, config: SshEnvironmentConfig, dismiss: () -> Unit) {
    var accepted by remember(config) { mutableStateOf<String?>(null) }
    var failure by remember(config) { mutableStateOf<Int?>(null) }
    val key = accepted
    val problem = failure
    if (key == null) {
        VerifySshHost(config.host, config.port, dismiss) { accepted = it }
    } else if (problem != null) {
        AlertDialog(onDismissRequest = dismiss, text = { Text(stringResource(problem)) },
            confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.host_close)) } })
    } else {
        LaunchedEffect(config, key) {
            try { fleet.verifyIdentity(config, key) }
            catch (e: CancellationException) { throw e }
            catch (_: SshHostChanged) { failure = R.string.host_fingerprint_changed }
            catch (_: Exception) { failure = R.string.workspace_ssh_verify_save_failed }
        }
    }
}
