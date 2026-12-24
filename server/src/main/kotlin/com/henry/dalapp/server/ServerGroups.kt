package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.groupMedia
import com.henry.dalapp.agent.GroupInput
import com.henry.dalapp.agent.GroupOutput
import com.henry.dalapp.agent.MAX_GROUP_OUTPUT_BYTES
import com.henry.dalapp.agent.recoveredGroupOutput
import com.henry.dalapp.host.*
import com.henry.dalapp.agent.GroupThread
import kotlinx.serialization.encodeToString

/** An authenticated phone supplies the public transcript, never server attachment paths. */
internal fun GroupInput.validateFor(groupId: String, member: String, refs: List<HostAttachmentRef> = emptyList()): String? {
    if (!validUuid(thread.id) || groupId != thread.id || memberId != member) return "INVALID"
    val events = thread.events
    val trigger = events.find { it.id == triggerId } ?: return "INVALID"
    if (trigger.profile != null || trigger.sender?.id == memberId || memberId !in trigger.mentions ||
        thread.profile.members.none { it.id == memberId }) return "INVALID"
    if (events.any { it.id != triggerId && it.remoteAttachmentRecipients.isNotEmpty() }) return "INVALID"
    val authorized = trigger.remoteAttachmentRecipients
    if (authorized.isEmpty()) return if (refs.isEmpty()) null else "INVALID"
    if (trigger.sender != null || authorized != listOf(memberId) || refs.isEmpty() || !HostUpload.acceptsRefs(refs) ||
        refs.map { it.name } != trigger.attachmentNames.map(::hostAttachmentName)) return "INVALID"
    return null
}

internal fun validGroupRequest(req: HostRequest): Boolean {
    if (req.guestPortraits.isNotEmpty() && (req.action != "approve" || !req.approved || req.phoneEdit != null ||
            !validUuid(req.groupId) || !validUuid(req.runId) || !validUuid(req.approvalId) ||
            req.guestPortraits.size > MAX_CROSS_HOST_GUESTS)) return false
    val refs = setOf("groupSend", HOST_GROUP_CONTEXT, HOST_GROUP_COMPACT,
        HOST_GROUP_REPLICA_BEGIN, HOST_GROUP_REPLICA_PAGE, HOST_GROUP_REPLICA_COMMIT)
    if (req.action == HOST_GROUP_ATTACHMENT) {
        val answer = req.groupAttachment ?: return false
        return validUuid(req.groupId) && validUuid(req.runId) && validUuid(req.assistantId) && answer.validFor(req.runId) &&
            req == HostRequest(HOST_GROUP_ATTACHMENT, req.serverId, req.token, req.assistantId, req.runId,
                groupId = req.groupId, groupAttachment = answer)
    }
    if (req.groupAttachment != null) return false
    val actions = refs + setOf("groupRun", "groupDelete", "stop", "approve")
    if (req.groupId.isNotEmpty() && req.action !in actions) return false
    if ((req.groupRef != null) != (req.action in refs) || req.groupRef?.let { it.groupId != req.groupId } == true) return false
    if ((req.groupReplicaPage != null) != (req.action == HOST_GROUP_REPLICA_PAGE)) return false
    return (req.groupReplicaCursor != null) == (req.action == HOST_GROUP_REPLICA_COMMIT)
}

internal fun GroupThread.groupInput(member: String, triggerId: String, refs: List<HostAttachmentRef>) = GroupInput(
    if (refs.isEmpty()) this else copy(events = events.map {
        if (it.id == triggerId) it.copy(remoteAttachmentRecipients = listOf(member)) else it
    }), member, triggerId,
)

/** Bind retries to the exact committed public prefix, trigger and uploads. */
internal fun HostGroupRef.sendDigest(triggerId: String, refs: List<HostAttachmentRef>): String =
    contentDigest("${HostWire.json.encodeToString(this)}\n$triggerId\n${HostWire.json.encodeToString(refs)}")

internal fun HostGroupRef.compactionDigest(): String = "compact:$generation:$through:$digest"

internal fun GroupOutput.validFor(input: GroupInput): Boolean {
    val members = input.thread.profile.members.mapTo(hashSetOf()) { it.id }
    return (text.isNotBlank() || attachments.isNotEmpty()) && mentions.distinct().size == mentions.size &&
        attachments.validGroupMedia() && expression?.valid(text, attachments) != false &&
        mentions.all { it != input.memberId && it in members } &&
        (replyTo == null || input.thread.events.any { it.id == replyTo }) &&
        HostWire.json.encodeToString(this).encodeToByteArray().size <= MAX_GROUP_OUTPUT_BYTES
}

private val HostRun.canRecoverMedia: Boolean
    get() = isGroup && !compacting && status in setOf(ServerEngine.FAILED, ServerEngine.INTERRUPTED, ServerEngine.STOPPED)

private fun HostRun.canRecover(receipt: AgentMessage): Boolean =
    canRecoverMedia && (status != ServerEngine.STOPPED || receipt.expression != null)

/** The authenticated caller must also select this exact run and its committed attachment. */
internal fun HostRun.allowsGroupDownload(receipt: AgentMessage, attachmentId: String): Boolean {
    val file = receipt.groupMedia().singleOrNull { it.id == attachmentId } ?: return false
    return file.isGroupMediaDescriptor() && (canRecover(receipt) ||
        (isGroup && status == ServerEngine.SUCCEEDED && groupOutput?.attachments?.contains(file) == true))
}

internal fun ServerStore.withRecoverableMedia(owner: String, run: HostRun): HostRun {
    if (!run.canRecoverMedia) return run
    // One private journal per admitted run. Read only committed receipts, never staging or drafts.
    val output = recoveredGroupOutput(history(owner, run.journal).filter(run::canRecover)) ?: return run
    if (!output.attachments.validGroupMedia() ||
        HostWire.json.encodeToString(output).encodeToByteArray().size > MAX_GROUP_OUTPUT_BYTES) return run
    return run.copy(groupOutput = output)
}
