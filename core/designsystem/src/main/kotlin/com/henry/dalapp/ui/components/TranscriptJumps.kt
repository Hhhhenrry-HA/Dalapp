package com.henry.dalapp.ui.components

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/** Seek directly to the last item, then include the part of a long reply below the viewport. */
suspend fun LazyListState.jumpToTranscriptEnd(lastIndex: Int) {
    if (lastIndex < 0) return
    if (layoutInfo.visibleItemsInfo.lastOrNull()?.index != lastIndex) scrollToItem(lastIndex)
    val layout = layoutInfo
    val last = layout.visibleItemsInfo.lastOrNull()?.takeIf { it.index == lastIndex } ?: return
    val remaining = last.offset + last.size + layout.afterContentPadding - layout.viewportEndOffset
    if (remaining > 0) scrollBy(remaining.toFloat())
}

@Composable
fun TranscriptJumps(
    list: LazyListState,
    onTop: () -> Unit,
    onBottom: () -> Unit,
    modifier: Modifier = Modifier,
    unread: Boolean = false,
    topLabel: String = "回到顶部",
) {
    Column(modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (list.canScrollBackward) JumpButton(true, topLabel, false, onTop)
        if (list.canScrollForward) JumpButton(false, "回到底部", unread, onBottom)
    }
}

@Composable
private fun JumpButton(up: Boolean, label: String, unread: Boolean, action: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = action,
        modifier = Modifier.size(48.dp).semantics { if (unread) stateDescription = "有新回复" },
        shape = CircleShape,
        color = if (unread) colors.primaryContainer else colors.surfaceContainerHigh,
        contentColor = if (unread) colors.onPrimaryContainer else colors.onSurface,
        shadowElevation = 2.dp,
    ) {
        Icon(if (up) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward, label, Modifier.padding(12.dp))
    }
}
