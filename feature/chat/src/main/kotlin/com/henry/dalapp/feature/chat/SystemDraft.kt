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

/**
 * Process-local hand-offs. A destination has one outstanding hand-off; callers must
 * explicitly consume it after navigating and presenting it in the target screen.
 */
internal class SystemDraftInbox {
    private val pending = kotlinx.coroutines.flow.MutableStateFlow<Map<String, SystemDraft>>(emptyMap())
    val state: kotlinx.coroutines.flow.StateFlow<Map<String, SystemDraft>> = pending

    fun offer(draft: SystemDraft): Boolean {
        if (draft.target.isBlank() || draft.id.isBlank() || draft.action !in SYSTEM_DRAFT_ACTIONS ||
            draft.target in pending.value) return false
        pending.value += draft.target to draft
        return true
    }

    fun consume(target: String, id: String): SystemDraft? {
        val current = pending.value[target]?.takeIf { it.id == id } ?: return null
        pending.value -= target
        return current
    }
}

internal val SYSTEM_DRAFT_ACTIONS = setOf("compose", "camera", "voice")

internal fun SystemDraft.isHostedTarget(): Boolean =
    com.henry.dalapp.host.HostedId.parse(target) != null

internal fun SystemDraft.isGroupTarget(): Boolean = target.startsWith("group:")
