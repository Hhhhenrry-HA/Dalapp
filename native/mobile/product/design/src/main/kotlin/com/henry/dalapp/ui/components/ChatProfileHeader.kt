package com.henry.dalapp.ui.components

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key as compositionKey
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.designsystem.R

/** The caller owns writes and reports write failures. Null avatar removes the custom photo. */
@Composable
fun ChatProfileHeader(
    key: String,
    name: String,
    onAvatarChange: (Uri?) -> Unit,
    modifier: Modifier = Modifier,
    onNicknameChange: ((String) -> Unit)? = null,
    enabled: Boolean = true,
    /** Raw nickname, not the fallback display label; use empty when no nickname has been set. */
    nickname: String = name,
    nicknameError: @Composable (String) -> String? = { null },
): Unit = compositionKey(key) {
    val avatarChange by rememberUpdatedState(onAvatarChange)
    var avatarMenu by remember { mutableStateOf(false) }
    var nicknameEditor by rememberSaveable { mutableStateOf(false) }
    var nicknameDraft by rememberSaveable { mutableStateOf("") }
    val hasPhoto = key in LocalChatAvatarCatalog.current.photos
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) avatarChange(uri)
    }
    fun choosePhoto() = picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
        ChatAvatar(key, name, Modifier.size(64.dp))
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            TextButton(enabled = enabled, onClick = { if (hasPhoto) avatarMenu = true else choosePhoto() }) {
                Text(stringResource(if (hasPhoto) R.string.chat_profile_change_photo else R.string.chat_profile_choose_photo))
            }
            DropdownMenu(expanded = avatarMenu && enabled, onDismissRequest = { avatarMenu = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.chat_profile_choose_photo)) }, onClick = {
                    avatarMenu = false
                    choosePhoto()
                })
                DropdownMenuItem(text = { Text(stringResource(R.string.chat_profile_reset_photo)) }, onClick = {
                    avatarMenu = false
                    avatarChange(null)
                })
            }
            if (key == "self" && onNicknameChange != null) TextButton(enabled = enabled, onClick = {
                nicknameDraft = nickname
                nicknameEditor = true
            }) { Text(stringResource(R.string.chat_profile_edit_nickname)) }
        }
    }
    val problem = if (nicknameEditor) nicknameError(nicknameDraft) else null
    if (key == "self" && nicknameEditor && onNicknameChange != null) AlertDialog(
        onDismissRequest = { nicknameEditor = false },
        title = { Text(stringResource(R.string.chat_profile_edit_nickname)) },
        text = {
            OutlinedTextField(value = nicknameDraft, onValueChange = { nicknameDraft = it }, enabled = enabled,
                label = { Text(stringResource(R.string.chat_profile_nickname)) }, singleLine = true,
                isError = problem != null,
                supportingText = { Text(problem ?: stringResource(R.string.chat_profile_nickname_local)) })
        },
        confirmButton = {
            TextButton(enabled = enabled && problem == null, onClick = {
                nicknameEditor = false
                onNicknameChange(nicknameDraft.trim())
            }) { Text(stringResource(R.string.chat_profile_save)) }
        },
        dismissButton = {
            TextButton(onClick = { nicknameEditor = false }) { Text(stringResource(R.string.chat_profile_cancel)) }
        },
    )
}
