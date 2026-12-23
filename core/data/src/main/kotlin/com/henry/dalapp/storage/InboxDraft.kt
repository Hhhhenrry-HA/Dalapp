package com.henry.dalapp.storage

import android.content.Context
import com.henry.dalapp.host.HostedId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/** Editor text as written, without attachment paths or send/transport state. */
data class InboxDraft(val text: String, val hasAttachments: Boolean, val hasMentions: Boolean = false) {
    internal fun nonEmpty() = takeIf { text.isNotBlank() || hasAttachments || hasMentions }
}

/** Observes committed editor data. Only known, paired VPS identities supplied by the caller are read. */
@OptIn(ExperimentalCoroutinesApi::class)
fun DalappRepository.observeInboxDrafts(
    context: Context,
    hostedIds: Flow<Set<HostedId>> = flowOf(emptySet()),
): Flow<Map<String, InboxDraft>> {
    val app = context.applicationContext
    val hosted = hostedIds.distinctUntilChanged().flatMapLatest { owners ->
        if (owners.isEmpty()) flowOf(emptyMap())
        else combine(owners.map { owner ->
            HostedDraftStore(app, owner).observeInboxDraft().map { owner.key to it }
        }) { drafts -> buildMap {
            for ((key, draft) in drafts) if (draft != null) put(key, draft)
        } }
    }
    return combine(observeLocalInboxDrafts(), groups.observeInboxDrafts(), hosted) { phone, group, host ->
        phone + group + host
    }.distinctUntilChanged()
}
