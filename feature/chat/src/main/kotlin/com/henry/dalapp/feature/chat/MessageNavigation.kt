package com.henry.dalapp.feature.chat

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import com.henry.dalapp.ui.components.JumpToLatest
import com.henry.dalapp.ui.components.jumpToTranscriptEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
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

class ChatReadingPositions(private val persist: (ReadingMark) -> Unit = {}) {
    internal var openLatest by mutableStateOf<String?>(null)
    private val positions = mutableMapOf<String, ReadingPosition>()

    internal fun restore(marks: List<ReadingMark>) {
        for (mark in marks) positions[mark.owner] = ReadingPosition(mark.messageId, mark.itemIndex, mark.offset,
            mark.atEnd, mark.seenId?.let { ReplyMarker(it, mark.seenLength) })
    }

    internal operator fun get(conversationId: String?) = conversationId?.let(positions::get)

    internal fun save(conversationId: String?, position: ReadingPosition) {
        if (conversationId == null || positions[conversationId] == position) return
        positions[conversationId] = position
        persist(ReadingMark(conversationId, position.messageId, position.index, position.offset,
            position.atEnd, position.seenReply?.id, position.seenReply?.contentLength ?: 0))
    }

    fun forget(conversationId: String) {
        positions.remove(conversationId)
    }
}

internal data class ReadingPosition(
    val messageId: String,
    val index: Int,
    val offset: Int,
    val atEnd: Boolean,
    val seenReply: ReplyMarker?,
)

internal data class ReplyMarker(val id: String, val contentLength: Int)

internal class LocalMessageNavigation(
    val listState: LazyListState,
    saved: ReadingPosition?,
) {
    var highlightedMessageId by mutableStateOf<String?>(null)
        internal set
    internal var ready by mutableStateOf(false)
    internal var followEnd by mutableStateOf(saved == null || saved.atEnd)
    internal var seenReply by mutableStateOf(saved?.seenReply)
    internal var unread by mutableStateOf(false)
    internal var returning by mutableStateOf(false)

    val gestureModifier = Modifier.nestedScroll(object : NestedScrollConnection {
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            val userInput = source == NestedScrollSource.UserInput
            if (userInput && consumed.y > 0f) returning = false
            // A fling also traverses the end during a scroll step, before it becomes idle.
            if (consumed.y < 0f || (userInput && consumed.y > 0f)) {
                followEnd = followAfterTranscriptScroll(followEnd, consumed.y, listState.canScrollForward)
            }
            return Offset.Zero
        }
    })
}

// A saved index can refer to a different message after a branch change or deletion.
internal fun readingAnchor(saved: ReadingPosition?, explicitOpen: Boolean, anchorIndex: Int): Int? =
    anchorIndex.takeIf { !explicitOpen && saved != null && !saved.atEnd && it >= 0 }

// The user can reach the end just before the next streamed layout pushes the tail down again.
internal fun followAfterTranscriptScroll(following: Boolean, consumedY: Float, canScrollForward: Boolean): Boolean = when {
    consumedY > 0f -> false // Dragging toward older messages in our non-reversed list.
    consumedY < 0f && !canScrollForward -> true
    else -> following
}

