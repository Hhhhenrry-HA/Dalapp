package com.henry.dalapp.feature.chat

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.rememberUpdatedState
import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.isChatMessage
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal enum class GroupPosition { SEARCH, OPEN, END, PINNED }

internal data class GroupTarget(val id: String, val position: GroupPosition, val offset: Int = 0) {
    val alignBottom get() = position == GroupPosition.END || position == GroupPosition.PINNED
}

/** A pending jump survives new journal snapshots. Only a measured landing can turn it into a pin. */
internal class GroupScrollState : NestedScrollConnection {
    var target by mutableStateOf<GroupTarget?>(null)
        private set

    fun open(id: String, search: Boolean = false) {
        target = GroupTarget(id, if (search) GroupPosition.SEARCH else GroupPosition.OPEN)
    }

    fun enter(events: List<GroupEvent>, anchor: TranscriptAnchor?) {
        if (anchor != null && !anchor.following && events.any { it.id == anchor.id }) {
            target = GroupTarget(anchor.id, GroupPosition.OPEN, anchor.offset)
        } else {
            latest(events.last().id)
        }
    }

    fun latest(id: String) { target = GroupTarget(id, GroupPosition.END) }
    fun detach() { target = null }

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source == NestedScrollSource.UserInput && available.y != 0f) detach()
        return Offset.Zero
    }

    fun appended(events: List<GroupEvent>, previousTail: String, moving: Boolean) {
        val previous = events.indexOfLast { it.id == previousTail }
        if (previous < 0 || previous == events.lastIndex) return
        for (index in events.lastIndex downTo previous + 1) {
            val event = events[index]
            if (event.profile == null && event.sender == null) {
                latest(event.id)
                return
            }
        }
        // Never leap over a pending send, a search result or a reply the reader has not finished.
        if (target == GroupTarget(previousTail, GroupPosition.PINNED)) {
            if (moving) detach() else open(events[previous + 1].id)
        }
    }

    fun settled(landed: GroupTarget?, tail: String, atEnd: Boolean) {
        if (landed != target) return
        target = when {
            atEnd -> GroupTarget(tail, GroupPosition.PINNED)
            landed?.alignBottom == true -> GroupTarget(landed.id, GroupPosition.PINNED)
            else -> null
        }
    }
}

/** Offsets are relative to the padded list origin. A non-final row may need a backwards correction. */
internal fun GroupTarget.alignmentDelta(
    offset: Int, size: Int, viewportEnd: Int, afterPadding: Int,
    canScrollBackward: Boolean, canScrollForward: Boolean,
): Int {
    val delta = if (alignBottom) offset + size + afterPadding - viewportEnd else offset + this.offset
    if (delta < 0 && !canScrollBackward || delta > 0 && !canScrollForward) return 0
    return delta
}

@Composable
internal fun groupUnread(
    list: LazyListState, events: List<GroupEvent>, scroll: GroupScrollState, visible: Boolean,
    positions: ChatReadingPositions, owner: String, onReadThrough: (String) -> Unit,
): List<Int> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val report by rememberUpdatedState(onReadThrough)
    val tail = events.last().id
    var observedTail by rememberSaveable(scroll) { mutableStateOf(tail) }
    var readThrough by rememberSaveable(scroll) { mutableStateOf(positions[owner]?.id ?: tail) }
    LaunchedEffect(scroll, events, visible, lifecycle, onReadThrough) {
        if (!visible) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
        scroll.appended(events, observedTail, list.isScrollInProgress)
        observedTail = tail
        val lastPublic = events.indexOfLast { it.isChatMessage }
        var readIndex = events.indexOfLast { it.id == readThrough }
        if (readIndex < 0) { readIndex = events.lastIndex; readThrough = tail }
        positions.markSeen(owner, ReplyMarker(readThrough, 0), readIndex)
        fun markRead(index: Int) {
            if (index > readIndex) {
                readIndex = index
                readThrough = events[index].id
                positions.markSeen(owner, ReplyMarker(readThrough, 0), index)
            }
        }
        snapshotFlow { Triple(scroll.target, list.layoutInfo, list.isScrollInProgress) }.collect { (target, layout, moving) ->
            val rows = layout.visibleItemsInfo
            if (layout.totalItemsCount != events.size || rows.isEmpty() || layout.viewportEndOffset <= layout.afterContentPadding ||
                rows.any { events.getOrNull(it.index)?.id != it.key }) return@collect
            if (target != null) {
                if (moving) return@collect
                val row = rows.firstOrNull { it.key == target.id }
                val index = row?.index ?: events.indexOfLast { it.id == target.id }
                if (index < 0) {
                    scroll.detach()
                    return@collect
                }
                val delta = row?.let {
                    target.alignmentDelta(it.offset, it.size, layout.viewportEndOffset,
                        layout.afterContentPadding, list.canScrollBackward, list.canScrollForward)
                }
                if (delta == null || delta != 0) {
                    // A drag can cancel the child scroll, not the observer. Never count rows exposed
                    // by an intermediate seek as read; remeasure the target before settling.
                    coroutineScope {
                        launch {
                            if (scroll.target != target || list.isScrollInProgress || list.layoutInfo !== layout) return@launch
                            if (delta == null) list.scrollToItem(index) else list.scrollBy(delta.toFloat())
                        }.join()
                    }
                    return@collect
                }
            }
            if (!moving) {
                val atEnd = !list.canScrollForward
                scroll.settled(target, tail, atEnd)
                events.getOrNull(list.firstVisibleItemIndex)?.let { first ->
                    positions.rememberAnchor(owner, TranscriptAnchor(first.id, list.firstVisibleItemScrollOffset, atEnd))
                }
            }
            // No seek is pending here. Read a message as its lower edge crosses the viewport,
            // even if the gesture ends on a later profile or progress row.
            val completed = rows.lastOrNull { row ->
                events[row.index].isChatMessage && row.size > 0 &&
                    row.offset + row.size <= layout.viewportEndOffset && row.offset + row.size > layout.viewportStartOffset
            }
            if (completed != null) {
                markRead(completed.index)
                if (completed.index == lastPublic) report(events[completed.index].id)
            }
        }
        }
    }
    return remember(events, readThrough) { groupUnreadMessages(events, readThrough) }
}

internal fun groupUnreadMessages(events: List<GroupEvent>, readThrough: String?): List<Int> {
    val anchor = events.indexOfLast { it.id == readThrough }
    if (anchor < 0) return emptyList()
    return ((anchor + 1) until events.size).filter { events[it].sender != null && events[it].isChatMessage }
}
