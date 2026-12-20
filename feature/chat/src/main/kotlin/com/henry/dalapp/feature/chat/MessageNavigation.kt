package com.henry.dalapp.feature.chat

import androidx.compose.foundation.lazy.LazyListState
import com.henry.dalapp.ui.components.JumpToLatest
import com.henry.dalapp.ui.components.jumpToTranscriptEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import com.henry.dalapp.storage.ReadingMark
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive

class ChatReadingPositions(private val persist: (ReadingMark) -> Unit = {}) {
    internal var openLatest by mutableStateOf<String?>(null)
    // Only the last seen answer survives a page visit, never a paused scroll mode.
    private val seen = mutableMapOf<String, ReplyMarker>()

    internal fun restore(marks: List<ReadingMark>) {
        for (mark in marks) mark.seenId?.let { seen[mark.owner] = ReplyMarker(it, mark.seenLength) }
    }

    internal operator fun get(conversationId: String?) = conversationId?.let(seen::get)

    internal fun markSeen(owner: String?, reply: ReplyMarker, index: Int) {
        if (owner == null || seen[owner] == reply) return
        seen[owner] = reply
        persist(ReadingMark(owner, reply.id, index, 0, true, reply.id, reply.contentLength))
    }

    fun forget(conversationId: String) {
        seen.remove(conversationId)
    }
}

internal data class ReplyMarker(val id: String, val contentLength: Int)

// Only a search or a user scroll toward older rows can detach the reader.
internal class TranscriptFollow {
    var active by mutableStateOf(true)
        private set

    fun latest() { active = true }
    fun search() { active = false }

    fun scrolled(userInput: Boolean, consumedY: Float, atEnd: Boolean) {
        if (userInput && consumedY > 0f) active = false
        else if (consumedY < 0f && atEnd) latest() // Includes the final step of a fling.
    }

    fun target(measuredCount: Int, canScrollForward: Boolean, moving: Boolean): Int? =
        if (active && !moving && canScrollForward && measuredCount > 0) measuredCount - 1 else null
}

internal class LocalMessageNavigation(val listState: LazyListState, seen: ReplyMarker?) {
    val follow = TranscriptFollow()
    var highlightedMessageId by mutableStateOf<String?>(null)
    var seenReply by mutableStateOf(seen)
    var unread by mutableStateOf(false)

    val gestureModifier = Modifier.nestedScroll(object : NestedScrollConnection {
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (listState.isScrollInProgress) {
                follow.scrolled(source == NestedScrollSource.UserInput, consumed.y, !listState.canScrollForward)
            }
            return Offset.Zero
        }
    })
}

// A draft may temporarily overlap the matching committed row. Only its id matters here,
// not the text that continues to change while the model is streaming.
@Composable
internal fun rememberDraftCommitted(history: List<AgentMessage>, id: String?): Boolean =
    remember(history, id) { id != null && history.any { it.id == id } }

@Composable
internal fun rememberTranscript(history: List<AgentMessage>, draft: AgentMessage?): ToolTimeline {
    val committed = remember(history) { ToolTimeline(history) }
    return remember(committed, draft) { if (draft == null) committed else committed.withDraft(draft) }
}

// A committed assistant row can still be a progress update before a tool or an approval.
// Inspect only the tail: never look past a new question or a stop/error notice to an older answer.
internal fun ToolTimeline.completedReply(turnFinished: Boolean): ReplyMarker? {
    if (!turnFinished) return null
    val last = rows.lastOrNull() ?: return null
    if (last.role != MessageRole.ASSISTANT || last.isStreaming || last.isError) return null
    val body = deliveredBody(last) ?: last.content.takeIf { last.toolCalls.isEmpty() } ?: return null
    if (body.isBlank() && last.attachments.isEmpty()) return null
    return ReplyMarker(last.id, body.length)
}

