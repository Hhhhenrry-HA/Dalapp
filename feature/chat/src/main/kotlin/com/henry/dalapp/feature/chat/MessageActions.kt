package com.henry.dalapp.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReplyRecovery
import com.henry.dalapp.agent.hasRepeatRisk
import com.henry.dalapp.ui.components.DalappIconButton

/** The editor lives outside the lazy list. Scrolling a bubble offscreen must not erase its draft. */
internal class QuestionEdit(val question: AgentMessage, val tail: String) {
    var value by mutableStateOf(TextFieldValue(question.content, TextRange(question.content.length)))
    val changed get() = value.text != question.content
    val valid get() = value.text.isNotBlank() || question.attachments.isNotEmpty()
}

@Stable
internal class MessageActions(val owner: Any) {
    var expandedId by mutableStateOf<String?>(null)
        private set
    var editing by mutableStateOf<QuestionEdit?>(null)
        private set
    var deleting by mutableStateOf<AgentMessage?>(null)
        private set
    private var confirmation by mutableStateOf<Pair<String, String>?>(null)
    val confirmRepeat get() = confirmation != null
    val confirmationCurrent get() = confirmation == (questionId to expectedTail)
    var discard by mutableStateOf(false)
        private set
    val modal get() = editing != null || deleting != null || confirmRepeat

    var questionId by mutableStateOf<String?>(null)
    var expectedTail by mutableStateOf("")
    var canChange by mutableStateOf(false)
    var recovery by mutableStateOf<ReplyRecovery?>(null)
    val canResume get() = recovery != null
    var hasToolActivity by mutableStateOf(false)
    lateinit var onRepeat: (String, String, String?, Boolean, () -> Unit) -> Unit
    lateinit var onDelete: (String) -> Unit
    lateinit var leaveFocus: () -> Unit
    val canRepeat get() = canChange && questionId != null
    val canSubmitEdit get() = canRepeat && editing?.question?.id == questionId && editing?.tail == expectedTail && editing?.valid == true

    fun toggle(id: String) {
        if (modal) return
        leaveFocus()
        expandedId = id.takeUnless { it == expandedId }
    }

    fun close() {
        expandedId = null
        editing = null
        dismissDialog()
    }

    fun edit(question: AgentMessage) {
        if (canRepeat && question.id == questionId && question.delegationSource == null) {
            editing = QuestionEdit(question, expectedTail)
        }
    }

    fun cancelEdit() {
        if (editing?.changed == true) discard = true else finishEdit()
    }

    fun finishEdit() {
        editing = null
        discard = false
        leaveFocus()
    }

    fun delete(message: AgentMessage) { deleting = message }

    fun dismissDialog() {
        deleting = null
        confirmation = null
        discard = false
    }

    fun repeat(resume: Boolean = false, confirmed: Boolean = false) {
        val id = questionId ?: return
        val editor = editing
        if (!canRepeat || (editor != null && !canSubmitEdit) || (resume && (!canResume || editor != null))) return
        val target = id to expectedTail
        if (confirmed && confirmation != target) return
        if (!resume && hasToolActivity && !confirmed) {
            confirmation = target
            return
        }
        confirmation = null
        val selected = expandedId
        val text = editor?.takeIf { it.changed }?.value?.text
        onRepeat(id, expectedTail, text, resume) {
            // A late acknowledgement must not close another bubble opened in the meantime.
            if (expandedId == selected && editing === editor) {
                if (editor != null) leaveFocus()
                close()
            }
        }
    }
}

internal val ReplyRecovery.actionLabel: Int
    get() = if (receipts == 0) R.string.message_retry_step else R.string.message_resume

internal fun List<AgentMessage>.hasRepeatRisk(questionId: String?): Boolean =
    questionId != null && asSequence().dropWhile { it.id != questionId }.drop(1).any { it.hasRepeatRisk() }

