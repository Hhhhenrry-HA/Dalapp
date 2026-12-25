package com.henry.dalapp.feature.chat

import android.os.Process
import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.isDelegationEvent
import com.henry.dalapp.ui.components.DalappIconButton

/** One dismissal per conversation, independent of the record used for recovery. */
internal class ChatIssueDismissals(
    private val startedAt: Long = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()),
) {
    private val dismissed = mutableStateMapOf<Any, String>()

    fun visible(owner: Any, latest: AgentMessage, fresh: Boolean? = null): Boolean =
        (latest.requiresReview || (fresh ?: (latest.createdAt >= startedAt))) && dismissed[owner] != latest.id

    fun dismiss(owner: Any, latest: AgentMessage) { dismissed[owner] = latest.id }
}

internal fun AgentMessage.isChatIssue(): Boolean = when (role) {
    MessageRole.NOTICE -> (isError || requiresReview) && !isDelegationEvent
    MessageRole.CHECKPOINT -> compaction?.error != null
    else -> false
}

@Composable
internal fun ChatIssue(
    actions: MessageActions,
    latest: AgentMessage?,
    error: String? = null,
    onDismissError: () -> Unit = {},
    allowRepeat: Boolean = error == null,
    dismissals: ChatIssueDismissals,
    fresh: Boolean? = null,
) {
    val issue = latest?.takeIf { it.isChatIssue() && dismissals.visible(actions.owner, it, fresh) }
    if (issue == null && error == null) return
    val review = issue?.requiresReview == true
    val checkpoint = issue?.role == MessageRole.CHECKPOINT
    val detail = when {
        review -> issue?.content.orEmpty()
        error != null -> error
        checkpoint -> issue?.compaction?.error.orEmpty()
        else -> issue?.content.orEmpty()
    }
    val headline = stringResource(when {
        review -> R.string.message_issue_review
        error != null -> R.string.message_issue
        checkpoint -> R.string.context_row_failed
        else -> R.string.message_issue_reply
    })
    var expanded by remember(actions, issue?.id, error) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val toggle = { expanded = !expanded }
            Text(headline, Modifier.weight(1f).clickable(onClick = toggle).padding(vertical = 12.dp), maxLines = 2,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
            DalappIconButton(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                stringResource(R.string.message_issue_details), toggle)
            if (allowRepeat && !review && !checkpoint && actions.canRepeat && !actions.modal) {
                TextButton(onClick = { actions.repeat(resume = actions.canResume) }) {
                    Text(stringResource(if (actions.canResume) R.string.message_resume else R.string.message_repeat))
                }
            }
            DalappIconButton(Icons.Rounded.Close, stringResource(R.string.tool_close), {
                if (review || error == null) issue?.let { dismissals.dismiss(actions.owner, it) }
                else onDismissError()
            })
        }
        if (expanded) SelectionContainer { Text(detail, style = MaterialTheme.typography.bodySmall) }
    }
}