/** Use stable message IDs as LazyColumn item keys, and apply [LocalMessageNavigation.gestureModifier] to the list. */
@Composable
internal fun rememberMessageNavigation(
    conversationId: String?,
    timeline: ToolTimeline,
    positions: ChatReadingPositions,
    turnFinished: Boolean,
    searchMessageId: String?,
    onSearchLanded: () -> Unit,
): LocalMessageNavigation = key(positions, conversationId) {
    val messages = timeline.rows
    val navigation = remember {
        val first = if (searchMessageId == null) messages.lastIndex.coerceAtLeast(0) else 0
        LocalMessageNavigation(LazyListState(first), positions[conversationId])
    }
    val list = navigation.listState
    val currentMessages by rememberUpdatedState(messages)
    val currentTimeline by rememberUpdatedState(timeline)
    val reply by rememberUpdatedState(remember(timeline, turnFinished) { timeline.completedReply(turnFinished) })
    val currentSearch by rememberUpdatedState(searchMessageId)
    val searchLanded by rememberUpdatedState(onSearchLanded)
    val explicitOpen = conversationId != null && positions.openLatest == conversationId
    LaunchedEffect(navigation, explicitOpen, searchMessageId) {
        if (explicitOpen && positions.openLatest == conversationId) {
            navigation.follow.latest()
            navigation.highlightedMessageId = null
            positions.openLatest = null
            return@LaunchedEffect
        }
        val target = searchMessageId ?: return@LaunchedEffect
        navigation.follow.search()
        val index = snapshotFlow {
            val anchor = currentTimeline.anchor(target)
            if (!list.isScrollInProgress) currentMessages.indexOfFirst { it.id == anchor } else -1
        }.first { it >= 0 }
        // A manual drag can interrupt the jump; consume the request without pinning future sends.
        coroutineScope {
            launch {
                list.scrollToItem(index)
                navigation.highlightedMessageId = currentTimeline.anchor(target)
            }.join()
        }
        searchLanded()
    }
    val highlighted = navigation.highlightedMessageId
    LaunchedEffect(navigation, highlighted) {
        if (highlighted != null) {
            delay(1800)
            navigation.highlightedMessageId = null
        }
    }

    LaunchedEffect(navigation) {
        fun target(): Int? {
            val layout = list.layoutInfo
            if (currentSearch != null || layout.visibleItemsInfo.isEmpty()) return null
            return navigation.follow.target(layout.totalItemsCount, list.canScrollForward, list.isScrollInProgress)
        }
        // The measured tail is authoritative even while a tool draft merges into a previous row.
        // Re-arm from current state after each attempt, not just on a different layout emission.
        while (isActive) {
            snapshotFlow { target() }.first { it != null }
            coroutineScope {
                // A user drag can cancel a scroll without cancelling the long-lived observer.
                launch { target()?.let { list.jumpToTranscriptEnd(it) } }.join()
            }
            if (target() != null) withFrameNanos { }
        }
    }

    LaunchedEffect(navigation) {
        snapshotFlow {
            val messagesNow = currentMessages
            val viewport = list.layoutInfo
            val matchingLayout = messagesNow.isNotEmpty() && viewport.totalItemsCount == messagesNow.size &&
                viewport.visibleItemsInfo.lastOrNull()?.let { messagesNow.getOrNull(it.index)?.id == it.key } == true
            if (matchingLayout) {
                Viewport(!list.canScrollForward,
                    list.isScrollInProgress || currentSearch != null, reply, messagesNow.lastIndex)
            } else null
        }.collect { viewport ->
            if (viewport != null && viewport.atEnd && !viewport.moving) {
                navigation.follow.latest()
                // Retain the last seen answer during a retry, cancellation or reconnect.
                viewport.reply?.let {
                    navigation.seenReply = it
                    positions.markSeen(conversationId, it, viewport.lastIndex)
                }
            }
            navigation.unread = viewport != null && !viewport.atEnd && viewport.reply != null &&
                viewport.reply != navigation.seenReply
        }
    }

    navigation
}

private data class Viewport(val atEnd: Boolean, val moving: Boolean, val reply: ReplyMarker?, val lastIndex: Int)

@Composable
internal fun MessageNavigation(navigation: LocalMessageNavigation, modifier: Modifier = Modifier) {
    JumpToLatest(
        list = navigation.listState,
        modifier = modifier,
        unread = navigation.unread,
        readingHistory = !navigation.follow.active,
        onBottom = navigation.follow::latest,
    )
}
