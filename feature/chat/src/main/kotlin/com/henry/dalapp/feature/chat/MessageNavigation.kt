package com.henry.dalapp.feature.chat

import com.henry.dalapp.host.ToolTimeline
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.henry.dalapp.storage.ReadingMark
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.host.privateChatToolProduct
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive

class ChatReadingPositions(private val persist: (ReadingMark) -> Unit = {}) {
    internal var openLatest by mutableStateOf<String?>(null)
    private val seen = mutableMapOf<String, ReplyMarker>()
    // This is a viewport position, not the durable marker for which reply was read.
    private val anchors = mutableMapOf<String, TranscriptAnchor>()

    internal fun anchor(owner: String?) = owner?.let(anchors::get)

    internal fun rememberAnchor(owner: String?, anchor: TranscriptAnchor) {
        if (owner != null) anchors[owner] = anchor
    }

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
        anchors.remove(conversationId)
    }
}

internal data class TranscriptAnchor(val id: String, val offset: Int, val following: Boolean)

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
internal fun rememberTranscript(
    history: List<AgentMessage>,
    draft: AgentMessage?,
    isolateDraft: Boolean = false,
    privateChat: Boolean = true,
): ToolTimeline {
    val committed = remember(history, privateChat) { ToolTimeline(history, privateChat) }
    return remember(committed, draft, isolateDraft) {
        if (draft == null) committed else committed.withDraft(draft, isolated = isolateDraft)
    }
}

// A committed assistant row can still be a progress update before a tool or an approval.
// Inspect only the tail: never look past a new question or a stop/error notice to an older answer.
internal fun ToolTimeline.completedReply(turnFinished: Boolean): ReplyMarker? {
    if (!turnFinished || hasStreamingDraft || interrupted) return null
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
    committedTail: FormalTail? = null,
    historyReady: Boolean = true,
    actualTail: Boolean = true,
    transcriptVisible: Boolean = true,
    hasFooter: Boolean = false,
    onReadThrough: (String) -> Unit = {},
): LocalMessageNavigation = key(positions, conversationId) {
    val messages = timeline.rows
    val saved = remember { positions.anchor(conversationId)?.takeUnless { it.following } }
    var restoring by remember { mutableStateOf(saved != null && searchMessageId == null) }
    val navigation = remember {
        val anchorIndex = saved?.let { anchor -> messages.indexOfFirst { it.id == timeline.anchor(anchor.id) } }
        val first = when {
            searchMessageId != null -> 0
            anchorIndex != null && anchorIndex >= 0 -> anchorIndex
            else -> messages.lastIndex.coerceAtLeast(0)
        }
        val offset = if (anchorIndex != null && anchorIndex == first) saved?.offset ?: 0 else 0
        LocalMessageNavigation(LazyListState(first, offset), positions[conversationId]).also {
            if (restoring || searchMessageId != null) it.follow.search()
        }
    }
    val list = navigation.listState
    val currentMessages by rememberUpdatedState(messages)
    val currentTimeline by rememberUpdatedState(timeline)
    val reply by rememberUpdatedState(remember(timeline, turnFinished) { timeline.completedReply(turnFinished) })
    val currentSearch by rememberUpdatedState(searchMessageId)
    val searchLanded by rememberUpdatedState(onSearchLanded)
    val visible by rememberUpdatedState(transcriptVisible)
    val atHistoryTail by rememberUpdatedState(actualTail)
    val footer by rememberUpdatedState(hasFooter)
    val formalTail by rememberUpdatedState(committedTail)
    val markRead by rememberUpdatedState(onReadThrough)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val explicitOpen = conversationId != null && positions.openLatest == conversationId
    LaunchedEffect(navigation, restoring, historyReady, explicitOpen, searchMessageId) {
        if (!restoring || !historyReady || explicitOpen || searchMessageId != null) return@LaunchedEffect
        val anchor = requireNotNull(saved)
        val index = currentMessages.indexOfFirst { it.id == currentTimeline.anchor(anchor.id) }
        if (index >= 0) list.scrollToItem(index, anchor.offset)
        else navigation.follow.latest()
        restoring = false
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(navigation, explicitOpen, searchMessageId, historyReady) {
        if (explicitOpen && positions.openLatest == conversationId) {
            restoring = false
            positions.openLatest = null
            if (searchMessageId == null) {
                navigation.follow.latest()
                navigation.highlightedMessageId = null
            }
        }
        val target = searchMessageId ?: return@LaunchedEffect
        if (!historyReady) return@LaunchedEffect
        restoring = false
        navigation.follow.search()
        snapshotFlow { list.isScrollInProgress }.first { !it }
        val anchor = currentTimeline.anchor(target)
        val index = currentMessages.indexOfFirst { it.id == anchor }
        if (index < 0) {
            // The journal may have changed since search. Never wait indefinitely for a deleted row.
            android.widget.Toast.makeText(context, R.string.chat_search_missing, android.widget.Toast.LENGTH_SHORT).show()
            navigation.follow.latest()
            searchLanded()
            return@LaunchedEffect
        }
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

    LaunchedEffect(navigation, lifecycle, onReadThrough) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow {
                val messagesNow = currentMessages
                val layout = list.layoutInfo
                val measured = layout.visibleItemsInfo
                val count = messagesNow.size + if (footer) 1 else 0
                if (!visible || restoring || currentSearch != null || measured.isEmpty() ||
                    layout.totalItemsCount != count || layout.viewportEndOffset <= layout.viewportStartOffset ||
                    measured.any { item ->
                        item.key != (messagesNow.getOrNull(item.index)?.id ?: ChatTaskReceiptKey)
                    }) return@snapshotFlow null
                val first = messagesNow.getOrNull(list.firstVisibleItemIndex)
                val atEnd = atHistoryTail && !list.canScrollForward
                // A long tail of status, tool or receipt rows may put the last real message above
                // the physical end of the list. The inbox verifies the exact authoritative head ID.
                val tail = formalTail
                val readRow = if (atHistoryTail && tail != null && measured.any { item ->
                    item.key == tail.rowId && item.contentType == tail && item.size > 0 &&
                        item.offset + item.size <= layout.viewportEndOffset && item.offset + item.size > layout.viewportStartOffset
                }) tail else null
                Viewport(atEnd, list.isScrollInProgress, reply, messagesNow.lastIndex, readRow?.messageId,
                    readRow != null && readRow.rowId == reply?.id,
                    first?.let { TranscriptAnchor(it.id, list.firstVisibleItemScrollOffset, atEnd || navigation.follow.active) })
            }.collect { viewport ->
                // A real drag can reveal the reply and continue past it to a long tool/activity tail.
                // Restore and search intermediate frames were excluded before constructing the viewport.
                viewport?.readThrough?.let(markRead)
                if (viewport != null && !viewport.moving) {
                    if (viewport.atEnd) navigation.follow.latest()
                    if (viewport.atEnd || viewport.replyVisible) {
                        // A receipt below the reply does not make the reply unread.
                        viewport.reply?.let {
                            navigation.seenReply = it
                            positions.markSeen(conversationId, it, viewport.lastIndex)
                        }
                    }
                    viewport.anchor?.let { positions.rememberAnchor(conversationId, it) }
                }
                navigation.unread = viewport != null && !viewport.atEnd && viewport.reply != null &&
                    viewport.reply != navigation.seenReply
            }
        }
    }

    navigation
}

