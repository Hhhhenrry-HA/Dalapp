package com.henry.dalapp.host

import com.henry.dalapp.host.ClientIdentity.signed
import java.io.IOException
import java.security.PrivateKey

/** Match the entire envelope. Additional management, group or journal fields must never ride on
 * a private chat operation. Authority comes from a verified grant, not any field on the wire. */
fun ClientGrant.permits(request: HostRequest): Boolean {
    val base = HostRequest(request.action, request.serverId, proof = request.proof)
    if (delegation) return permitsDelegation(request, base)
    return privateChatPermits(request, base, assistants[request.assistantId])
}

internal fun privateChatPermits(request: HostRequest, base: HostRequest, permission: ClientRights?): Boolean {
    if (request.action == "list") return request == base.copy(changeToken = request.changeToken)
    val rights = permission ?: return false
    val chat = base.copy(assistantId = request.assistantId)
    val run = chat.copy(runId = request.runId)
    val cursor = request.history?.let { HostHistoryRequest(epoch = it.epoch) }
    return when (request.action) {
        "chat" -> request == chat.copy(before = request.before, after = request.after, history = cursor,
            waitMillis = request.waitMillis, changeToken = request.changeToken)
        "send" -> rights.canSend && (request.attachments.isEmpty() || rights.canUpload) && !cursor?.epoch.isNullOrEmpty() &&
            request == run.copy(text = request.text, modelId = request.modelId, modelGrant = request.modelGrant,
                mode = request.mode, revision = request.revision, history = cursor, compaction = request.compaction,
                attachments = request.attachments)
        "approve" -> rights.approve && request == run.copy(approvalId = request.approvalId, approved = request.approved,
            text = request.text)
        "run" -> request == run
        "stop" -> rights.stop && request == run
        "upload" -> rights.canUpload && request.upload != null && request == run.copy(upload = request.upload)
        "download" -> {
            val file = request.download ?: return false
            rights.files && file.handoff == null && file.taskRunId.isEmpty() && file.groupRunId.isEmpty() &&
                request == chat.copy(download = file)
        }
        else -> false
    }
}

/** A delegation link never reads a conversation. The issuer's attribution rides only on a signed
 * admission; the link id, not that attribution, is what the target authorizes and records. */
private fun ClientGrant.permitsDelegation(request: HostRequest, base: HostRequest): Boolean {
    if (request.action == FamilyLinkActions.TARGETS) return request == base
    if (request.assistantId !in assistants) return false
    val run = base.copy(assistantId = request.assistantId, runId = request.runId)
    return when (request.action) {
        FamilyLinkActions.DELEGATE -> request.delegationSource != null &&
            request == run.copy(text = request.text, delegationSource = request.delegationSource,
                delegationTitle = request.delegationTitle)
        FamilyLinkActions.STATUS -> request == run
        else -> false
    }
}

/** One challenge for one operation. The underlying transport authenticates the pinned host before
 * it sends any frame. A missing receipt is never a reason to resubmit a write automatically. */
class ClientConnection(
    private val home: String,
    private val client: String,
    private val key: PrivateKey,
    private val exchange: suspend (HostRequest) -> HostReply,
) {
    suspend fun request(operation: HostRequest): HostReply {
        require(operation.serverId.isEmpty() || operation.serverId == home)
        require(operation.token.isEmpty() && operation.proof == null)
        val challenge = checked(HostRequest(ClientActions.CHALLENGE, home, itemId = client))
        if (!challenge.ok) return challenge
        val nonce = challenge.clientChallenge ?: throw IOException("Missing client challenge")
        return checked(operation.copy(serverId = home).signed(client, nonce, key))
    }

    private suspend fun checked(request: HostRequest): HostReply = exchange(request).also {
        if (it.version != HostWire.VERSION || it.ok && it.serverId != home) throw IOException("Unexpected Dalapp host")
    }
}
