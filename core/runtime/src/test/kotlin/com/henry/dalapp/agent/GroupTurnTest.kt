package com.henry.dalapp.agent

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class GroupTurnTest {
    private val phone = GroupMember("a", "Sam", "phone")
    private val server = GroupMember("b", "Sam", "server")
    private val profile = GroupProfile("Review", listOf(phone, server))
    private val created = GroupEvent(profile = profile)
    private val trigger = GroupEvent(text = "Review", mentions = listOf(phone.id))
    private val thread = GroupThread("room", listOf(created, trigger))
    private val input = GroupInput(thread, phone.id, trigger.id)

    @Test fun onlySelectedIdentityCanRespondAndPlainReplyEndsRelay() {
        val plain = trigger.copy(text = "@Sam", mentions = emptyList())
        assertTrue(runCatching { GroupTurn(input.copy(thread = thread.copy(events = listOf(created, plain)))) }.isFailure)
        assertTrue(runCatching { GroupTurn(input.copy(memberId = server.id)) }.isFailure)
        val answer = AgentMessage(role = MessageRole.ASSISTANT, content = "@Sam")
        assertEquals(GroupOutput(answer.content, emptyList(), trigger.id), GroupTurn(input).result(listOf(answer)))
    }

    @Test fun structuredMentionRejectsNamesSelfAndUnknownIds() = runTest {
        val turn = GroupTurn(input)
        val tool = turn.tool()
        fun args(id: String) = buildJsonObject {
            put("text", "Review")
            put("mentions", JsonArray(listOf(JsonPrimitive(id), JsonPrimitive(id))))
        }
        for (id in listOf(phone.name, phone.id, "missing")) {
            assertEquals(ToolOutcomeStatus.FAILED, tool.execute(args(id)).status)
        }
        assertTrue(tool.concludesTurn)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, tool.execute(args(server.id)).status)
        assertEquals(GroupOutput("Review", listOf(server.id), trigger.id), turn.result(emptyList()))
        assertEquals(ToolOutcomeStatus.FAILED, tool.execute(args(server.id)).status)
    }

    @Test fun editingRosterPreservesPrefixAndPeersDoNotSeePrivateWork() {
        val first = GroupTurn(input)
        val original = first.history(emptyList())
        val receipt = AgentMessage(role = MessageRole.ASSISTANT, content = "private")
        val work = GroupWork(trigger.id, listOf(first.question, receipt))
        val reply = GroupEvent(sender = phone, text = "public", triggerId = trigger.id, mentions = listOf(server.id))
        val updated = GroupEvent(profile = profile.copy(title = "Next", announcement = "new", members = listOf(phone, server.copy(name = "Lee"))))
        val next = GroupEvent(text = "Next", mentions = listOf(phone.id))
        val extended = thread.copy(events = thread.events + listOf(reply, updated, next))
        val second = GroupTurn(GroupInput(extended, phone.id, next.id))
        assertEquals(first.prompt("base", true), second.prompt("base", true))
        assertEquals(first.tool().definition, second.tool().definition)
        assertEquals(original + receipt, second.history(listOf(work)).take(original.size + 1))
        val peer = GroupTurn(GroupInput(extended, server.id, reply.id)).history(emptyList())
        assertFalse(peer.any { it.id == receipt.id })
        val row = AgentJson.parseToJsonElement(peer[2].content).jsonObject
        assertEquals(JsonPrimitive(phone.id), row.getValue("assistant").jsonObject["id"])
        assertEquals(JsonPrimitive(reply.text), row["text"])
        assertFalse("owner" in row)
    }

    @Test fun serverSnapshotCarriesNamesOnly() {
        val file = MessageAttachment(name = "review.txt", mimeType = "text/plain", localPath = "/phone/review.txt")
        val local = input.copy(thread = thread.copy(events = listOf(created, trigger.copy(attachments = listOf(file)))))
        val remote = local.forServer().thread.events.last()
        assertTrue(remote.attachments.isEmpty())
        assertEquals(listOf(file.name), remote.attachmentNames)
        assertEquals(file, local.thread.events.last().attachments.single())
    }
}
