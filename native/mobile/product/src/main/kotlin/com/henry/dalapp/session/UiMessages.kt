package com.henry.dalapp.session

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

class UiMessages {
    private val pending = Channel<String>(Channel.UNLIMITED)
    val events = pending.receiveAsFlow()
    fun toast(message: String) { pending.trySend(message).getOrThrow() }
}