internal fun transcriptNeedsFollow(
    following: Boolean, rowCount: Int, measuredRowCount: Int, canScrollForward: Boolean,
): Boolean = following && rowCount > 0 && measuredRowCount == rowCount && canScrollForward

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
    autoScroll: Boolean,
    searchMessageId: String?,
    onSearchLanded: () -> Unit,
): LocalMessageNavigation = key(positions, conversationId) {
    val messages = timeline.rows
    val saved = remember(positions, conversationId) { positions[conversationId] }
    val explicitOpen = conversationId != null && positions.openLatest == conversationId
    val navigation = remember(positions, conversationId) {
        val startAtEnd = searchMessageId == null && (explicitOpen || saved == null || saved.atEnd)
        val first = if (startAtEnd) messages.lastIndex.coerceAtLeast(0) else 0
        LocalMessageNavigation(LazyListState(first), saved)
    }
    val list = navigation.listState
    val currentMessages by rememberUpdatedState(messages)
    val currentTimeline by rememberUpdatedState(timeline)
    val reply by rememberUpdatedState(remember(timeline, turnFinished) { timeline.completedReply(turnFinished) })
    val currentSearch by rememberUpdatedState(searchMessageId)
    val currentAutoScroll by rememberUpdatedState(autoScroll)
    val searchLanded by rememberUpdatedState(onSearchLanded)
    LaunchedEffect(navigation, explicitOpen) {
        if (navigation.ready && !explicitOpen) return@LaunchedEffect
        val initial = snapshotFlow { currentMessages }.first { it.isNotEmpty() }
        try {
            if (currentSearch == null) {
                val anchor = saved?.takeUnless { explicitOpen || it.atEnd }?.let { currentTimeline.anchor(it.messageId) }
                val index = readingAnchor(saved, explicitOpen,
                    if (anchor == null) -1 else initial.indexOfFirst { it.id == anchor })
                navigation.followEnd = index == null
                if (index == null) {
                    list.jumpToTranscriptEnd(initial.lastIndex)
                } else {
                    list.scrollToItem(index, if (saved != null && anchor == saved.messageId) saved.offset else 0)
                }
            }
        } finally {
            // A drag may cancel an in-flight scroll. Never leave navigation waiting forever.
            navigation.ready = true
            if (explicitOpen && positions.openLatest == conversationId) positions.openLatest = null
        }
    }

    LaunchedEffect(navigation, searchMessageId) {
        val target = searchMessageId ?: return@LaunchedEffect
        navigation.returning = false
        navigation.followEnd = false
        val index = snapshotFlow {
            val anchor = currentTimeline.anchor(target)
            if (navigation.ready && !list.isScrollInProgress) currentMessages.indexOfFirst { it.id == anchor } else -1
        }.first { it >= 0 }
        list.scrollToItem(index)
        navigation.highlightedMessageId = currentTimeline.anchor(target)
        searchLanded()
    }
    val highlighted = navigation.highlightedMessageId
    LaunchedEffect(navigation, highlighted) {
        if (highlighted != null) {
            delay(1800)
            navigation.highlightedMessageId = null
        }
    }

    LaunchedEffect(navigation, navigation.returning) {
        if (!navigation.returning) return@LaunchedEffect
        try {
            list.jumpToTranscriptEnd(currentMessages.lastIndex)
            navigation.followEnd = true
        } finally {
            navigation.returning = false
        }
    }

    LaunchedEffect(navigation, autoScroll) {
        if (!autoScroll) return@LaunchedEffect
        fun followLayout(): LazyListLayoutInfo? {
            val layout = list.layoutInfo
            val following = navigation.ready && navigation.followEnd && currentSearch == null &&
                !navigation.returning && !list.isScrollInProgress
            return layout.takeIf {
                it.visibleItemsInfo.isNotEmpty() &&
                    transcriptNeedsFollow(following, currentMessages.size, it.totalItemsCount, list.canScrollForward)
            }
        }
        // Each measure can move the end, even with the same row ID, count and overflow.
        snapshotFlow { followLayout() }.collect { layout ->
            if (layout != null) {
                // Recheck after suspension. A higher-priority user drag can cancel the child, not the observer.
                coroutineScope {
                    launch { followLayout()?.let { list.jumpToTranscriptEnd(it.totalItemsCount - 1) } }.join()
                }
            }
        }
    }

    LaunchedEffect(navigation) {
        snapshotFlow {
            val messagesNow = currentMessages
            val viewport = list.layoutInfo
            val matchingLayout = messagesNow.isNotEmpty() && viewport.totalItemsCount == messagesNow.size &&
                viewport.visibleItemsInfo.any { messagesNow.getOrNull(it.index)?.id == it.key }
            if (navigation.ready && matchingLayout) {
                Viewport(!list.canScrollForward,
                    list.isScrollInProgress || navigation.returning || currentSearch != null, reply)
            } else null
        }.collect { viewport ->
            if (viewport != null && viewport.atEnd && !viewport.moving) {
                navigation.followEnd = true
                // Retain the last seen answer during a retry, cancellation or reconnect.
                viewport.reply?.let { navigation.seenReply = it }
            }
            navigation.unread = viewport != null && !viewport.atEnd && viewport.reply != null &&
                viewport.reply != navigation.seenReply
        }
    }

    fun currentPosition(): ReadingPosition? {
        val index = list.firstVisibleItemIndex
        val anchor = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.key as? String
        if (!navigation.ready || anchor == null || currentMessages.getOrNull(index)?.id != anchor) return null
        val atEnd = !list.canScrollForward || (navigation.followEnd && currentAutoScroll && currentSearch == null)
        return ReadingPosition(anchor, index, list.firstVisibleItemScrollOffset, atEnd, navigation.seenReply)
    }
    LaunchedEffect(navigation) {
        snapshotFlow {
            if (list.isScrollInProgress || navigation.returning || currentMessages.lastOrNull()?.isStreaming == true &&
                navigation.followEnd) null else currentPosition()
        }.collect { position -> position?.let { positions.save(conversationId, it) } }
    }
    DisposableEffect(navigation) {
        onDispose { currentPosition()?.let { positions.save(conversationId, it) } }
    }
    navigation
}

private data class Viewport(val atEnd: Boolean, val moving: Boolean, val reply: ReplyMarker?)

@Composable
internal fun MessageNavigation(navigation: LocalMessageNavigation, modifier: Modifier = Modifier) {
    JumpToLatest(
        list = navigation.listState,
        modifier = modifier,
        unread = navigation.unread,
        onBottom = { navigation.returning = true },
    )
}
