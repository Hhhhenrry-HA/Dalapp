package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.*
import com.henry.dalapp.speech.TtsProvider
import kotlinx.serialization.json.JsonObject

@Composable
internal fun ExpressionReview(preview: JsonObject?, roster: List<GroupMember>, speakerId: String?, target: String?, requester: String?,
    autoShow: Boolean, onOpen: () -> Unit, onApprove: () -> Unit, onDecline: () -> Unit,
) {
    val title = stringResource(if (roster.isEmpty()) R.string.expression_confirm else R.string.expression_confirm_group)
    val source = requester ?: target
    val value = remember(preview, roster, speakerId) {
        ExpressionApproval.review(preview, roster, speakerId)
    }
    val host = speakerId?.let { com.henry.dalapp.host.HostedId.parse(it) }
    val overLimit = value != null && host != null && com.henry.dalapp.host.crossHostGuests(host, value.subjects).size >
        com.henry.dalapp.host.MAX_CROSS_HOST_GUESTS
    var open by remember { mutableStateOf(autoShow) }
    ApprovalReviewButton(title, source) { onOpen(); open = true }
    if (!open) return
    AlertDialog(onDismissRequest = { open = false }, title = { Text(title) }, text = {
        SelectionContainer {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (source != null) Text(source, style = MaterialTheme.typography.titleSmall)
                if (value == null) Text(stringResource(if (speakerId == null) R.string.expression_stale else R.string.expression_group_stale),
                    color = MaterialTheme.colorScheme.error)
                else if (overLimit) Text(stringResource(R.string.expression_limit, com.henry.dalapp.host.MAX_CROSS_HOST_GUESTS),
                    color = MaterialTheme.colorScheme.error)
                else ExpressionDetails(value, roster)
            }
        }
    }, confirmButton = {
        Button(enabled = value != null && !overLimit, onClick = { open = false; onApprove() }) {
            Text(stringResource(if (value?.descriptionOnly == true) R.string.expression_text_use else R.string.expression_once))
        }
    }, dismissButton = {
        TextButton(onClick = { open = false; onDecline() }) { Text(stringResource(R.string.expression_decline)) }
    })
}

@Composable
private fun ExpressionDetails(value: ExpressionApproval, roster: List<GroupMember>) {
    Text(stringResource(R.string.expression_cost))
    val labels = mutableMapOf(SELF_SUBJECT to stringResource(R.string.expression_self))
    for (member in roster) labels[member.id] = member.approvalLabel(roster)
    value.image?.let { image ->
        Text(stringResource(R.string.expression_draw, image.labelZh) + "\n" + value.imageHost, style = MaterialTheme.typography.titleSmall)
        if (value.subjects.isNotEmpty()) {
            Text(stringResource(R.string.expression_people, value.subjects.joinToString("、") { labels.getValue(it) }))
            when {
                value.subjects.any { it != SELF_SUBJECT } -> Text(stringResource(R.string.expression_main_only))
                value.descriptionOnly -> Text(stringResource(R.string.expression_text_only))
                value.selfReferences > 0 -> Text(stringResource(R.string.expression_images_used, value.selfReferences))
                else -> Text(stringResource(R.string.expression_description))
            }
        }
        if (value.surcharge) Text(stringResource(R.string.expression_anlas, NOVEL_PORTRAIT_ANLAS), color = MaterialTheme.colorScheme.error)
    }
    value.speech?.let {
        val provider = if (it == TtsProvider.FISH_AUDIO) "Fish Audio" else "OpenAI"
        Text(stringResource(R.string.expression_speech, provider) + "\n" + value.speechHost, style = MaterialTheme.typography.titleSmall)
    }
    if (value.mentions.isNotEmpty()) Text(stringResource(R.string.expression_mentions,
        value.mentions.joinToString("、") { labels.getValue(it) }), color = MaterialTheme.colorScheme.primary)
    HorizontalDivider()
    for (part in value.parts) {
        val label = when (part.type) {
            ExpressionPart.VOICE -> R.string.expression_words
            ExpressionPart.IMAGE -> R.string.expression_scene
            else -> R.string.expression_text
        }
        Text(stringResource(label) + (part.speed?.let { " · $it×" } ?: ""),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Text(part.text)
        part.instructions?.let { Text(stringResource(R.string.expression_direction, it), style = MaterialTheme.typography.bodySmall) }
    }
}
