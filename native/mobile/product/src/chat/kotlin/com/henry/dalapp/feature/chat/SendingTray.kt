package com.henry.dalapp.feature.chat

import androidx.compose.runtime.*
import com.henry.dalapp.storage.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** One original transcript owns this projection. Transport never reads a subsequent draft. */
internal class SendingTray(val address: String, private val mail: DeviceMail) {
    private val entries = mutableStateMapOf<String, SentLetter>()
    var preview by mutableStateOf<Letter?>(null)
        private set

    val items get() = entries.values.sortedBy { it.position }
    private val published = mutableStateMapOf<String, Boolean>()
    val bubbles get() = items.filterNot { published[it.id] == true }
    fun handedOver(id: String) {
        if (entries[id]?.state != Delivery.ACCEPTED) return
        if (published[id] == false) {
            entries.remove(id)
            published.remove(id)
        } else published[id] = true
    }
    operator fun get(id: String) = entries[id]

    fun keys(visible: Set<String> = emptySet()) = buildList {
        for (entry in bubbles) if (entry.id !in visible) add(key(entry.id))
        preview?.let { if (it.message.id !in entries) add(key(it.message.id)) }
    }
    fun key(id: String) = "pending:$id"

    fun withdrawPreview() { preview = null }

    fun preview(letter: Letter) {
        check(preview == null)
        preview = letter
    }

    suspend fun restore() {
        val snapshot = mail.read(address)
        published.clear()
        entries.clear()
        entries.putAll(snapshot.associateBy { it.id })
    }

    suspend fun save(letter: Letter, detach: suspend () -> Unit): SentLetter = withContext(NonCancellable) {
        try {
            val saved = mail.save(address, letter)
            entries[saved.id] = saved
            finishDetach(saved, detach)
        } finally {
            preview = null
        }
    }

    suspend fun finishDetach(item: SentLetter, detach: suspend () -> Unit): SentLetter {
        check(item.state == Delivery.DETACHING)
        detach()
        return move(item, MailEvent.DETACHED)
    }

    suspend fun move(item: SentLetter, event: MailEvent): SentLetter {
        val next = mail.move(item, event)
        if ((entries[item.id]?.revision ?: Long.MIN_VALUE) < next.revision) entries[item.id] = next
        return next
    }

    suspend fun release(item: SentLetter, keepBubble: Boolean = false) {
        mail.remove(item)
        if (keepBubble && published[item.id] != true) {
            published[item.id] = false
            return
        }
        published.remove(item.id)
        entries.remove(item.id)
    }

    suspend fun retire() {
        mail.retire(address)
        published.clear()
        entries.clear()
    }
}
