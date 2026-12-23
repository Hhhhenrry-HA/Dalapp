package com.henry.dalapp.feature.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.storage.LocalDraft

/** One editor per local assistant. The initial empty UI state has no editor owner. */
class ChatDraft internal constructor(
    val owner: String? = null,
    restored: LocalDraft? = null,
    private val changed: (LocalDraft) -> Unit = {},
) {
    private var content by mutableStateOf(restored ?: LocalDraft(owner, "", emptyList()))
    var text: String
        get() = content.text
        set(value) { update(content.copy(text = value)) }
    private var hidden by mutableStateOf(emptySet<String>())
    val attachments: List<MessageAttachment>
        get() = if (hidden.isEmpty()) content.attachments else content.attachments.filterNot { it.id in hidden }

    internal fun append(item: SystemDraft, files: List<MessageAttachment>): LocalDraft {
        check(item.target == owner && item.action == "compose")
        return content.copy(text = item.appendTo(content.text), attachments = content.attachments + files)
    }

    internal fun committed(next: LocalDraft) {
        check(next.owner == owner)
        content = next
    }

    internal fun remove(file: MessageAttachment, removals: ChatRemovalQueue) {
        hidden += file.id
        removals.stage("已从待发送附件移除 ${file.name.take(24)}", this, undo = { hidden -= file.id }) {
            update(content.copy(attachments = content.attachments - file))
            hidden -= file.id
        }
    }
    var imports by mutableStateOf(0)
        internal set
    var saving by mutableStateOf(false)
        internal set
    var error by mutableStateOf<String?>(null)
        internal set

    private fun update(next: LocalDraft) {
        if (next != content && !saving) {
            content = next
            changed(next)
        }
    }

    fun insert(snippet: String) {
        if (snippet.isNotBlank()) text = if (text.isBlank()) snippet else "$text\n$snippet"
    }

    /** The transaction that inserted the question already removed the corresponding draft. */
    internal fun saved() {
        hidden = emptySet()
        content = LocalDraft(owner, "", emptyList())
        error = null
    }
}
