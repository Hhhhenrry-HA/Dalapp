package com.henry.dalapp.agent

/** The runner has settled all effects. Only rows from this invocation can deliver a new answer.
 * Scheduled occurrences and groups have their own result protocols, not a readable-text test. */
class TurnConclusion(produced: List<AgentMessage>) {
    init {
        if (produced.any { it.role == MessageRole.TOOL && it.toolStatus == ToolOutcomeStatus.UNCONFIRMED }) {
            throw IncompleteToolWork(true)
        }
    }

    val last = produced.lastOrNull { it.role == MessageRole.ASSISTANT }
    val receipts = ToolReceipts(produced)
    // A media-only turn ends on a receipt. Text accompanying its tool call was progress, not a reply.
    val answer = last?.let {
        if (it.toolCalls.isEmpty()) it.writtenText() else DeliverResponseProtocol.deliveredBodyOrNull(it, receipts)
    }.orEmpty()
    private val plan = produced.latestTaskPlan()
    val waitingForPeers = plan?.needsReview == true
    val hasReply = answer.isNotBlank() || last?.let { it.hasExpression || it.toolCalls.isEmpty() && it.attachments.isNotEmpty() } == true
    val images by lazy { generatedHandoffImages(produced) }

    /** Recheck the committed draft inside the host's swap transaction. A tool preamble is not a final reply. */
    fun requireReplacement() {
        val reply = checkNotNull(last)
        check(!waitingForPeers && hasReply && !reply.isStreaming && !reply.isError && !reply.privateToTurn)
        check(reply.validExpression() && reply.attachments.none { it.awaitingReview })
        if (reply.toolCalls.isNotEmpty()) check(DeliverResponseProtocol.deliveredBodyOrNull(reply, receipts) != null)
    }

    /** A peer receives only the result, never an unfinished plan or a recipient's private previews. */
    val delegationFailure: String? get() = when {
        waitingForPeers -> UnfinishedGoal().detail
        plan?.handedBack == true -> checkNotNull(plan.reason)
        answer.isBlank() && images.isEmpty() -> "未收到委托结果，请查看接手好友的通讯记录。"
        else -> null
    }
}
