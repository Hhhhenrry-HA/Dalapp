package com.henry.dalapp.feature.chat

import android.net.Uri
import java.util.UUID

/** A system-provided hand-off to a chat composer. It is never sent automatically. */
data class SystemDraft(
    val target: String,
    val text: String = "",
    val files: List<Uri> = emptyList(),
    val action: String = "compose",
    val id: String = UUID.randomUUID().toString(),
)

/** Shared by the platform picker, shortcuts and the final composer boundary. */
enum class SystemDestination(val acceptsFiles: Boolean, val capture: Boolean) {
    PHONE(true, true), GROUP(true, false), HOST(false, false);

    fun supports(action: String, hasFiles: Boolean = false): Boolean = when (action) {
        "choose", "compose" -> !hasFiles || acceptsFiles
        "camera", "voice" -> capture && !hasFiles
        else -> false
    }

    companion object {
        fun of(target: String) = when {
            target.startsWith("group:") -> GROUP
            com.henry.dalapp.host.HostedId.parse(target) != null -> HOST
            else -> PHONE
        }
    }
}

/** Main-thread FIFO. Only the head can be acknowledged by its editor. Never stack capture prompts. */
internal class SystemDraftInbox {
    private val queues = mutableMapOf<String, ArrayDeque<SystemDraft>>()
    private val pending = kotlinx.coroutines.flow.MutableStateFlow<Map<String, SystemDraft>>(emptyMap())
    val state: kotlinx.coroutines.flow.StateFlow<Map<String, SystemDraft>> = pending

    fun offer(draft: SystemDraft): Boolean {
        if (draft.target.isBlank() || draft.id.isBlank() || draft.action == "choose" ||
            !SystemDestination.of(draft.target).supports(draft.action, draft.files.isNotEmpty())) return false
        if (queues.values.sumOf { it.size } >= 16) return false
        val queue = queues.getOrPut(draft.target) { ArrayDeque() }
        if (queue.size >= 4 || queue.any { it.id == draft.id } ||
            (queue.isNotEmpty() && draft.action != "compose")) return false
        queue.addLast(draft)
        if (queue.size == 1) pending.value += draft.target to draft
        return true
    }

    fun consume(target: String, id: String): SystemDraft? {
        val queue = queues[target] ?: return null
        if (queue.first().id != id) return null
        val result = queue.removeFirst()
        if (queue.isEmpty()) {
            queues.remove(target)
            pending.value -= target
        } else pending.value += target to queue.first()
        return result
    }
}
