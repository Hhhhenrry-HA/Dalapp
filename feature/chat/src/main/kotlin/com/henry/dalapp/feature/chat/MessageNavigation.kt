package com.henry.dalapp.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.henry.dalapp.storage.ReadingMark
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class ChatReadingPositions(private val persist: (ReadingMark) -> Unit = {}) {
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
    internal var showReturn by mutableStateOf(false)
    internal var returning by mutableStateOf(false)

    val gestureModifier = Modifier.nestedScroll(object : NestedScrollConnection {
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (source == NestedScrollSource.UserInput && consumed.y != 0f) {
                returning = false
                followEnd = false
            }
            return Offset.Zero
        }
    })
}

// A null overflow means the last message is still off screen. Unread state never changes the target or visibility.
internal fun showReturnToBottom(canScrollForward: Boolean, overflow: Int?, margin: Int): Boolean =
    canScrollForward && (overflow == null || overflow > margin)

private fun LazyListState.endOverflow(lastId: String): Int? {
    val layout = layoutInfo
    val last = layout.visibleItemsInfo.lastOrNull()?.takeIf { it.key == lastId } ?: return null
    return (last.offset + last.size + layout.afterContentPadding - layout.viewportEndOffset).coerceAtLeast(0)
}

private suspend fun LazyListState.goToEnd(index: Int, id: String, animate: Boolean = false) {
    // When the last reply is already visible, move only forward from the current offset.
    if (endOverflow(id) == null) scrollToItem(index)
    val overflow = endOverflow(id) ?: return
    if (overflow > 0) {
        // Avoid animating through an entire multi-screen answer.
        if (animate && overflow <= layoutInfo.viewportSize.height) animateScrollBy(overflow.toFloat())
        else scrollBy(overflow.toFloat())
    }
}

private fun List<AgentMessage>.latestReply() = lastOrNull { it.role == MessageRole.ASSISTANT }
    ?.let { ReplyMarker(it.id, it.content.length) }

