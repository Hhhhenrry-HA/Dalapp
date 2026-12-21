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
 * Process-local hand-offs. A target has at most one outstanding hand-off; callers must
 * explicitly consume it after navigating and presenting it in the target screen.
 */
internal class SystemDraftInbox {
    private val drafts = LinkedHashMap<String, SystemDraft>()

    @Synchronized
    fun offer(draft: SystemDraft): Boolean {
        if (draft.target.isBlank() || draft.id.isBlank() || draft.action !in SYSTEM_DRAFT_ACTIONS) return false
        val previous = drafts[draft.target]
        drafts[draft.target] = if (previous == null) draft else previous.copy(
            text = listOf(previous.text, draft.text).filter(String::isNotBlank).joinToString("\n"),
            files = previous.files + draft.files,
            action = if (previous.action == "compose") draft.action else previous.action,
            id = draft.id,
        )
        return true
    }

    @Synchronized
    fun peek(target: String): SystemDraft? = drafts[target]

    @Synchronized
    fun snapshot(): Map<String, SystemDraft> = drafts.toMap()

    @Synchronized
    fun consume(target: String, id: String): SystemDraft? {
        val current = drafts[target] ?: return null
        if (current.id != id) return null
        drafts.remove(target)
        return current
    }

    @Synchronized
    fun clear(target: String) { drafts.remove(target) }
}

internal val SYSTEM_DRAFT_ACTIONS = setOf("compose", "camera", "voice")

internal fun SystemDraft.isHostedTarget(): Boolean =
    com.henry.dalapp.host.HostedId.parse(target) != null

internal fun SystemDraft.isGroupTarget(): Boolean = target.startsWith("group:")