/** Only the tail gets this lazy item type. A measured streaming row or a previous product folded
 * into the same stable row key must never count as viewing the newly committed message. */
internal data class FormalTail(val rowId: String, val messageId: String)

internal fun ToolTimeline.formalTail(messages: List<AgentMessage>, attachments: Set<String>? = null): FormalTail? {
    val owner = if (attachments == null) EnvironmentKind.LOCAL_WORKSPACE else EnvironmentKind.SERVER_WORKSPACE
    for (index in messages.indices.reversed()) {
        val message = messages[index]
        if (message.isError || message.isStreaming || message.privateToTurn || message.delegationSource != null) continue
        val readable = when (message.role) {
            MessageRole.USER, MessageRole.ASSISTANT -> {
                if (message.role == MessageRole.ASSISTANT && message.toolCalls.isNotEmpty()) {
                    !deliveredBody(message).isNullOrBlank()
                } else message.content.isNotBlank() || message.attachments.isNotEmpty() || attachments?.contains(message.id) == true
            }
            MessageRole.TOOL -> isMatchedToolResult(message) && privateChatToolProduct(message, owner) != null
            else -> false
        }
        if (readable) return FormalTail(anchor(message.id), message.id)
    }
    return null
}

// Message IDs (including imported ones) are Strings. A numeric key cannot alias a real row.
internal const val ChatTaskReceiptKey = 0

private data class Viewport(
    val atEnd: Boolean,
    val moving: Boolean,
    val reply: ReplyMarker?,
    val lastIndex: Int,
    val readThrough: String?,
    val replyVisible: Boolean,
    val anchor: TranscriptAnchor?,
)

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
