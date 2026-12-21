package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupInput
import com.henry.dalapp.agent.GroupThread
import kotlinx.coroutines.*

/** A public message starts one round. Only the next round can observe this round's replies. */
internal class GroupRounds {
    private val events = ArrayDeque<GroupEvent>()
    val waiting get() = events.flatMap { it.mentions }.distinct()

    fun enqueue(event: GroupEvent) {
        if (event.mentions.isNotEmpty()) events.addLast(event)
    }

    suspend fun drain(snapshot: suspend () -> GroupThread, run: suspend (List<GroupInput>, Boolean) -> Unit) {
        while (events.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val event = events.removeFirst()
            val thread = snapshot()
            run(event.mentions.map { GroupInput(thread, it, event.id) }, event.sender != null)
        }
    }
}

/** Failures belong to the member, cancellation belongs to the whole group. */
internal suspend fun runGroupRound(
    inputs: List<GroupInput>,
    failure: (GroupInput, Exception) -> Unit,
    respond: suspend (GroupInput) -> Unit,
) = coroutineScope {
    for (input in inputs) launch {
        try { respond(input) }
        catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            failure(input, e)
        }
    }
}
