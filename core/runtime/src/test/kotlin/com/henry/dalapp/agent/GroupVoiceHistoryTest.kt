package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class GroupVoiceHistoryTest {
    private val speaker = GroupMember("speaker", "Lin", "phone")
    private val peer = GroupMember("peer", "Qiao", "VPS")
    private val profile = GroupEvent(profile = GroupProfile("Project", listOf(speaker, peer)))
    private val question = GroupEvent(text = "Say it aloud", mentions = listOf(speaker.id))
    private val voice = MessageAttachment(name = "reply.mp3", mimeType = "audio/mpeg", localPath = "/private/audio", transcript = "会面时间是三点。")
    private val privateVoice = voice.copy(id = "private", name = "user.mp3", transcript = "Private upload")
    private val unrelated = voice.copy(id = "document", name = "note.txt", mimeType = "text/plain", transcript = "Not spoken")
    private val published = GroupEvent(sender = speaker, triggerId = question.id, attachments = listOf(voice, unrelated))
    private val followUp = GroupEvent(text = "When is the meeting?", mentions = listOf(peer.id), replyTo = published.id,
        attachments = listOf(privateVoice))
    private val thread = GroupThread("room", listOf(profile, question, published, followUp))

    @Test fun peersReceiveOnlyPublishedVoiceTextWithTheOriginalSpeaker() {
        val input = GroupInput(thread, peer.id, followUp.id)
        val remote = AgentJson.decodeFromString<GroupInput>(AgentJson.encodeToString(GroupInput.serializer(), input.forServer()))
        assertEquals(remote, remote.forServer())
        assertTrue(remote.thread.events.all { it.attachments.isEmpty() })
        assertEquals(listOf(voice.name, unrelated.name), remote.thread.events[2].attachmentNames)
        assertEquals(listOf(voice.transcript), remote.thread.events[2].voiceTranscripts)
        assertTrue(remote.thread.events.last().voiceTranscripts.isEmpty())
        val ledger = GroupHistory()
        assertTrue(remote.thread.events.all(ledger::append))
        for (projected in listOf(input, remote)) {
            val history = GroupTurn(projected).history(emptyList())
            val voiceRow = AgentJson.parseToJsonElement(history[2].content).jsonObject
            assertEquals(JsonPrimitive(speaker.id), voiceRow.getValue("assistant").jsonObject["id"])
            assertEquals(JsonArray(listOf(JsonPrimitive(voice.transcript))), voiceRow["voiceTranscripts"])
            assertFalse("owner" in voiceRow)
            val userRow = AgentJson.parseToJsonElement(history[3].content).jsonObject
            assertFalse("voiceTranscripts" in userRow)
        }
    }

    @Test fun aSpeakersPrivateToolBatchAndItsPublicVoiceAreNotReplayedTwice() {
        val first = GroupTurn(GroupInput(thread.copy(events = listOf(profile, question)), speaker.id, question.id))
        val next = followUp.copy(mentions = listOf(speaker.id))
        val input = GroupInput(thread.copy(events = listOf(profile, question, published, next)), speaker.id, next.id)
        val call = ToolCall("speak", GENERATE_SPEECH_TOOL, "{}")
        val batch = GroupWork(question.id, listOf(first.question,
            AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call)),
            AgentMessage(role = MessageRole.TOOL, toolName = call.name, toolCallId = call.id,
                toolStatus = ToolOutcomeStatus.SUCCEEDED, attachments = listOf(voice))))
        for (projected in listOf(input, input.forServer())) {
            val messages = GroupTurn(projected).history(listOf(batch))
            val marker = messages.single { it.id.endsWith(published.id) }
            assertEquals(JsonPrimitive(question.id), AgentJson.parseToJsonElement(marker.content).jsonObject["published"])
            assertFalse("voiceTranscripts" in AgentJson.parseToJsonElement(marker.content).jsonObject)
            assertEquals(1, messages.sumOf { row -> row.attachments.count { it.id == voice.id } })
        }
    }

    @Test fun aUserEventCannotClaimProjectedAssistantVoice() {
        val ledger = GroupHistory()
        assertTrue(ledger.append(profile))
        assertFalse(ledger.append(followUp.copy(replyTo = null, attachments = emptyList(),
            attachmentNames = listOf(privateVoice.name), voiceTranscripts = listOf(privateVoice.transcript))))
    }
}
