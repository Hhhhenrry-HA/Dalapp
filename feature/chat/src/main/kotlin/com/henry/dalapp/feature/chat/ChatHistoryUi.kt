package com.henry.dalapp.feature.chat

import androidx.compose.runtime.*
import com.henry.dalapp.host.HostHistoryHit
import com.henry.dalapp.storage.MessageSearchHit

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
