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

    fun visible(owner: Any, latest: AgentMessage, fresh: Boolean? = null, recoverable: Boolean = false): Boolean =
        (latest.requiresReview || recoverable || (fresh ?: (latest.createdAt >= startedAt))) && dismissed[owner] != latest.id

    fun dismiss(owner: Any, latest: AgentMessage) { dismissed[owner] = latest.id }
}

internal fun AgentMessage.isChatIssue(): Boolean = when (role) {
    MessageRole.NOTICE -> (isError || requiresReview) && !isDelegationEvent
    MessageRole.CHECKPOINT -> compaction?.error != null
    else -> false
}

internal data class VisibleChatIssue(val issue: AgentMessage? = null, val error: String? = null, val recoveryLabel: Int? = null)

internal fun ChatIssueDismissals.select(
    owner: Any,
    latest: AgentMessage?,
    error: String?,
    continuationIssueId: String?,
    fresh: Boolean?,
): VisibleChatIssue? {
    val recoverable = latest != null && latest.id == continuationIssueId && latest.role == MessageRole.NOTICE &&
        !latest.requiresReview
    val issue = latest?.takeIf { it.isChatIssue() && visible(owner, it, fresh, recoverable) }
    return when {
        issue?.requiresReview == true -> VisibleChatIssue(issue = issue)
        error != null -> VisibleChatIssue(error = error)
        issue == null -> null
        else -> VisibleChatIssue(issue = issue, recoveryLabel = issue.recovery?.actionLabel?.takeIf { recoverable })
    }
}

@Composable
internal fun ChatIssue(
    actions: MessageActions,
    latest: AgentMessage?,
    error: String? = null,
    onDismissError: () -> Unit = {},
    continuationIssueId: String? = null,
    dismissals: ChatIssueDismissals,
    fresh: Boolean? = null,
) {
    val visible = dismissals.select(actions.owner, latest, error, continuationIssueId, fresh) ?: return
    val issue = visible.issue
    val review = issue?.requiresReview == true
    val checkpoint = issue?.role == MessageRole.CHECKPOINT
    val detail = visible.error ?: if (checkpoint) issue?.compaction?.error.orEmpty() else issue?.content.orEmpty()
    val headline = stringResource(when {
        review -> R.string.message_issue_review
        visible.error != null -> R.string.message_issue
        checkpoint -> R.string.context_row_failed
        else -> R.string.message_issue_reply
    })
    var expanded by remember(actions, issue?.id, visible.error) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val toggle = { expanded = !expanded }
            Text(headline, Modifier.weight(1f).clickable(onClick = toggle).padding(vertical = 12.dp), maxLines = 2,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
            DalappIconButton(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                stringResource(R.string.message_issue_details), toggle)
            val recoveryLabel = visible.recoveryLabel
            if (recoveryLabel != null && actions.canResume && actions.canRepeat && !actions.modal) {
                TextButton(onClick = { actions.repeat(resume = true) }) { Text(stringResource(recoveryLabel)) }
            }
            DalappIconButton(Icons.Rounded.Close, stringResource(R.string.tool_close), {
                if (issue != null) dismissals.dismiss(actions.owner, issue) else onDismissError()
            })
        }
        if (expanded) SelectionContainer { Text(detail, style = MaterialTheme.typography.bodySmall) }
    }
}
