package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.GroupProfile
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.PreviewKind
import com.henry.dalapp.agent.ReplyKind
import com.henry.dalapp.agent.ReplyLayout
import com.henry.dalapp.agent.ReplyPart
import com.henry.dalapp.agent.messagePreview
import org.junit.Assert.*
import org.junit.Test

class GroupVoiceExcerptTest {
    private val speaker = GroupMember("speaker", "Lin", "Phone")
    private val first = MessageAttachment(name = "first.mp3", mimeType = "audio/mpeg", localPath = "/audio/first",
        transcript = "Let's meet on Friday.")
    private val second = first.copy(id = "second", name = "second.wav", mimeType = "audio/wav", transcript = "Bring the prototype.")
    private val event = GroupEvent(sender = speaker, attachments = listOf(first, second))

    @Test fun aPureVoiceQuoteUsesTheSpokenTextButWrittenTextTakesPrecedence() {
        assertEquals(first.transcript, event.groupExcerptText())
        assertEquals("The plan", event.copy(text = "The plan").groupExcerptText())
        assertNull(event.copy(sender = null).groupExcerptText())
    }

    @Test fun onlyDistantPublicRepliesGetAnAnchorAndVoiceReplicasKeepTheirKind() {
        val voice = GroupEvent(sender = speaker, attachmentNames = listOf(first.name), voiceTranscripts = listOf(first.transcript),
            expression = ReplyLayout(listOf(ReplyPart(ReplyKind.VOICE))))
        val progress = GroupEvent(sender = speaker, text = "Working", progress = true)
        val adjacent = GroupEvent(sender = speaker, text = "Immediately after", replyTo = voice.id)
        val distant = GroupEvent(sender = speaker, text = "Later", replyTo = voice.id)
        val dangling = GroupEvent(text = "Missing", replyTo = "not in history")
        assertEquals(mapOf(distant.id to voice), distantGroupQuotes(listOf(voice, progress, adjacent, distant, dangling)))
        val preview = messagePreview(voice.text, null, voice.attachmentNames.first(), voice.expression)
        assertEquals(PreviewKind.VOICE to "", preview)
        assertEquals(first.transcript, voice.groupSearchExcerpt("FRIDAY"))
    }

    @Test fun searchReturnsTheMatchingTranscriptEvenWhenThereIsWrittenText() {
        val message = event.copy(text = "The plan")
        assertEquals(second.transcript, message.groupSearchExcerpt("PROTOTYPE"))
        assertEquals(message.text, message.groupSearchExcerpt("plan"))
        assertEquals(message.text, message.groupSearchExcerpt("Lin"))
        assertNull(message.groupSearchExcerpt("Monday"))
        assertNull(message.copy(sender = null).groupSearchExcerpt("Friday"))
        assertNull(message.copy(progress = true).groupSearchExcerpt("plan"))
        val mention = GroupEvent(mentions = listOf(speaker.id))
        assertEquals("@${speaker.name}", mention.groupSearchExcerpt("@Lin", listOf(speaker)))
        assertNull(GroupEvent(profile = GroupProfile("Friday", listOf(speaker))).groupSearchExcerpt("Friday"))
    }
}
