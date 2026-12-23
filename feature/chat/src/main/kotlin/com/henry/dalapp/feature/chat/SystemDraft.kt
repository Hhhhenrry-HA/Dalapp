package com.henry.dalapp.feature.chat

import android.net.Uri
import android.util.Log
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.media.AttachmentImporter
import com.henry.dalapp.storage.DalappRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.UUID

/** A system-provided hand-off to a chat composer. It is never sent automatically. */
data class SystemDraft(
    val target: String,
    val text: String = "",
    val files: List<Uri> = emptyList(),
    val action: String = "compose",
    val id: String = UUID.randomUUID().toString(),
) {
    internal fun appendTo(original: String) = when {
        text.isBlank() -> original
        original.isBlank() -> text
        else -> "$original\n$text"
    }

    internal fun fields() = listOf(id, target, text) + files.map(Uri::toString)
    internal fun savedSize() = fields().sumOf { it.length.toLong() + 8 }

    internal companion object {
        fun restore(fields: List<String>) = SystemDraft(fields[1], fields[2], fields.drop(3).map(Uri::parse), id = fields[0])
    }
}

/** Copy the whole selection before changing the editor. A revoked URI cannot leave half a batch. */
internal suspend fun SystemDraft.importOnPhone(
    repo: DalappRepository, importer: AttachmentImporter, commit: suspend (List<MessageAttachment>) -> Boolean,
): DraftImportResult {
    val copies = mutableListOf<MessageAttachment>()
    var copying = false
    var committed = false
    try {
        if (repo.receivedDraft(target, id)) return DraftImportResult.Committed
        copying = true
        for (uri in files.distinct()) {
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) { copies += importer.importDraft(uri) }
        }
        copying = false
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) { committed = commit(copies) }
        return if (committed) DraftImportResult.Committed else DraftImportResult.Obsolete
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { return if (copying) DraftImportResult.ImportFailed else DraftImportResult.SaveFailed }
    finally {
        if (!committed && copies.isNotEmpty()) withContext(NonCancellable) {
            for (copy in copies) {
                try { repo.discardUnreferencedDraftFile(copy) }
                catch (e: Exception) {
                    // Startup already reclaims abandoned draft copies. Preserve the retry/cancel result.
                    Log.w("SystemDraft", "Could not retire an uncommitted attachment copy", e)
                }
            }
        }
    }
}

/** Shared by the platform picker, shortcuts and the final composer boundary. */
enum class SystemDestination(val acceptsFiles: Boolean, val capture: Boolean) {
    PHONE(true, true), GROUP(true, false), HOST(true, true);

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

internal const val MAX_SAVED_UNITS = 128 * 1024
internal enum class DraftImportResult { Wait, Obsolete, Committed, Full, ImportFailed, SaveFailed }

/** Main-thread FIFO. Only the head can be acknowledged by its editor. Never stack capture prompts. */
internal class SystemDraftInbox {
    private val queues = mutableMapOf<String, ArrayDeque<SystemDraft>>()
    private val pending = kotlinx.coroutines.flow.MutableStateFlow<Map<String, SystemDraft>>(emptyMap())
    val state: kotlinx.coroutines.flow.StateFlow<Map<String, SystemDraft>> = pending

    // The Activity snapshot is the sole recovery copy of uncommitted content. Never replay launch commands.
    private val runtime = UUID.randomUUID().toString()
    fun snapshot(): List<String> = buildList {
        add(runtime)
        for (queue in queues.values) for (item in queue) if (item.action == "compose") {
            val fields = item.fields()
            add(fields.size.toString())
            addAll(fields)
        }
    }

    fun restore(fields: List<String>) {
        if (fields.first() == runtime) return // Configuration change: the live queue already advanced.
        var i = 1
        while (i < fields.size) {
            val size = fields[i++].toInt()
            val item = SystemDraft.restore(fields.subList(i, i + size))
            check(offer(item))
            i += size
        }
    }

    fun pendingFiles(): Set<Uri> = queues.values.flatten().flatMapTo(hashSetOf()) { it.files }

    fun remove(target: String) {
        queues.remove(target)
        pending.value -= target
    }

    fun isHead(item: SystemDraft): Boolean = pending.value[item.target] == item

    fun offer(draft: SystemDraft): Boolean {
        if (draft.target.isBlank() || draft.id.isBlank() || draft.action == "choose" ||
            !SystemDestination.of(draft.target).supports(draft.action, draft.files.isNotEmpty())) return false
        if (draft.action == "compose") {
            if (draft.text.isBlank() && draft.files.isEmpty()) return false
        } else if (draft.text.isNotEmpty()) return false
        // A saved producer and the editor FIFO may both recover the same request. Accept the
        // producer's transfer without inserting it twice or retargeting an existing token.
        val existing = queues.values.firstNotNullOfOrNull { queue -> queue.firstOrNull { it.id == draft.id } }
        if (existing != null) return existing == draft
        if (queues.values.sumOf { it.size } >= 16) return false
        // Reserve at most ~256 KiB of the shared Binder budget, including parcel field overhead.
        if (draft.savedSize() + queues.values.sumOf { it.sumOf(SystemDraft::savedSize) } > MAX_SAVED_UNITS) return false
        val queue = queues.getOrPut(draft.target) { ArrayDeque() }
        if (queue.size >= 4 || (queue.isNotEmpty() && draft.action != "compose")) return false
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
