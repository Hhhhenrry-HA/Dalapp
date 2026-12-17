package com.henry.dalapp.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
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
fun JumpToLatest(
    list: LazyListState,
    onBottom: () -> Unit,
    modifier: Modifier = Modifier,
    unread: Boolean = false,
) {
    val margin = with(LocalDensity.current) { 96.dp.roundToPx() }
    val away by remember(list, margin) {
        derivedStateOf {
            val layout = list.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()
            list.canScrollForward && last != null && (last.index < layout.totalItemsCount - 1 ||
                last.offset + last.size + layout.afterContentPadding - layout.viewportEndOffset > margin)
        }
    }
    AnimatedVisibility(
        visible = away || (unread && list.canScrollForward),
        modifier = modifier.padding(bottom = 6.dp),
        enter = fadeIn(tween(150, delayMillis = 100)) + slideInVertically(tween(180, delayMillis = 100)) { it / 4 },
        exit = fadeOut(tween(100)),
    ) {
        val colors = MaterialTheme.colorScheme
        Surface(
            onClick = onBottom,
            shape = CircleShape,
            color = if (unread) colors.primaryContainer else colors.surfaceContainerLow,
            contentColor = if (unread) colors.onPrimaryContainer else colors.onSurface,
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.55f)),
            shadowElevation = 3.dp,
        ) {
            Row(
                Modifier.animateContentSize(tween(160)).padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.ArrowDownward, "回到最新消息", Modifier.size(20.dp))
                if (unread) Text("新回复", Modifier.padding(start = 5.dp, end = 4.dp), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