@Composable
internal fun rememberMessageActions(
    owner: Any,
    messages: List<AgentMessage>,
    questionId: String?,
    canChange: Boolean,
    recovery: ReplyRecovery?,
    expectedTail: String,
    onRepeat: (String, String, String?, Boolean, () -> Unit) -> Unit,
    onDelete: (String) -> Unit,
    hasToolActivity: Boolean? = null,
): MessageActions {
    val actions = remember(owner) { MessageActions(owner) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val tools = hasToolActivity ?: remember(messages, questionId) { messages.hasRepeatRisk(questionId) }
    SideEffect {
        actions.leaveFocus = { focus.clearFocus(force = true); keyboard?.hide() }
        actions.questionId = questionId
        actions.expectedTail = expectedTail
        actions.canChange = canChange
        actions.recovery = recovery
        actions.onRepeat = onRepeat
        actions.onDelete = onDelete
        actions.hasToolActivity = tools
    }
    LaunchedEffect(messages, questionId, expectedTail) {
        if (actions.editing?.question?.id?.let { it != questionId } == true ||
            actions.expandedId?.let { id -> messages.none { it.id == id } } == true) actions.close()
        else if (actions.confirmRepeat && !actions.confirmationCurrent) actions.dismissDialog()
    }
    return actions
}

@Composable
internal fun MessageChangeDialogs(actions: MessageActions, deliveredBody: (AgentMessage) -> String?) {
    BackHandler(enabled = actions.editing != null || actions.expandedId != null) {
        if (actions.editing != null) actions.cancelEdit() else actions.close()
    }
    if (actions.discard) AlertDialog(
        onDismissRequest = actions::dismissDialog,
        title = { Text(stringResource(R.string.message_discard)) },
        dismissButton = { TextButton(onClick = actions::dismissDialog) { Text(stringResource(R.string.message_discard_cancel)) } },
        confirmButton = { TextButton(onClick = actions::finishEdit) { Text(stringResource(R.string.message_discard_confirm)) } },
    )
    if (actions.confirmRepeat) AlertDialog(
        onDismissRequest = actions::dismissDialog,
        text = { Text(stringResource(R.string.message_repeat_risk)) },
        dismissButton = { TextButton(onClick = actions::dismissDialog) { Text(stringResource(R.string.assistant_dialog_cancel)) } },
        confirmButton = {
            Button(onClick = { actions.repeat(confirmed = true) }, enabled = actions.canRepeat) {
                Text(stringResource(if (actions.editing?.changed == true) R.string.composer_send else R.string.message_repeat))
            }
        },
    )
    actions.deleting?.let { target ->
        AlertDialog(
            onDismissRequest = actions::dismissDialog,
            title = { Text(stringResource(R.string.message_delete_confirm)) },
            text = {
                Column {
                    val preview = deliveredBody(target) ?: target.content
                    Text(preview.ifBlank { target.attachments.joinToString("、") { it.name } }, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    if (target.toolCalls.isNotEmpty()) Text(stringResource(R.string.message_delete_tools))
                }
            },
            confirmButton = { TextButton(onClick = { actions.close(); actions.onDelete(target.id) }) {
                Text(stringResource(R.string.message_delete), color = MaterialTheme.colorScheme.error)
            } },
            dismissButton = { TextButton(onClick = actions::dismissDialog) { Text(stringResource(R.string.assistant_dialog_cancel)) } },
        )
    }
}

@Composable
internal fun InlineQuestionEditor(actions: MessageActions, editor: QuestionEdit) {
    val focus = remember(editor) { FocusRequester() }
    val requester = remember(editor) { BringIntoViewRequester() }
    Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().bringIntoViewRequester(requester), horizontalAlignment = Alignment.End) {
        OutlinedTextField(
            value = editor.value, onValueChange = { editor.value = it }, readOnly = !actions.canChange,
            modifier = Modifier.fillMaxWidth().focusRequester(focus), maxLines = 6,
            label = { Text(stringResource(R.string.message_edit)) },
        )
        FlowRow(Modifier.padding(top = 4.dp)) {
            TextButton(onClick = actions::cancelEdit) { Text(stringResource(R.string.assistant_dialog_cancel)) }
            Button(onClick = { actions.repeat() }, enabled = actions.canSubmitEdit) {
                Text(stringResource(if (editor.changed) R.string.composer_send else R.string.message_repeat))
            }
        }
    }
    LaunchedEffect(editor) {
        focus.requestFocus()
        requester.bringIntoView()
    }
}

@Composable
internal fun MessageActionBar(
    actions: MessageActions,
    message: AgentMessage,
    text: String,
    canBranch: Boolean,
    canDelete: Boolean,
    canTranslate: Boolean,
    onTranslate: () -> Unit,
    insideHistory: Boolean = false,
    extra: @Composable () -> Unit = {},
) {
    if (actions.editing != null || message.isStreaming) return
    if (!insideHistory) {
        if (text.isBlank() && (canDelete || canBranch && actions.canRepeat)) {
            DalappIconButton(Icons.Rounded.MoreHoriz, stringResource(R.string.chat_message_actions), { actions.toggle(message.id) })
        }
        if (actions.expandedId != message.id) return
    }
    FlowRow {
        if (text.isNotBlank()) CopyMessageAction(text, actions::close)
        if (canBranch && actions.canRepeat) {
            if (message.role == MessageRole.USER) {
                DalappIconButton(Icons.Rounded.Edit, stringResource(R.string.message_edit), { actions.edit(message) })
            }
            DalappIconButton(Icons.Rounded.Refresh, stringResource(R.string.message_repeat), { actions.repeat() })
            actions.recovery?.let { recovery ->
                TextButton(onClick = { actions.repeat(resume = true) }) { Text(stringResource(recovery.actionLabel)) }
            }
        }
        if (canTranslate && text.isNotBlank()) {
            DalappIconButton(Icons.Rounded.Translate, stringResource(R.string.message_translate), onTranslate)
        }
        extra()
        if (canDelete) DalappIconButton(Icons.Rounded.DeleteOutline, stringResource(R.string.message_delete), { actions.delete(message) })
    }
}
