package com.henry.dalapp.integration

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.R

// The result belongs to this launch, never to the singleTask chat activity.
class SelectedTextActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action != Intent.ACTION_PROCESS_TEXT) return finish()
        val original = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
        if (original.isNullOrBlank() || original.length > LIMIT) {
            Toast.makeText(this, R.string.selection_unavailable, Toast.LENGTH_LONG).show()
            return finish()
        }
        val editable = !intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        setContent {
            MaterialTheme {
                var value by rememberSaveable { mutableStateOf<String>(original) }
                AlertDialog(
                    onDismissRequest = { finish() },
                    title = { Text(stringResource(R.string.integration_selection_title)) },
                    text = {
                        OutlinedTextField(value, { if (it.length <= LIMIT) value = it },
                            label = { Text(stringResource(R.string.integration_selection_label)) }, minLines = 3)
                    },
                    confirmButton = {
                        TextButton(enabled = value.isNotBlank(), onClick = {
                            showInApp(PhoneEntry(text = value))
                            finish()
                        }) { Text(stringResource(R.string.integration_selection_handoff)) }
                    },
                    dismissButton = {
                        if (editable) TextButton(onClick = {
                            setResult(RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, value))
                            finish()
                        }) { Text(stringResource(R.string.integration_selection_replace)) }
                        else TextButton(onClick = { finish() }) { Text(stringResource(R.string.integration_screen_cancel)) }
                    }
                )
            }
        }
    }

    private companion object { const val LIMIT = 100_000 }
}
