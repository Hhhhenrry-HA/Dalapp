package com.henry.dalapp.server

import com.henry.dalapp.agent.ExpressionApproval
import com.henry.dalapp.agent.ExpressionPart
import com.henry.dalapp.agent.ExpressionProblem
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.agent.PortraitSubject
import com.henry.dalapp.agent.SELF_SUBJECT
import com.henry.dalapp.agent.SEND_EXPRESSION
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.host.HostGuestPortrait
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.host.MAX_CROSS_HOST_GUESTS
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class ServerRunApprovalsTest {
    private fun uuid() = UUID.randomUUID().toString()
    private val host = HostedId(uuid(), uuid())
    private val speaker = GroupMember(host.key, "Speaker", "server")
    private val sameHost = GroupMember(host.copy(assistant = uuid()).key, "Peer", "server")
    private val otherHost = GroupMember(HostedId(uuid(), uuid()).key, "Guest", "other server")
    private val phone = GroupMember(uuid(), "Guest", "phone")
    private val roster = listOf(speaker, sameHost, otherHost, phone)
    private val call = ToolCall("call", SEND_EXPRESSION, "{}")
    private val definition = ToolDefinition(SEND_EXPRESSION, "", buildJsonObject {}, readOnly = false)
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jSioAAAAASUVORK5CYII=")

    private fun preview(ids: List<String>) = HostWire.json.encodeToJsonElement(ExpressionApproval.serializer(),
        ExpressionApproval(image = ImageGenProvider.GPT_RESPONSES, imageHost = "images.example", parts = listOf(ExpressionPart(ExpressionPart.IMAGE, "scene", ids))),
    ).jsonObject

    @Test fun onlyApprovedExternalSubjectsAreReadOnceByExactIdentity() = runTest {
        var current = true
        val photo = PortraitRef.from(png).attachment(png)
        val external = HostGuestPortrait.from(otherHost, PortraitSubject(otherHost.name, "blue hair", listOf(photo)))
        val blank = HostGuestPortrait.from(phone, PortraitSubject(phone.name, "green eyes", emptyList()))
        val state = ServerRunApprovals(host, roster, true, {
            assertEquals(listOf(sameHost, otherHost, phone), it)
            current
        }) { waiting, _, _ ->
            assertNull(waiting.validate(listOf(external)))
            assertNull(waiting.validate(listOf(external, blank.copy(memberId = sameHost.id))))
            val corrupt = external.copy(photo = external.photo!!.copy(data = Base64.getEncoder().encodeToString(ByteArray(png.size))))
            assertNull(waiting.validate(listOf(corrupt, blank)))
            waiting.accept(checkNotNull(waiting.validate(listOf(external, blank))))
            com.henry.dalapp.agent.ApprovalDecision(true)
        }
        assertTrue(state.requestPreparedApproval(call, definition, preview(listOf(SELF_SUBJECT, sameHost.id, otherHost.id, phone.id))))
        assertTrue(runCatching { state.readGuest(otherHost.copy(name = "Imposter")) }.exceptionOrNull() is ExpressionProblem)
        val imported = state.readGuest(otherHost)
        assertEquals("blue hair", imported.appearance)
        assertEquals("", imported.references.single().localPath)
        assertArrayEquals(png, imported.references.single().contentSource!!.invoke())
        assertTrue(runCatching { state.readGuest(otherHost) }.exceptionOrNull() is ExpressionProblem)
        current = false
        assertFalse(state.guestConsentCurrent())
        assertTrue(runCatching { state.readGuest(phone) }.exceptionOrNull() is ExpressionProblem)
        state.release()
        assertTrue(runCatching { state.readGuest(phone) }.exceptionOrNull() is ExpressionProblem)
    }

    @Test fun forgedMemberOrPeerTriggeredSceneCannotRequestPrivateInput() = runTest {
        val state = ServerRunApprovals(host, roster, false, { true }) { _, _, _ -> error("Unapproved disclosure") }
        assertTrue(runCatching { state.requestPreparedApproval(call, definition, preview(listOf(otherHost.id))) }
            .exceptionOrNull() is ExpressionProblem)
        val allowed = ServerRunApprovals(host, roster, true, { true }) { _, _, _ -> error("Unknown member") }
        assertTrue(runCatching { allowed.requestPreparedApproval(call, definition, preview(listOf(uuid()))) }
            .exceptionOrNull() is ExpressionProblem)
    }

    @Test fun privateInputExistsOnlyOnABoundedPositiveGroupApprovalFrame() {
        val guest = HostGuestPortrait(otherHost.id, "appearance")
        val approved = HostRequest("approve", host.server, assistantId = host.assistant, runId = uuid(), groupId = uuid(),
            approvalId = uuid(), approved = true, guestPortraits = listOf(guest))
        assertTrue(validGroupRequest(approved))
        assertFalse(validGroupRequest(approved.copy(action = "groupRun")))
        assertFalse(validGroupRequest(approved.copy(approved = false)))
        assertFalse(validGroupRequest(approved.copy(groupId = "")))
        assertFalse(validGroupRequest(approved.copy(guestPortraits = List(MAX_CROSS_HOST_GUESTS + 1) { guest })))
    }
}
