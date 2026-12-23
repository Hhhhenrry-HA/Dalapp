package com.henry.dalapp.feature.chat.browser

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

typealias ChatExitRequest = (onCancel: () -> Unit, onLeave: () -> Unit) -> Unit

/** Wrap navigation that actually removes this chat window, not overlays within it. */
@Composable
fun rememberBrowserChatExit(phoneAssistantId: String? = null, groupId: String? = null): ChatExitRequest {
    require(phoneAssistantId == null || groupId == null)
    val chat = when {
        phoneAssistantId != null -> BrowserChat.Private(phoneAssistantId)
        groupId != null -> BrowserChat.Group(groupId)
        else -> null
    }
    val exit = remember(chat) {
        BrowserChatExit { chat != null && BrowserHost.pages(chat).isNotEmpty() }
    }
    DisposableEffect(exit) { onDispose(exit::dispose) }
    exit.pending?.let { request ->
        AlertDialog(
            onDismissRequest = { exit.dismiss(request) },
            title = { Text(BrowserCopy.leaveTitle) },
            text = { Text(BrowserCopy.leaveDetails) },
            confirmButton = { TextButton(onClick = { exit.confirm(request) }) { Text(BrowserCopy.leaveChat) } },
            dismissButton = { TextButton(onClick = { exit.dismiss(request) }) { Text(BrowserCopy.stayInChat) } },
        )
    }
    return remember(exit) { exit::request }
}

/** The pending navigation is valid only for this confirmation and this visible chat entry. */
internal class BrowserChatExit(private val hasOpenPages: () -> Boolean) {
    class Request(val cancel: () -> Unit, val leave: () -> Unit)

    var pending by mutableStateOf<Request?>(null)
        private set
    private var disposed = false

    fun request(cancel: () -> Unit = {}, leave: () -> Unit) {
        if (disposed || pending != null) return cancel()
        if (hasOpenPages()) pending = Request(cancel, leave) else leave()
    }

    fun confirm(request: Request) {
        if (pending !== request) return
        pending = null
        request.leave()
    }

    fun dismiss(request: Request) {
        if (pending !== request) return
        pending = null
        request.cancel()
    }

    fun dispose() {
        disposed = true
        pending?.let(::dismiss)
    }
}
