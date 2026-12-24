package com.henry.dalapp.feature.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.ConversationCache
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.host.HostCompaction
import com.henry.dalapp.host.HostContext
import com.henry.dalapp.host.HostModelGrant
import kotlinx.coroutines.CancellationException

/** The confirmation belongs to one reading, including the concrete model when following chat. */
internal data class GroupCompaction(
    val policy: HostCompaction, val id: String, val name: String, val service: String,
    val localDigest: String? = null, val grant: HostModelGrant? = null,
)

internal fun HostContext.forMember(target: GroupCompaction?, expected: HostCompaction = compaction): GroupMemberContext {
    val pending = compaction != expected
    val confirmed = target?.takeIf { !pending && compactionAvailable && compaction == it.policy }
    return GroupMemberContext(estimate, limit, trigger, lastInput, reported, canCompact && confirmed != null,
        summary, cache = cache, compactions = compactions, policyPending = pending, target = confirmed)
}

internal data class GroupMemberContext(
    val tokens: Int?,
    val limit: Int?,
    val threshold: Int? = null,
    val lastInput: Int? = null,
    val reported: Boolean = false,
    val canCompact: Boolean = false,
    val summary: String? = null,
    val lastUpdatedAt: Long? = null,
    val cache: ConversationCache? = null,
    val compactions: Int = 0,
    val policyPending: Boolean = false,
    val target: GroupCompaction? = null,
) {
    val fraction: Double? get() = limit?.takeIf { it > 0 }?.let { max -> tokens?.toDouble()?.div(max) }
}

internal data class GroupPublicStats(val messages: Int, val characters: Long, val images: Int, val audio: Int, val files: Int)

internal fun GroupThread.publicStats(): GroupPublicStats {
    var messages = 0
    var characters = 0L
    var images = 0
    var audio = 0
    var files = 0
    for (event in events) {
        if (event.profile != null) continue
        messages++
        characters += event.text.codePointCount(0, event.text.length)
        if (event.attachments.isEmpty()) files += event.attachmentNames.size
        else for (file in event.attachments) when {
            file.kind == AttachmentKind.IMAGE -> images++
            file.mimeType.startsWith("audio/") -> audio++
            else -> files++
        }
    }
    return GroupPublicStats(messages, characters, images, audio, files)
}

internal class GroupContextUi {
    internal data class Entry(
        val value: GroupMemberContext? = null,
        val anchor: String? = null,
        val failure: Failure? = null,
    ) {
        val failed get() = failure != null
    }
    enum class Failure { READ, COMPACT }

    val entries = mutableStateMapOf<String, Entry>()
    val reading = mutableStateMapOf<String, Boolean>()
    var compacting by mutableStateOf<String?>(null)
        private set

    suspend fun refresh(groups: GroupChat, thread: GroupThread, member: GroupMember, allowRemote: Boolean) {
        if (compacting != null || reading[member.id] == true) return
        reading[member.id] = true
        try {
            fetch(thread, member, Failure.READ) { groups.loadMemberContext(thread, member, allowRemote) }
        } finally {
            reading.remove(member.id)
        }
    }

    suspend fun compact(groups: GroupChat, thread: GroupThread, member: GroupMember, target: GroupCompaction) {
        if (compacting != null || reading[member.id] == true || entries[member.id]?.value?.target != target) return
        compacting = member.id
        try {
            fetch(thread, member, Failure.COMPACT) { groups.compactMemberContext(thread, member, target) }
        } finally {
            compacting = null
        }
    }

    private suspend fun fetch(thread: GroupThread, member: GroupMember, failure: Failure, read: suspend () -> GroupMemberContext?) {
        val result = try { read() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        entries[member.id] = if (result == null) (entries[member.id] ?: Entry()).copy(failure = failure)
            else Entry(result.copy(lastUpdatedAt = result.lastUpdatedAt ?: System.currentTimeMillis()), thread.events.lastOrNull()?.id)
    }
}
