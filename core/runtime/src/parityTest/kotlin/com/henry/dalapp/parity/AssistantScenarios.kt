package com.henry.dalapp.parity

import com.henry.dalapp.agent.*
import com.henry.dalapp.tasks.RunStatus
import java.util.Base64

/** Inputs and expected outcomes, not a call into the implementation under test. Both host test
 * source sets compile this file. Neither the server distribution nor the APK includes it. */
internal data class CheckStep(val outcome: String, val event: String?, val expected: RunStatus, val saved: String)

internal val checkSequence = listOf(
    CheckStep("matched", "deploy-1", RunStatus.SUCCEEDED, "deploy-1"),
    CheckStep("matched", "deploy-1", RunStatus.QUIET, "deploy-1"),
    CheckStep("failed", null, RunStatus.FAILED, "deploy-1"),
    CheckStep("matched", "deploy-1", RunStatus.QUIET, "deploy-1"),
    CheckStep("clear", null, RunStatus.QUIET, ""),
    CheckStep("matched", "deploy-1", RunStatus.SUCCEEDED, "deploy-1"),
)

internal enum class AfterFailure(val repair: Boolean, val report: Boolean, val expected: RunStatus) {
    PROSE_ONLY(false, false, RunStatus.FAILED),
    REPAIR_WITHOUT_REPORT(true, false, RunStatus.FAILED),
    REPAIR_AND_REPORT(true, true, RunStatus.SUCCEEDED),
}

/** Same durable draft for Room and SQLite. A readable final row cannot override an unsettled write. */
internal enum class Replacement(val outcome: ToolOutcomeStatus, val stopped: Boolean, val promotes: Boolean) {
    STOP_AFTER_REPLY(ToolOutcomeStatus.SUCCEEDED, true, false),
    UNKNOWN_THEN_REPLY(ToolOutcomeStatus.UNCONFIRMED, false, false),
    CONFIRMED_THEN_REPLY(ToolOutcomeStatus.SUCCEEDED, false, true);

    fun draft(): List<AgentMessage> {
        val call = ToolCall("external", "write", "{}")
        return listOf(
            AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call)),
            AgentMessage(role = MessageRole.TOOL, toolName = call.name, toolCallId = call.id, toolStatus = outcome),
            AgentMessage(role = MessageRole.ASSISTANT, content = "candidate"),
        )
    }
}

/** One 12 × 7 PNG for the phone decoder and the two receipt-backed server routes. */
internal fun samplePng(): ByteArray = Base64.getDecoder().decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAwAAAAHCAIAAACz0DtzAAAAEElEQVR4nGNgYPhPBBrOigADT1OtoOQd0gAAAABJRU5ErkJggg==")

/** Host storage supplies the file identities. Only the two named products belong on the card. */
internal class Artwork(save: (String) -> MessageAttachment) {
    private val product = save("product")
    private val multiBlock = save("large")
    private val preview = save("preview")
    private val held = save("held")
    private val failed = save("failed")
    private val draft = save("draft")
    private val orphan = save("unpaired")
    private val turnOnly = save("private")
    private val uncommitted = save("staged")
    val expected = listOf(product, multiBlock)
    val excluded = listOf(preview, held, failed, draft, orphan, turnOnly, uncommitted)
    private val all = expected + excluded
    private fun tool(file: MessageAttachment) = if (file == preview) READ_IMAGE_TOOL_NAME else IMAGE_GENERATE_TOOL_NAME
    val batch = AgentMessage(role = MessageRole.ASSISTANT,
        toolCalls = all.filterNot { it == orphan }.map { ToolCall(it.id, tool(it), "{}") })
    val receipts = all.filterNot { it == uncommitted }.map { file ->
        AgentMessage(role = MessageRole.TOOL, toolName = tool(file), toolCallId = file.id,
            toolStatus = if (file == failed) ToolOutcomeStatus.FAILED else ToolOutcomeStatus.SUCCEEDED,
            isStreaming = file == draft, privateToTurn = file == turnOnly,
            attachments = listOf(file.copy(awaitingReview = file == held)))
    }
}
