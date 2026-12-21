package com.henry.dalapp.server

import com.henry.dalapp.agent.GroupInput
import com.henry.dalapp.agent.GroupOutput
import com.henry.dalapp.agent.recoveredGroupOutput
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.isGroupMediaDescriptor
import com.henry.dalapp.host.contentDigest

/** An authenticated phone supplies the public transcript, never server attachment paths. */
internal fun GroupInput.validateFor(groupId: String, member: String): String? {
    if (!validUuid(thread.id) || groupId != thread.id || memberId != member) return "INVALID"
    val events = thread.events
    if (events.firstOrNull()?.profile == null) return "INVALID"
    val history = com.henry.dalapp.agent.GroupHistory()
    if (events.any { it.attachments.isNotEmpty() || !history.append(it) }) return "INVALID"
    val trigger = events.find { it.id == triggerId } ?: return "INVALID"
    if (trigger.profile != null || trigger.sender?.id == memberId || memberId !in trigger.mentions ||
        thread.profile.members.none { it.id == memberId }) return "INVALID"
    return null
}

/** The digest binds retries to the original snapshot without saving its public contents. */
internal fun GroupInput.snapshotDigest(): String? {
    val json = HostWire.json.encodeToString(this)
    return if (json.encodeToByteArray().size <= HostWire.MAX_GROUP_INPUT_BYTES) contentDigest(json) else null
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
