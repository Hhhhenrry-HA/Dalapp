package com.henry.dalapp.mobile

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** A coalescing refresh hint from the trusted platform queue. Each visible
 * view resolves its own assistant and latest work again through the resident. */
internal class ForwardArrivals {
    private val revision = MutableStateFlow(0L)
    val changes: StateFlow<Long> get() = revision
    fun changed() { revision.update { it + 1 } }
}
