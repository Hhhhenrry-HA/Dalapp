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
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.contract.resident.WireTranslation
import com.henry.dalapp.contract.resident.WireTranslationOutcome
import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.storage.*
import com.henry.dalapp.ui.chat.*
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.markdown.CopyFeedback
import com.henry.dalapp.ui.markdown.MarkdownText

internal fun chatComposerHeight(available: Dp, hasApproval: Boolean): Dp = (available - if (hasApproval) 224.dp else 160.dp).coerceAtLeast(48.dp)

/** An identity rail for short turns; reports, tool timelines and media retain the full reading measure. */
@Composable
internal fun ConversationIdentity(
    own: Boolean,
    personKey: String?,
    personName: String,
    body: String,
    spaciousBody: Boolean,
    onProfile: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    if ((!own && personKey == null) || (body.isBlank() && !spaciousBody)) {
        content()
        return
    }
    val name = if (own) selfDisplayName() else personName
    val avatarKey = if (own) "self" else requireNotNull(personKey)
    val avatarAction = if (!own && onProfile != null) Modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onProfile) else Modifier
    val spacious = spaciousBody || body.length > 160 || body.count { it == '\n' } >= 3 || "```" in body
    if (spacious) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = if (own) Alignment.End else Alignment.Start) {
            Row(
                avatarAction.padding(bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ChatAvatar(avatarKey, name, Modifier.size(28.dp))
                Text(
                    name,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            content()
        }
    } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!own) ChatAvatar(avatarKey, name, avatarAction.size(32.dp))
        Box(Modifier.weight(1f)) { content() }
        if (own) ChatAvatar(avatarKey, name, Modifier.size(32.dp))
    }
}

@Composable
internal fun CopyMessageAction(text: String, onCopied: () -> Unit = {}) {
    val context = LocalContext.current
    CopyFeedback(text) { copied, copy ->
        DalappIconButton(
            if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
            stringResource(if (copied) R.string.message_copied else R.string.message_copy),
            onClick = {
                val copiedSuccessfully = try {
                    copy()
                    true
                } catch (_: RuntimeException) {
                    android.widget.Toast.makeText(context, R.string.message_copy_failed, android.widget.Toast.LENGTH_SHORT).show()
                    false
                }
                if (copiedSuccessfully) onCopied()
            },
        )
    }
}

@Composable
internal fun UserBubble(
    message: AgentMessage,
    actions: MessageActions,
    canDelete: Boolean,
    canTranslate: Boolean,
    isTranslating: Boolean,
    onTranslate: () -> Unit,
    chat: LocalChat? = null,
) {
    val forwarded = message.forwarded
    val canBranch = !forwarded && message.id == actions.questionId
    val editor = actions.editing?.takeIf { it.question.id == message.id }
    val toggle = { actions.toggle(message.id) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (!forwarded) Alignment.End else Alignment.Start,
    ) {
        val hasText = message.content.isNotBlank()
        if (message.attachments.isNotEmpty()) {
            val longClick = if (!hasText && (canBranch || canDelete)) toggle else null
            if (chat != null) {
                com.henry.dalapp.ui.screens.ConversationAttachments(
                    message.attachments, !forwarded, chat.resident, chat.owner, emptyMap(), longClick, chat::attachment
                )
            } else MessageAttachmentsView(message.attachments, !forwarded, onLongClick = longClick)
            if (hasText || editor != null) Spacer(Modifier.height(6.dp))
        }
        if (editor != null) {
            InlineQuestionEditor(actions, editor)
        } else {
            if (hasText) {
                if (!forwarded) UserMessageBubble(text = message.content, onClick = toggle)
                else Box(Modifier.clickable(onClick = toggle)) { MarkdownText(message.content) }
            }
            TranslationState(message, isTranslating)
            MessageActionBar(actions, message, message.content, canBranch, canDelete, canTranslate, onTranslate)
        }
    }
}

