package com.henry.dalapp.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.henry.dalapp.host.HostHistoryHit
import com.henry.dalapp.storage.MessageSearchHit
import com.henry.dalapp.ui.components.DalappIconButton

@Composable
internal fun ChatMessageActions(expanded: Boolean, onDelete: (() -> Unit)? = null, content: @Composable () -> Unit) {
    val requester = remember { BringIntoViewRequester() }
    AnimatedVisibility(expanded, enter = fadeIn(tween(120)), exit = fadeOut(tween(90))) {
        FlowRow(Modifier.bringIntoViewRequester(requester)) {
            content()
            if (onDelete != null) DalappIconButton(Icons.Rounded.DeleteOutline, "删除消息", onDelete)
        }
        if (expanded) LaunchedEffect(requester) { requester.bringIntoView() }
    }
}

/** Single-assistant search shares the phone search layout and highlighting. */
@Composable
internal fun HostedHistorySearchScreen(
    assistantId: String,
    title: String,
    onSearch: suspend (String) -> List<HostHistoryHit>,
    onOpenHit: (HostHistoryHit) -> Unit,
    onBack: () -> Unit,
) {
    var originals by remember(assistantId) {
        mutableStateOf(emptyMap<String, HostHistoryHit>())
    }
    MessageSearchScreen(emptyList(), onSearch = { query ->
        val hits = onSearch(query)
        originals = hits.associateBy { it.messageId }
        hits.map { hit -> MessageSearchHit(hit.messageId, assistantId, title,
            hit.sequence.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), hit.role.name, hit.excerpt, hit.createdAt, false) }
    }, onOpenConversation = {}, onOpenHit = { hit -> originals[hit.messageId]?.let(onOpenHit) },
        onBack = onBack, onlyMessages = true)
}
