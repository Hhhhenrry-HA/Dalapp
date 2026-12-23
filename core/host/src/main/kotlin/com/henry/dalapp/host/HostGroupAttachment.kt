package com.henry.dalapp.host

import kotlinx.serialization.Serializable
import java.util.UUID

const val HOST_GROUP_ATTACHMENT = "groupAttachment"

/** A live groupRun poll can ask the phone for one item from a public event. */
@Serializable
data class HostGroupAttachmentRequest(val transferId: String, val messageId: String, val index: Int) {
    fun validFor(runId: String) = transferId != runId && canonicalId(transferId) && canonicalId(messageId) && index > 0
}

@Serializable
enum class GroupAttachmentFailure { DECLINED, UNAVAILABLE }

/** Only the transfer ticket is echoed; neither endpoint selects a staging path. */
@Serializable
data class HostGroupAttachmentAnswer(
    val transferId: String,
    val file: HostAttachmentRef? = null,
    val failure: GroupAttachmentFailure? = null,
) {
    fun validFor(runId: String) = transferId != runId && canonicalId(transferId) &&
        if (file == null) failure != null else failure == null && file.valid()
}

private fun canonicalId(value: String) = value.length == 36 && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
