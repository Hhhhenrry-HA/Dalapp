package com.henry.dalapp.feature.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.GroupProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GroupChatPresentationTest {
    @Test fun longMessageIsNotSkippedAndFollowingOpensFirstNewMessage() {
        val long = GroupEvent(text = "Long")
        val events = listOf(long, GroupEvent(text = "First"), GroupEvent(text = "Second"))

        assertNull(groupFollowIndex(events, long.id, tailEnd = 1001, viewportEnd = 600))
        assertNull(groupFollowIndex(events, long.id, tailEnd = null, viewportEnd = 600))
        assertEquals(1, groupFollowIndex(events, long.id, tailEnd = 600, viewportEnd = 600))
    }
    @Test fun unreadBadgeOnlyCountsAssistantMessagesAfterReadPosition() {
        val assistant = GroupMember("a", "A", "phone")
        val profile = GroupEvent(profile = GroupProfile("Group", listOf(assistant)))
        val read = GroupEvent(sender = assistant, text = "Reading")
        val progress = GroupEvent(sender = assistant, text = "Checking", progress = true)
        val reply = GroupEvent(sender = assistant, text = "Done")
        val events = listOf(profile, read, GroupEvent(text = "Owner"), progress, profile.copy(id = "edit"), reply)

        assertEquals(listOf(3, 5), groupUnreadMessages(events, read.id))
        assertEquals(listOf(5), groupUnreadMessages(events, progress.id))
        assertEquals(emptyList<Int>(), groupUnreadMessages(events, "previous-generation"))
    }

    @Test fun groupMentionsRecognizeBothInputWidthsWithoutTreatingPastedTextAsAMarker() {
        val previous = "前后"
        assertEquals(1, groupMentionInsertion(previous, TextFieldValue("前@后", TextRange(2))))
        assertEquals(1, groupMentionInsertion(previous, TextFieldValue("前＠后", TextRange(2))))
        assertNull(groupMentionInsertion(previous, TextFieldValue("前＠名字后", TextRange(4))))
        assertNull(groupMentionInsertion(previous, TextFieldValue("另＠后", TextRange(2))))
    }
}