/** Use stable message IDs as LazyColumn item keys, and apply [LocalMessageNavigation.gestureModifier] to the list. */
@Composable
internal fun rememberMessageNavigation(
    conversationId: String?,
    messages: List<AgentMessage>,
    timeline: ToolTimeline,
    positions: ChatReadingPositions,
    autoScroll: Boolean,
    searchMessageId: String?,
    onSearchLanded: () -> Unit,
): LocalMessageNavigation = key(positions, conversationId) {
    val saved = remember(positions, conversationId) { positions[conversationId] }
    val navigation = remember(positions, conversationId) { LocalMessageNavigation(LazyListState(), saved) }
    val list = navigation.listState
    val currentMessages by rememberUpdatedState(messages)
    val currentTimeline by rememberUpdatedState(timeline)
    val reply by rememberUpdatedState(remember(messages) { messages.latestReply() })
    val currentSearch by rememberUpdatedState(searchMessageId)
    val searchLanded by rememberUpdatedState(onSearchLanded)
    val margin = with(LocalDensity.current) { 80.dp.roundToPx() }

    LaunchedEffect(navigation) {
        val initial = snapshotFlow { currentMessages }.first { it.isNotEmpty() }
        if (currentSearch == null) {
            when {
                saved == null || saved.atEnd && saved.seenReply == initial.latestReply() ->
                    list.goToEnd(initial.lastIndex, initial.last().id)
                else -> {
                    val anchor = currentTimeline.anchor(saved.messageId)
                    val anchorIndex = initial.indexOfFirst { it.id == anchor }
                    val index = if (anchorIndex >= 0) anchorIndex else saved.index.coerceIn(initial.indices)
                    list.scrollToItem(index, if (anchorIndex >= 0 && anchor == saved.messageId) saved.offset else 0)
                    navigation.followEnd = false
                }
            }
        }
        if (saved == null) navigation.seenReply = initial.latestReply()
        navigation.ready = true
    }

    LaunchedEffect(navigation, searchMessageId) {
        val target = searchMessageId ?: return@LaunchedEffect
        navigation.returning = false
        navigation.followEnd = false
        val index = snapshotFlow {
            if (navigation.ready && !list.isScrollInProgress) currentMessages.indexOfFirst { it.id == target } else -1
        }.first { it >= 0 }
        list.scrollToItem(index)
        navigation.highlightedMessageId = target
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
            val last = currentMessages.lastOrNull() ?: return@LaunchedEffect
            list.goToEnd(currentMessages.lastIndex, last.id, animate = true)
            navigation.followEnd = true
        } finally {
            navigation.returning = false
        }
    }

    LaunchedEffect(navigation, autoScroll) {
        snapshotFlow {
            val messagesNow = currentMessages
            messagesNow.lastOrNull()?.takeIf {
                navigation.ready && autoScroll && navigation.followEnd && currentSearch == null &&
                    !navigation.returning && list.layoutInfo.totalItemsCount > 0 && !list.isScrollInProgress
            }?.let { last ->
                val index = messagesNow.lastIndex
                val overflow = list.endOverflow(last.id)
                if (overflow != 0 && (overflow != null || list.layoutInfo.totalItemsCount == messagesNow.size)) {
                    Triple(index, last.id, overflow)
                } else null
            }
        }.collect { target ->
            if (target != null && navigation.followEnd && currentSearch == null) {
                // A higher-priority user drag can cancel the scroll without ending the collector.
                coroutineScope { launch { list.goToEnd(target.first, target.second) }.join() }
            }
        }
    }

    LaunchedEffect(navigation, margin) {
        snapshotFlow {
            val messagesNow = currentMessages
            val viewport = list.layoutInfo
            val matchingLayout = messagesNow.isNotEmpty() && viewport.totalItemsCount == messagesNow.size &&
                viewport.visibleItemsInfo.any { messagesNow.getOrNull(it.index)?.id == it.key }
            if (navigation.ready && matchingLayout) {
                val overflow = list.endOverflow(messagesNow.last().id)
                Viewport(!list.canScrollForward, showReturnToBottom(list.canScrollForward, overflow, margin),
                    list.isScrollInProgress || navigation.returning || currentSearch != null, reply)
            } else null
        }.collect { viewport ->
            if (viewport == null) return@collect
            navigation.showReturn = viewport.showReturn
            if (viewport.atEnd && !viewport.moving) {
                navigation.followEnd = true
                navigation.seenReply = viewport.reply
            }
            navigation.unread = !viewport.atEnd && viewport.reply != null && viewport.reply != navigation.seenReply
        }
    }

    fun currentPosition(): ReadingPosition? {
        val index = list.firstVisibleItemIndex
        val anchor = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.key as? String
        if (!navigation.ready || anchor == null || currentMessages.getOrNull(index)?.id != anchor) return null
        return ReadingPosition(anchor, index, list.firstVisibleItemScrollOffset, !list.canScrollForward, navigation.seenReply)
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

private data class Viewport(val atEnd: Boolean, val showReturn: Boolean, val moving: Boolean, val reply: ReplyMarker?)

@Composable
internal fun MessageNavigation(navigation: LocalMessageNavigation, modifier: Modifier = Modifier) {
    // The button is a sibling over the list. Its visibility cannot change the scroll range.
    AnimatedVisibility(navigation.showReturn, modifier, enter = fadeIn(), exit = fadeOut()) {
        val colors = MaterialTheme.colorScheme
        val unread = navigation.unread
        Surface(
            onClick = { navigation.returning = true },
            modifier = Modifier.padding(8.dp).size(48.dp).semantics { if (unread) stateDescription = "有新回复" },
            shape = CircleShape,
            color = if (unread) colors.primaryContainer else colors.surfaceContainerHigh,
            contentColor = if (unread) colors.onPrimaryContainer else colors.onSurfaceVariant,
            shadowElevation = 2.dp,
        ) {
            Icon(Icons.Rounded.ArrowDownward, "回到底部", Modifier.padding(12.dp))
        }
    }
}
