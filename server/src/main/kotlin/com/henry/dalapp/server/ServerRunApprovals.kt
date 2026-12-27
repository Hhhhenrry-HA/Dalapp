package com.henry.dalapp.server

import com.henry.dalapp.agent.ApprovalDecision
import com.henry.dalapp.agent.ApprovalRequester
import com.henry.dalapp.agent.ExpressionProblem
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.GuestPortraits
import com.henry.dalapp.agent.PortraitSubject
import com.henry.dalapp.agent.SEND_EXPRESSION
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.host.HostGuestPortrait
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.host.MAX_CROSS_HOST_GUESTS
import com.henry.dalapp.host.crossHostGuests
import com.henry.dalapp.host.preparedGroupSubjects
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject

/** A single approval callback and in-memory guest input scoped to one admitted run. */
internal class ServerRunApprovals(
    private val speaker: HostedId,
    private val roster: List<GroupMember>?,
    private val ownerAddressed: Boolean,
    private val currentRoster: (List<GroupMember>) -> Boolean,
    private val ask: suspend (ServerRunApprovals, ToolCall, String) -> ApprovalDecision,
) : ApprovalRequester, GuestPortraits {
    // Published before the pending decision is completed. Subsequent access is on the waiting run.
    private var prepared: List<GroupMember>? = null
    private var approved: List<GroupMember> = emptyList()
    private var guestInputs = mutableMapOf<GroupMember, PortraitSubject>()

    override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = requestDecision(call, tool, null).approved

    override suspend fun requestPreparedApproval(call: ToolCall, tool: ToolDefinition, preview: JsonObject) =
        requestDecision(call, tool, preview).approved

    override suspend fun requestDecision(call: ToolCall, tool: ToolDefinition, preview: JsonObject?): ApprovalDecision {
        if (preview == null) return ask(this, call, "")
        prepared = if (call.name == SEND_EXPRESSION && roster != null) {
            preparedGroupSubjects(preview, speaker, roster) ?: throw ExpressionProblem(ExpressionProblem.PORTRAIT)
        } else null
        if (!prepared.isNullOrEmpty() && !ownerAddressed) throw ExpressionProblem(ExpressionProblem.PORTRAIT)
        return try { ask(this, call, preview.toString()) } finally { prepared = null }
    }

    internal class Input(val people: List<GroupMember>, val guests: MutableMap<GroupMember, PortraitSubject>)

    /** Called under the assistant's mutex after matching the exact pending run and approval ID. */
    fun validate(input: List<HostGuestPortrait>): Input? {
        val people = prepared.orEmpty()
        if (people.isNotEmpty() && !currentRoster(people)) return null
        val remoteIds = crossHostGuests(speaker, people.map { it.id })
        if (remoteIds.size > MAX_CROSS_HOST_GUESTS || input.map { it.memberId } != remoteIds) return null
        val remote = people.associateBy(GroupMember::id)
        val subjects = linkedMapOf<GroupMember, PortraitSubject>()
        for (item in input) {
            val member = remote.getValue(item.memberId)
            subjects[member] = item.subject(member) ?: return null
        }
        return Input(people, subjects)
    }

    fun accept(input: Input) {
        approved = input.people
        guestInputs = input.guests
    }

    fun guestConsentCurrent(): Boolean = approved.isEmpty() || currentRoster(approved)

    override suspend fun readGuest(member: GroupMember): PortraitSubject {
        currentCoroutineContext().ensureActive()
        if (!guestConsentCurrent()) throw ExpressionProblem(ExpressionProblem.PORTRAIT)
        return guestInputs.remove(member) ?: throw ExpressionProblem(ExpressionProblem.PORTRAIT)
    }

    fun release() {
        guestInputs.clear()
        approved = emptyList()
    }
}
