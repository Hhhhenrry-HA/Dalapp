package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CallSplit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.storage.*
import com.henry.dalapp.ui.markdown.MarkdownText
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

/** Read only visible commissions. The card opens the worker, never its approval action. */
@Composable
internal fun DelegationCards(chat: LocalChat, source: Long, names: Map<String, String>, open: (WorkHead) -> Unit) {
    var panel by remember(chat, source) { mutableStateOf<JsonObject?>(null) }
    var error by remember(chat, source) { mutableStateOf<Int?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(chat, source, reload) {
        try {
            chat.resident.chat.delegations(chat.owner, source).collect { panel = it }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            error = failure.chatIssue()
        }
    }
    error?.let { issue ->
        TextButton({ error = null; reload++ }) { Text(stringResource(issue)) }
    }
    val shown = panel ?: return
    for (entry in shown.getValue("cards").jsonArray) {
        val card = entry.jsonObject
        key(card.number("id")) { DelegationCard(chat, card, names, open) }
    }
    val follow = shown["followup"] as? JsonObject
    follow?.get("answer")?.jsonPrimitive?.contentOrNull?.let { MarkdownText(it) }
}

@Composable
private fun DelegationCard(chat: LocalChat, card: JsonObject, names: Map<String, String>, open: (WorkHead) -> Unit) {
    val work = (card["work"] as? JsonObject)?.workHead()
    val name = names[card.string("target")] ?: stringResource(R.string.work_friend)
    val result = card.getValue("answer").jsonPrimitive.contentOrNull
    val color = MaterialTheme.colorScheme
    val tint = when {
        work == null -> color.onSurfaceVariant
        work.approval -> color.tertiary
        work.active || result != null -> color.primary
        else -> color.error
    }
    Surface(Modifier.fillMaxWidth().padding(top = 8.dp), shape = RoundedCornerShape(18.dp), color = color.surfaceContainerLow) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.CallSplit, contentDescription = null, modifier = Modifier.size(18.dp), tint = tint)
                Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                val label = work?.let { workStatus(it) } ?: stringResource(
                    when (card.string("status")) {
                        "Pending" -> R.string.work_approval
                        "Denied" -> R.string.work_refused
                        "Expired" -> R.string.work_expired
                        "Revoked" -> R.string.work_revoked
                        else -> R.string.assistant_delegate_unknown
                    }
                )
                Text(label, style = MaterialTheme.typography.labelMedium, color = tint)
            }
            Text(card.string("title"), style = MaterialTheme.typography.bodyMedium, color = color.onSurfaceVariant)
            if (result != null) {
                var full by rememberSaveable { mutableStateOf(false) }
                var overflow by remember(result) { mutableStateOf(false) }
                if (full) SelectionContainer { MarkdownText(result) }
                else Text(result, style = MaterialTheme.typography.bodyMedium, maxLines = 3,
                    overflow = TextOverflow.Ellipsis, onTextLayout = { overflow = it.hasVisualOverflow })
                if (overflow && !full) TextButton({ full = true }) { Text(stringResource(R.string.assistant_delegate_result)) }
            }
            if (work != null) {
                card["audience"]?.takeUnless { it is JsonNull }?.let {
                    ReleasedParts(chat.resident, TurnRef(work.owner, work.run, work.id), it)
                }
                if (work.approval) Text(stringResource(R.string.assistant_delegate_request, name), style = MaterialTheme.typography.bodyMedium)
                TextButton({ open(work) }) {
                    Text(stringResource(if (work.approval) R.string.assistant_delegate_review else R.string.work_open))
                }
            }
        }
    }
}
