package com.henry.dalapp.host

import com.henry.dalapp.agent.MessageRole
import kotlinx.serialization.Serializable

/** All history addresses are scoped by the authenticated request's assistant. */
@Serializable
data class HostHistoryRequest(
    val query: String = "",
    val messageId: String = "",
    val expectedTail: String = "",
    val versionId: String = "",
    val epoch: String = "",
)

@Serializable
data class HostHistoryReply(
    val epoch: String,
    val hits: List<HostHistoryHit> = emptyList(),
    val moreHits: Boolean = false,
    val versions: List<HostHistoryVersion> = emptyList(),
    val replaceableQuestion: String? = null,
    val continuableQuestion: String? = null,
    val continuationVersion: String? = null,
    val candidateNotice: com.henry.dalapp.agent.AgentMessage? = null,
    val draftQuestion: String? = null,
    val hasToolActivity: Boolean = false,
    val versionQuestions: List<String> = emptyList(),
    /** Latest message in the private transcript; clients echo it for destructive operations. */
    val tail: String = "",
)

@Serializable
data class HostHistoryHit(val messageId: String, val sequence: Long, val role: MessageRole, val excerpt: String, val createdAt: Long)

@Serializable
data class HostHistoryVersion(val id: String, val sequence: Long, val interrupted: Boolean)

object HostHistoryActions {
    const val SEARCH = "historySearch"
    const val LOCATE = "historyLocate"
    const val DELETE_RECEIPT = "historyDeleteReceipt"
    const val DELETE = "historyDelete"
    const val CLEAR = "historyClear"
    const val RESUBMIT = "historyResubmit"
    const val REGENERATE = "historyRegenerate"
    const val VERSIONS = "historyVersions"
    const val VERSION = "historyVersion"
    const val CONTINUE = "historyContinue"
    val all = setOf(SEARCH, LOCATE, DELETE_RECEIPT, DELETE, CLEAR, RESUBMIT, REGENERATE, CONTINUE, VERSIONS, VERSION)
}
