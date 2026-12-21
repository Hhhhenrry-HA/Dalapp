package com.henry.dalapp.server

import com.henry.dalapp.agent.GroupInput
import com.henry.dalapp.agent.GroupOutput
import com.henry.dalapp.agent.recoveredGroupOutput
import com.henry.dalapp.host.HostAttachmentRef
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostUpload
import com.henry.dalapp.host.hostAttachmentName
import kotlinx.serialization.encodeToString
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.isGroupMediaDescriptor
import com.henry.dalapp.host.contentDigest

/** An authenticated phone supplies the public transcript, never server attachment paths. */
internal fun GroupInput.validateFor(groupId: String, member: String, refs: List<HostAttachmentRef> = emptyList()): String? {
    if (!validUuid(thread.id) || groupId != thread.id || memberId != member) return "INVALID"
    val events = thread.events
    if (events.firstOrNull()?.profile == null) return "INVALID"
    val history = com.henry.dalapp.agent.GroupHistory()
    if (events.any { it.attachments.isNotEmpty() || !history.append(it) }) return "INVALID"
    val trigger = events.find { it.id == triggerId } ?: return "INVALID"
    if (trigger.profile != null || trigger.sender?.id == memberId || memberId !in trigger.mentions ||
        thread.profile.members.none { it.id == memberId }) return "INVALID"
    if (events.any { it.id != triggerId && it.remoteAttachmentRecipients.isNotEmpty() }) return "INVALID"
    val authorized = trigger.remoteAttachmentRecipients
    if (authorized.isEmpty()) return if (refs.isEmpty()) null else "INVALID"
    if (trigger.sender != null || authorized != listOf(memberId) || refs.isEmpty() || refs.size > HostUpload.MAX_FILES ||
        refs.any { !it.valid() } || refs.map { it.id }.distinct().size != refs.size ||
        refs.sumOf { it.size } > HostUpload.MAX_BATCH_BYTES || refs.map { it.name } != trigger.attachmentNames.map(::hostAttachmentName)) return "INVALID"
    return null
}

/** Bind retries to both the public snapshot and the exact authorized set of completed uploads. */
internal fun GroupInput.snapshotDigest(refs: List<HostAttachmentRef> = emptyList()): String? {
    val json = HostWire.json.encodeToString(this)
    if (json.encodeToByteArray().size > HostWire.MAX_GROUP_INPUT_BYTES) return null
    return contentDigest(if (refs.isEmpty()) json else "$json\n${HostWire.json.encodeToString(refs)}")
}

internal fun GroupOutput.validFor(input: GroupInput): Boolean {
    val members = input.thread.profile.members.mapTo(hashSetOf()) { it.id }
    return (text.isNotBlank() || attachments.isNotEmpty()) && mentions.distinct().size == mentions.size &&
        attachments.all { it.isGroupMediaDescriptor() } && attachments.distinctBy { it.id }.size == attachments.size &&
        mentions.all { it != input.memberId && it in members } &&
        (replyTo == null || input.thread.events.any { it.id == replyTo }) &&
        HostWire.json.encodeToString(this).encodeToByteArray().size <= MAX_GROUP_OUTPUT_BYTES
}

internal fun ServerStore.withRecoverableMedia(owner: String, run: HostRun): HostRun {
    if (!run.isGroup || run.status !in setOf(ServerEngine.FAILED, ServerEngine.INTERRUPTED)) return run
    // One private journal per admitted run. Read only committed receipts, never staging or drafts.
    val output = recoveredGroupOutput(history(owner, run.journal)) ?: return run
    if (!output.attachments.all { it.isGroupMediaDescriptor() } ||
        HostWire.json.encodeToString(output).encodeToByteArray().size > MAX_GROUP_OUTPUT_BYTES) return run
    return run.copy(groupOutput = output)
}

private const val MAX_GROUP_OUTPUT_BYTES = 512 * 1024
