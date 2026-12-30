package com.henry.dalapp.feature.settings

import com.henry.dalapp.R

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.ui.components.DalappSpacing

internal enum class FavoriteAction(val label: Int) {
    ADD(R.string.fish_library_add), RENAME(R.string.fish_library_rename), REMOVE(R.string.fish_library_remove),
}

internal data class FavoriteEdit(val action: FavoriteAction, val id: String = "", val name: String = "")

@Composable
internal fun FavoriteDialog(
    edit: FavoriteEdit,
    favorites: Map<String, String>,
    saving: Boolean,
    failed: Boolean,
    onClose: () -> Unit,
    onSave: (Map<String, String>) -> Unit,
) {
    var id by remember(edit) { mutableStateOf(edit.id) }
    var name by remember(edit) { mutableStateOf(edit.name) }
    val adding = edit.action == FavoriteAction.ADD
    val removing = edit.action == FavoriteAction.REMOVE
    val duplicate = adding && id.trim() in favorites
    val unnamed = stringResource(R.string.fish_library_unnamed)
    AlertDialog(
        onDismissRequest = { if (!saving) onClose() },
        title = { Text(stringResource(edit.action.label)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                if (removing) Text(stringResource(R.string.fish_library_remove_confirm, edit.name)) else {
                    if (adding) {
                        OutlinedTextField(value = id, onValueChange = { id = it }, singleLine = true, enabled = !saving,
                            label = { Text(stringResource(R.string.speech_settings_voice)) }, isError = duplicate)
                        if (duplicate) Text(stringResource(R.string.fish_library_duplicate), color = MaterialTheme.colorScheme.error)
                    }
                    OutlinedTextField(value = name, onValueChange = { name = it }, enabled = !saving, singleLine = true,
                        label = { Text(stringResource(if (adding) R.string.fish_library_optional_name else R.string.fish_library_name)) })
                }
                if (failed) Text(stringResource(R.string.fish_library_error), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = !saving && !duplicate && id.isNotBlank() && (adding || name.isNotBlank()), onClick = {
                onSave(if (removing) favorites - edit.id else favorites + (id.trim() to name.trim().ifBlank { unnamed }))
            }) { Text(stringResource(if (removing) R.string.fish_library_remove else android.R.string.ok)) }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onClose) { Text(stringResource(android.R.string.cancel)) } },
    )
}
