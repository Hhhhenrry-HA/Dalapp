package com.henry.dalapp.integration

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.feature.chat.QUICK_REPLY_TEXT_LIMIT
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.util.UUID

internal fun quickPanelSendsDirectly(canSend: Boolean, text: String): Boolean =
    canSend && text.length <= QUICK_REPLY_TEXT_LIMIT

private data class QuickQuestion(val targetId: String, val id: String)

@Composable
internal fun QuickAssistantPanel(
    targets: List<SystemTarget>?,
    loadFailed: Boolean,
    canUse: () -> Boolean,
    canSendQuick: (SystemTarget) -> Boolean,
    send: suspend (target: String, text: String, id: String) -> Boolean,
    observeMessages: (String) -> Flow<List<AgentMessage>>,
    openConversation: (String?, String?) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    var targetId by remember { mutableStateOf<String?>(null) }
    val target = targets?.firstOrNull { it.id == targetId }
    var menu by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var handoffOnly by remember { mutableStateOf(false) }
    var uncertain by remember { mutableStateOf(false) }
    var question by remember { mutableStateOf<QuickQuestion?>(null) }
    var reply by remember { mutableStateOf<QuickAssistantReply>(QuickAssistantReply.Waiting) }
    var replyReadFailed by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(question) {
        val sent = question ?: return@LaunchedEffect
        if (!canUse()) return@LaunchedEffect
        try {
            observeMessages(sent.targetId).collect { history ->
                if (canUse()) reply = quickAssistantReply(history, sent.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            replyReadFailed = true
        }
    }

    fun continueInApp(text: String?) {
        if (!canUse()) return
        try {
            openConversation(question?.targetId ?: target?.id, text)
        } catch (_: Exception) {
            feedback = R.string.quick_assistant_open_failed
        }
    }

    val closeLabel = stringResource(R.string.quick_assistant_close)
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.35f))
            .clickable(onClickLabel = closeLabel, onClick = onClose))
        Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 12.dp, vertical = 8.dp),
            contentAlignment = Alignment.BottomCenter) {
            Surface(Modifier.widthIn(max = 560.dp).fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surface, tonalElevation = 6.dp) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.quick_assistant_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        IconButton(onClick = onClose) { Icon(Icons.Default.Close, closeLabel) }
                    }
                    val sent = question
                    val otherwiseDirect = target != null && !handoffOnly && canSendQuick(target)
                    val direct = quickPanelSendsDirectly(otherwiseDirect, draft)
                    if (sent == null) {
                        when {
                            loadFailed -> Text(stringResource(R.string.quick_assistant_load_failed), color = MaterialTheme.colorScheme.error)
                            targets == null -> CircularProgressIndicator()
                            targets.isEmpty() -> Text(stringResource(R.string.quick_assistant_no_targets))
                            else -> {
                                Box {
                                    OutlinedButton(onClick = { if (canUse()) menu = true }, enabled = !sending && !uncertain) {
                                        Text(target?.let { stringResource(R.string.quick_assistant_target, it.name, it.device) }
                                            ?: stringResource(R.string.quick_assistant_choose), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                        targets.forEach { choice ->
                                            DropdownMenuItem(text = { Text(stringResource(R.string.quick_assistant_target, choice.name, choice.device)) },
                                                onClick = {
                                                    if (canUse()) {
                                                        targetId = choice.id
                                                        menu = false
                                                        handoffOnly = false
                                                        feedback = null
                                                    }
                                                })
                                        }
                                    }
                                }
                                OutlinedTextField(value = draft, onValueChange = {
                                    if (canUse()) {
                                        if (it.length > SYSTEM_DRAFT_TEXT_LIMIT) feedback = R.string.quick_assistant_draft_too_long
                                        else {
                                            if (feedback == R.string.quick_assistant_draft_too_long) feedback = null
                                            draft = it
                                        }
                                    }
                                }, enabled = !sending && !uncertain, label = { Text(stringResource(R.string.quick_assistant_question)) },
                                    maxLines = 4, modifier = Modifier.fillMaxWidth())
                                if (target != null && !uncertain) {
                                    Button(enabled = !sending && draft.isNotBlank(), onClick = {
                                        if (!canUse() || sending || draft.isBlank()) return@Button
                                        val text = draft
                                        if (!direct) {
                                            continueInApp(text)
                                        } else {
                                            val pending = QuickQuestion(target.id, UUID.randomUUID().toString())
                                            sending = true
                                            feedback = null
                                            focus.clearFocus()
                                            keyboard?.hide()
                                            scope.launch {
                                                try {
                                                    if (!canUse()) return@launch
                                                    if (send(pending.targetId, text, pending.id)) {
                                                        if (canUse()) {
                                                            draft = ""
                                                            question = pending
                                                        }
                                                    } else {
                                                        handoffOnly = true
                                                        feedback = R.string.quick_assistant_not_sent
                                                    }
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (_: Exception) {
                                                    uncertain = true
                                                    feedback = R.string.quick_assistant_send_uncertain
                                                } finally {
                                                    sending = false
                                                }
                                            }
                                        }
                                    }) {
                                        Text(stringResource(when {
                                            sending -> R.string.quick_assistant_sending
                                            direct -> R.string.quick_assistant_send
                                            else -> R.string.quick_assistant_handoff
                                        }))
                                    }
                                }
                            }
                        }
                    } else {
                        val text = (reply as? QuickAssistantReply.Text)?.value
                        when {
                            text != null -> {
                                Text(text, Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                                    style = MaterialTheme.typography.bodyMedium)
                                TextButton(onClick = {
                                    if (!canUse()) return@TextButton
                                    feedback = try {
                                        val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
                                        val clip = ClipData.newPlainText(context.getString(R.string.quick_assistant_title), text)
                                        // Use the documented compat key (also read by Android 13+ clipboard previews).
                                        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                                        clipboard.setPrimaryClip(clip)
                                        R.string.quick_assistant_copied
                                    } catch (_: Exception) {
                                        R.string.quick_assistant_copy_failed
                                    }
                                }) { Text(stringResource(R.string.quick_assistant_copy)) }
                            }
                            replyReadFailed -> Text(stringResource(R.string.quick_assistant_reply_failed))
                            reply == QuickAssistantReply.Unavailable -> Text(stringResource(R.string.quick_assistant_reply_unavailable))
                            else -> Text(stringResource(R.string.quick_assistant_waiting))
                        }
                        if (text != null || replyReadFailed || reply == QuickAssistantReply.Unavailable) {
                            TextButton(onClick = {
                                if (canUse()) {
                                    question = null
                                    reply = QuickAssistantReply.Waiting
                                    replyReadFailed = false
                                    feedback = null
                                }
                            }) { Text(stringResource(R.string.quick_assistant_new_question)) }
                        }
                    }
                    feedback?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
                    val handoff = sent == null && !uncertain && draft.isNotBlank()
                    if (!handoff || target == null || direct || loadFailed) {
                        TextButton(enabled = !sending, onClick = { continueInApp(draft.takeIf { handoff }) }) {
                            Text(stringResource(if (handoff) R.string.quick_assistant_handoff else R.string.quick_assistant_continue))
                        }
                    }
                }
            }
        }
    }
}
