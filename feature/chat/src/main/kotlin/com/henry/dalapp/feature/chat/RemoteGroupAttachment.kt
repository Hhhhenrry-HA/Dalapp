package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.GroupAttachmentFailure
import com.henry.dalapp.host.HostAttachmentRef
import com.henry.dalapp.host.HostGroupAttachmentAnswer
import com.henry.dalapp.host.HostGroupAttachmentRequest
import com.henry.dalapp.storage.AttachmentStore
import com.henry.dalapp.storage.PendingGroupRun
import com.henry.dalapp.storage.ownedGroupFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Only an active phone-side pending run can turn a public event position into an upload. */
internal suspend fun groupAttachmentAnswer(
    run: PendingGroupRun,
    request: HostGroupAttachmentRequest,
    attachments: AttachmentStore,
    snapshot: suspend () -> GroupThread?,
    ask: suspend (GroupApproval) -> Boolean,
    upload: suspend (MessageAttachment) -> HostAttachmentRef,
): HostGroupAttachmentAnswer {
    val unavailable = HostGroupAttachmentAnswer(request.transferId, failure = GroupAttachmentFailure.UNAVAILABLE)
    if (run.stopping || run.compacting || !request.validFor(run.runId)) return unavailable
    suspend fun source() = snapshot()?.takeIf { thread ->
        thread.id == run.groupId && thread.profile.members.any { it.id == run.memberId } &&
            thread.events.any { it.id == run.triggerId && run.memberId in it.mentions }
    }?.events?.singleOrNull { it.id == request.messageId && it.profile == null && !it.progress }

    val event = source() ?: return unavailable
    val handle = event.attachments.getOrNull(request.index - 1) ?: return unavailable
    val file = attachments.ownedGroupFile(handle)?.takeIf { it.sizeBytes > 0 } ?: return unavailable
    // The original upload grant paid for the triggering run only. Its attachments are already
    // available there. A new transfer of an owner's original always needs a fresh decision.
    if (event.sender == null) {
        if (!ask(GroupApproval.Upload(file.name, request.index, event.createdAt))) {
            return HostGroupAttachmentAnswer(request.transferId, failure = GroupAttachmentFailure.DECLINED)
        }
        // Consent belongs only to this exact event, recipient and file. It never edits the event's grants.
        if (source() != event || attachments.ownedGroupFile(handle) != file) return unavailable
    }
    currentCoroutineContext().ensureActive()
    return try {
        HostGroupAttachmentAnswer(request.transferId, file = upload(file))
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        unavailable
    }
}
