package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest

/** A deletion only reaches storage after a visible undo window. Disposal or process death keeps the original. */
class ChatRemovalQueue {
    internal class Pending(val label: String, val owner: ChatDraft?, val undo: () -> Unit, val apply: () -> Unit)
    internal val pending = MutableStateFlow<List<Pending>>(emptyList())

    internal fun stage(label: String, owner: ChatDraft? = null, undo: () -> Unit = {}, apply: () -> Unit) {
        pending.value += Pending(label, owner, undo, apply)
    }

    /** Sending explicitly accepts the visible attachment list, without waiting for the timeout. */
    internal fun commitAttachments(draft: ChatDraft) {
        val (selected, rest) = pending.value.partition { it.owner === draft }
        pending.value = rest
        selected.forEach { it.apply() }
    }
}

@Composable
fun ChatRemovalHost(queue: ChatRemovalQueue) {
    val host = remember(queue) { SnackbarHostState() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(queue, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            queue.pending.collectLatest { pending ->
                if (pending.isEmpty()) return@collectLatest
                val label = pending.singleOrNull()?.label ?: "将移除 ${pending.size} 项"
                val result = host.showSnackbar(label, actionLabel = if (pending.size == 1) "撤销" else "全部撤销",
                    withDismissAction = true, duration = SnackbarDuration.Long)
                if (queue.pending.compareAndSet(pending, emptyList())) {
                    pending.forEach { if (result == SnackbarResult.Dismissed) it.apply() else it.undo() }
                }
            }
        }
    }
    Box(Modifier.fillMaxWidth().statusBarsPadding(), contentAlignment = Alignment.TopCenter) {
        SnackbarHost(host, modifier = Modifier.widthIn(max = 600.dp).padding(8.dp)) { Snackbar(it) }
    }
}
