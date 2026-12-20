package com.henry.dalapp.feature.environment

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.henry.dalapp.env.SshPrivateKey
import com.henry.dalapp.env.SshPrivateKey.Status
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Only a successfully parsed (and, if necessary, unlocked) replacement reaches the editor. */
@Composable
internal fun SshPrivateKeyField(
    currentKey: String,
    enabled: Boolean,
    onPending: (Boolean) -> Unit,
    onReady: (String, String) -> Unit,
) {
    val hasKey = currentKey.isNotBlank()
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(false) }
    var candidate by remember { mutableStateOf("") }
    var phrase by remember { mutableStateOf("") }
    var encrypted by remember { mutableStateOf(false) }
    var imported by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }

    fun reset() {
        manual = false
        candidate = ""
        phrase = ""
        encrypted = false
        error = null
        onPending(false)
    }

    fun inspect(password: String, read: () -> String?) {
        if (busy || !enabled) return
        busy = true
        error = null
        onPending(true)
        scope.launch {
            try {
                val (text, status) = withContext(Dispatchers.IO) {
                    val key = read()
                    key to (key?.let { SshPrivateKey.check(it, password) } ?: Status.TOO_LARGE)
                }
                when (status) {
                    Status.READY -> {
                        onReady(checkNotNull(text), password)
                        imported = true
                        reset()
                    }
                    Status.NEEDS_PASSPHRASE -> {
                        candidate = checkNotNull(text)
                        manual = false
                        encrypted = true
                        phrase = ""
                    }
                    Status.CANNOT_UNLOCK -> error = R.string.ssh_key_unlock_failed
                    Status.PUBLIC_KEY -> error = R.string.ssh_key_public
                    Status.INVALID -> error = R.string.ssh_key_invalid
                    Status.TOO_LARGE -> error = R.string.ssh_key_large
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = R.string.ssh_key_read_failed
            } finally {
                busy = false
                onPending(manual || encrypted)
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) inspect("") {
            val stream = resolver.openInputStream(uri) ?: throw java.io.IOException()
            stream.use(SshPrivateKey::read)
        }
    }
    val editable = enabled && !busy
    if (hasKey) Text(stringResource(if (imported) R.string.ssh_key_imported else R.string.ssh_key_saved),
        style = MaterialTheme.typography.bodyMedium)
    if (!manual && !encrypted) {
        Button(onClick = {
            try { picker.launch(arrayOf("*/*")) }
            catch (_: ActivityNotFoundException) { error = R.string.ssh_key_picker_missing }
        }, enabled = editable, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(if (hasKey) R.string.ssh_key_replace else R.string.ssh_key_import))
        }
        Text(stringResource(R.string.ssh_key_hint), style = MaterialTheme.typography.bodySmall)
        if (hasKey) TextButton(enabled = editable, onClick = {
            inspect("") { SshPrivateKey.normalize(currentKey) }
        }) { Text(stringResource(R.string.ssh_key_recheck)) }
        TextButton(enabled = editable, onClick = { manual = true; error = null; onPending(true) }) {
            Text(stringResource(R.string.ssh_key_paste))
        }
    } else {
        if (manual) OutlinedTextField(
            value = candidate, onValueChange = { candidate = it; error = null }, enabled = editable,
            visualTransformation = PasswordVisualTransformation(), minLines = 2, maxLines = 4,
            label = { Text(stringResource(R.string.devices_ssh_key_contents)) }, modifier = Modifier.fillMaxWidth(),
        ) else OutlinedTextField(
            value = phrase, onValueChange = { phrase = it; error = null }, enabled = editable,
            visualTransformation = PasswordVisualTransformation(), singleLine = true,
            label = { Text(stringResource(R.string.devices_ssh_passphrase)) }, modifier = Modifier.fillMaxWidth(),
        )
        Button(enabled = editable && candidate.isNotBlank() && (!encrypted || phrase.isNotEmpty()), onClick = {
            val text = candidate
            inspect(phrase) { SshPrivateKey.normalize(text) }
        }) { Text(stringResource(if (encrypted) R.string.ssh_key_unlock else R.string.ssh_key_apply)) }
        TextButton(enabled = editable, onClick = ::reset) { Text(stringResource(R.string.devices_cancel)) }
    }
    if (busy) Text(stringResource(R.string.ssh_key_checking))
    error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
}