@Composable
internal fun AssistantMessageBody(
    message: AgentMessage,
    deliveredBody: String?,
    toolContent: @Composable () -> Unit,
    onToggleActions: () -> Unit,
    streaming: Boolean = message.isStreaming,
) {
    val hasDeliveredBody = deliveredBody != null
    val effectiveText = deliveredBody ?: message.content
    Column(modifier = Modifier.fillMaxWidth()) {
        // 思考折叠卡
        if (message.thoughts.isNotEmpty() && (!(message.toolCalls.isNotEmpty() && message.content.isBlank()) || hasDeliveredBody)) {
            ThoughtCard(
                text = message.thoughts.joinToString("\n\n") { it.text },
                streaming = streaming,
                key = message.id,
            )
            Spacer(Modifier.height(8.dp))
        }

        toolContent()

        if (hasDeliveredBody && message.content.isNotBlank()) {
            MarkdownText(markdown = message.content, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
        }
        // 轻点展开操作栏，长按交给正文的 SelectionContainer。
        if (effectiveText.isNotBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = !streaming, onClick = onToggleActions)
                    .padding(vertical = 2.dp),
            ) {
                MarkdownText(markdown = effectiveText)
            }
        }
    }
}

@Composable
internal fun AssistantBlock(
    message: AgentMessage,
    deliveredBody: String?,
    hasToolHistory: Boolean,
    toolContent: @Composable ((@Composable () -> Unit)?) -> Unit,
    actions: MessageActions,
    canBranch: Boolean,
    canDelete: Boolean,
    canTranslate: Boolean,
    isTranslating: Boolean,
    isSpeaking: Boolean,
    onSpeak: () -> Unit,
    onTranslate: () -> Unit,
) {
    val effectiveText = deliveredBody ?: message.content
    val insideHistory = hasToolHistory && (message.toolCalls.isNotEmpty() && message.content.isBlank()) && deliveredBody == null
    val actionBar: @Composable () -> Unit = {
        MessageActionBar(actions, message, effectiveText, canBranch, canDelete, canTranslate, onTranslate, insideHistory) {
            if (effectiveText.isNotBlank()) {
                DalappIconButton(
                    if (isSpeaking) Icons.Rounded.Stop else Icons.Rounded.VolumeUp,
                    stringResource(if (isSpeaking) R.string.chat_speech_stop else R.string.chat_media_read),
                    onSpeak
                )
            }
        }
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        AssistantMessageBody(message, deliveredBody, toolContent = {
            toolContent(if (insideHistory) actionBar else null)
        }, onToggleActions = {
            if (!message.isStreaming) actions.toggle(message.id)
        })
        TranslationState(message, isTranslating)
        if (!insideHistory) actionBar()
    }
}

@Composable
private fun TranslationState(message: AgentMessage, isTranslating: Boolean) {
    TranslationState(message.translation, isTranslating)
}

@Composable
internal fun TranslationState(translation: WireTranslation?, isTranslating: Boolean) {
    if (isTranslating || translation?.outcome == WireTranslationOutcome.Sent) {
        Row(modifier = Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 1.8.dp)
            Spacer(Modifier.width(6.dp))
            Text(
                stringResource(R.string.message_translating),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    } else if (translation != null && translation.text == null) {
        val reason = if (translation.outcome == WireTranslationOutcome.Unknown) R.string.translation_unknown else R.string.translation_failed
        SelectionContainer {
            Text(listOfNotNull(stringResource(reason), translation.status?.let { stringResource(R.string.translation_status, it) },
                translation.detail).joinToString("\n"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
    translation?.text?.takeIf { it.isNotBlank() }?.let {
        Spacer(Modifier.height(6.dp))
        TranslationCard(text = it)
    }
}

@Composable
private fun TranslationCard(text: String) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                text = stringResource(R.string.message_translation),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(2.dp))
            SelectionContainer {
                Text(text = text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
internal fun selfDisplayName(): String =
    com.henry.dalapp.ui.components.LocalChatAvatarCatalog.current.titles["self"]
        ?: stringResource(R.string.chat_self_name)
