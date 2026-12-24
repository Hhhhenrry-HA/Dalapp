package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReplyKind
import com.henry.dalapp.agent.ReplyLayout
import com.henry.dalapp.agent.ReplyPart
import com.henry.dalapp.agent.VoiceBinding
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.speech.TtsConfig
import com.henry.dalapp.speech.TtsProvider
import com.henry.dalapp.storage.HostDevice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatSpeechTest {
    @Test fun authoredTextExcludesSuccessfulAndFailedVoiceLines() {
        val voice = MessageAttachment(name = "voice.mp3", mimeType = "audio/mpeg", localPath = "original.mp3", transcript = "spoken")
        val written = "written"
        val mixed = AgentMessage(role = MessageRole.ASSISTANT, content = written, attachments = listOf(voice),
            expression = ReplyLayout(listOf(ReplyPart(ReplyKind.VOICE), ReplyPart(ReplyKind.TEXT, written.length))))
        assertEquals(ChatWrittenReply(mixed.id, written, "friend"), mixed.writtenForSpeech("friend"))
        assertNull(mixed.copy(content = "", expression = ReplyLayout(listOf(ReplyPart(ReplyKind.VOICE)))).writtenForSpeech("friend"))
        assertNull(mixed.copy(isStreaming = true).writtenForSpeech("friend"))
        val group = GroupEvent(sender = GroupMember("member", "Name", "Device"), text = "spoken\n\nwritten",
            expression = ReplyLayout(listOf(ReplyPart(ReplyKind.VOICE_FAILED, 6), ReplyPart(ReplyKind.TEXT, written.length))))
        assertEquals(ChatWrittenReply(group.id, written, "member"), group.writtenForSpeech())
        assertNull(group.copy(text = "spoken", expression = ReplyLayout(listOf(ReplyPart(ReplyKind.VOICE_FAILED, 6)))).writtenForSpeech())
        assertNull(group.copy(sender = null).writtenForSpeech())
    }

    @Test fun sameDisplayNamesAndAssistantIdsOnDifferentHostsResolveTheirOwnVoiceOnly() {
        val assistantId = "00000000-0000-0000-0000-000000000001"
        val first = HostedId("00000000-0000-0000-0000-000000000002", assistantId)
        val second = HostedId("00000000-0000-0000-0000-000000000003", assistantId)
        fun device(id: HostedId, voice: String, paired: Boolean = true) = HostDevice(
            sshId = id.server, name = "same device alias", serverId = id.server, paired = paired,
            grants = emptyMap(), user = null, assistants = listOf(HostAssistant(id.assistant, "same friend name", "model",
                expression = FriendExpression(voice = VoiceBinding(TtsProvider.FISH_AUDIO, voice)))),
        )
        val a = device(first, "first")
        val b = device(second, "second")
        val phone = TtsConfig(TtsProvider.FISH_AUDIO, baseUrl = "https://phone.invalid", apiKey = "phone-key")
        val roster = listOf(b, a, device(first, "unpaired", paired = false))
        assertEquals(ChatReadVoice.Ready(phone.copy(voiceId = "first")), chatReadVoice(hostedSpeechProfile(roster, first), phone))
        assertEquals(ChatReadVoice.Ready(phone.copy(voiceId = "second")), chatReadVoice(hostedSpeechProfile(roster, second), phone))
        assertEquals(ChatReadVoice.Unavailable.AUTHOR, chatReadVoice(hostedSpeechProfile(listOf(b), first), phone))
        assertEquals(ChatReadVoice.Unavailable.CHANNEL, chatReadVoice(hostedSpeechProfile(roster, first), TtsConfig()))
        assertEquals(ChatReadVoice.Unavailable.SETTINGS, chatReadVoice(hostedSpeechProfile(roster, first), phone.copy(apiKey = "")))
        assertEquals(ChatReadVoice.Ready(TtsConfig()), chatReadVoice(FriendExpression(), TtsConfig()))
    }

    @Test fun visibleGroupReadsTwoAuthorsInOrderAndNeverInterruptsTheFirst() = runTest {
        val route = ChatReadingRoute(ChatVoiceOutput({ false }, {}), "group:first")
        val started = mutableListOf<String?>()
        val firstDone = CompletableDeferred<Unit>()
        val queue = ChatReadQueue(this, { request, _ ->
            started.add(request.line.owner)
            if (request.line.id == "first") firstDone.await()
        }, {})
        val first = ChatReadRequest(route, ChatWrittenReply("first", "body", "owner-a"))
        val second = ChatReadRequest(route, ChatWrittenReply("second", "body", "owner-b"))
        queue.submit(first, automatic = true)
        runCurrent()
        queue.submit(second, automatic = true)
        queue.submit(second, automatic = true)
        runCurrent()
        assertEquals(listOf("owner-a"), started)
        assertEquals("first", queue.speakingId.value)
        firstDone.complete(Unit)
        runCurrent()
        assertEquals(listOf("owner-a", "owner-b"), started)
        assertNull(queue.speakingId.value)
    }

    @Test fun switchingRoutesOrManuallyStoppingDropsQueuedAudioWithoutAffectingTheNewRoute() = runTest {
        val oldRoute = ChatReadingRoute(ChatVoiceOutput({ false }, {}), "group:first")
        val nextRoute = ChatReadingRoute(ChatVoiceOutput({ false }, {}), "group:second")
        val starts = mutableListOf<Pair<String, String?>>()
        val playing = CompletableDeferred<Unit>()
        val queue = ChatReadQueue(this, { request, _ ->
            starts.add(request.route.conversation to request.line.owner)
            playing.await()
        }, {})
        val old = ChatReadRequest(oldRoute, ChatWrittenReply("same-id", "old message", "old owner"))
        val next = ChatReadRequest(nextRoute, ChatWrittenReply("same-id", "new message", "new owner"))
        queue.submit(old, automatic = true)
        runCurrent()
        queue.submit(old.copy(line = old.line.copy(id = "other")), automatic = true)
        queue.submit(next, automatic = true) // A reply from a different route cannot join this queue.
        queue.stop() // Leave the original route.
        queue.submit(next, automatic = false)
        runCurrent()
        queue.submit(next, automatic = false) // Tap the speaking row again to stop.
        runCurrent()
        assertEquals(listOf("group:first" to "old owner", "group:second" to "new owner"), starts)
        assertNull(queue.speakingId.value)
    }
}
