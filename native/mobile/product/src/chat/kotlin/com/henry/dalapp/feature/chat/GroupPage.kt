package com.henry.dalapp.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.mobile.*
import com.henry.dalapp.storage.*
import com.henry.dalapp.ui.chat.*
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.markdown.CopyFeedback
import com.henry.dalapp.ui.markdown.MarkdownText
import com.henry.dalapp.ui.screens.Inbox
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

@Composable
internal fun GroupPage(
    resident: AndroidResident,
    room: Long?,
    inbox: Inbox,
    drafts: MutableMap<String, EditorDraft>,
    scope: CoroutineScope,
    back: () -> Unit,
    warn: (Int) -> Unit,
    speechSettings: () -> Unit,
    hit: Long?,
    created: (Long) -> Unit
) {
    val phone = stringResource(R.string.chat_friend_photo_phone)
    val names = remember(inbox.friends) { inbox.friends.associate { it.key to it.name } }
    val binding = remember(names, phone, resident) { GroupBinding(resident, phone, names) }
    var busy by remember { mutableStateOf(false) }
    val candidates = remember(inbox.friends, phone) {
        inbox.friends.map { GroupCandidate(GroupMember(it.key, it.name, phone), true, it.automatic) }
    }
    val local = rememberCoroutineScope()
    if (room == null) {
        GroupProfileDialog(candidates, null, back, { profile ->
            busy = true
            local.launch {
                try {
                    created(binding.save(null, profile).room)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    warn(e.chatIssue())
                } finally {
                    busy = false
                }
            }
        }, editable = !busy)
        return
    }
    val row = inbox.groups.firstOrNull { it.room == room }
    if (row == null) {
        if (hit == null) return
        LaunchedEffect(room) {
            warn(R.string.inbox_search_missing)
            back()
        }
        return
    }
    val draft = remember(row.key) { drafts.getOrPut(row.key) { EditorDraft(row.key, resident, scope) } }
    GroupChatScreen(
        binding,
        room,
        draft,
        candidates,
        back,
        speechSettings,
        hit,
        { stamp -> inbox.actions.viewed(row.key, stamp) }
    ) {
        com.henry.dalapp.ui.screens.GroupPreferences(row, inbox)
    }
}
