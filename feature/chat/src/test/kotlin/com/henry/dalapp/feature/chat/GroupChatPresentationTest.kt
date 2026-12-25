package com.henry.dalapp.feature.chat

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.GroupProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GroupChatPresentationTest {
    private val member = GroupMember("a", "A", "phone")
    private val previous = GroupEvent(sender = member, text = "Long previous reply")
    private val question = GroupEvent(text = "New question")
    private val first = GroupEvent(sender = member, text = "First", progress = true)
    private val second = GroupEvent(sender = member, text = "Second")

    @Test fun longMessageIsNotSkippedAndFollowingOpensFirstNewMessage() {
        val events = listOf(previous, first, second)
        val scroll = GroupScrollState()
        scroll.settled(null, previous.id, atEnd = false)
        scroll.appended(events, previous.id, moving = false)
        assertNull(scroll.target)

        scroll.settled(null, previous.id, atEnd = true)
        scroll.appended(events, previous.id, moving = true)
        assertNull(scroll.target)

        scroll.settled(null, previous.id, atEnd = true)
        scroll.appended(events, previous.id, moving = false)
        val opening = checkNotNull(scroll.target)
        assertEquals(first.id, opening.id)
        assertEquals(180, opening.alignmentDelta(180, 1600, 600, 12, true, true))
        scroll.settled(opening, second.id, atEnd = false)
        assertNull(scroll.target)
    }
    @Test fun unreadBadgeOnlyCountsAssistantMessagesAfterReadPosition() {
        val assistant = GroupMember("a", "A", "phone")
        val profile = GroupEvent(profile = GroupProfile("Group", listOf(assistant)))
        val read = GroupEvent(sender = assistant, text = "Reading")
        val progress = GroupEvent(sender = assistant, text = "Checking", progress = true)
        val reply = GroupEvent(sender = assistant, text = "Done")
        val events = listOf(profile, read, GroupEvent(text = "Owner"), progress, profile.copy(id = "edit"), reply)

        assertEquals(listOf(5), groupUnreadMessages(events, read.id))
        assertEquals(listOf(5), groupUnreadMessages(events, progress.id))
        assertEquals(emptyList<Int>(), groupUnreadMessages(events, "previous-generation"))
    }

    @Test fun readingEarlierHistoryDoesNotMoveTheSeenBoundaryBackwards() {
        val positions = ChatReadingPositions()
        val events = listOf(previous, first, second)
        positions.markSeen("g", ReplyMarker(second.id, 0), 2)
        positions.rememberAnchor("g", TranscriptAnchor(previous.id, 42, following = false))
        assertEquals(previous.id, positions.anchor("g")?.id)
        assertEquals(emptyList<Int>(), groupUnreadMessages(events, positions["g"]?.id))
        val next = GroupEvent(sender = member, text = "Next")
        assertEquals(listOf(3), groupUnreadMessages(events + next, positions["g"]?.id))
        positions.forget("g")
        assertNull(positions["g"])
        assertNull(positions.anchor("g"))
    }

    @Test fun groupMentionsRecognizeBothInputWidthsWithoutTreatingPastedTextAsAMarker() {
        val previous = "前后"
        assertEquals(1, groupMentionInsertion(previous, TextFieldValue("前@后", TextRange(2))))
        assertEquals(1, groupMentionInsertion(previous, TextFieldValue("前＠后", TextRange(2))))
        assertNull(groupMentionInsertion(previous, TextFieldValue("前＠名字后", TextRange(4))))
        assertNull(groupMentionInsertion(previous, TextFieldValue("另＠后", TextRange(2))))
    }

    @Test fun sendSurvivesFlingAndImmediateRepliesWhetherBatchedOrNot() {
        for (batched in listOf(false, true)) {
            val scroll = GroupScrollState()
            val sent = listOf(previous, question)
            if (batched) {
                scroll.appended(sent + first + second, previous.id, moving = false)
            } else {
                scroll.appended(sent, previous.id, moving = true)
                scroll.onPreScroll(Offset(0f, 30f), NestedScrollSource.SideEffect)
                scroll.appended(sent + first, question.id, moving = false)
                scroll.appended(sent + first + second, first.id, moving = false)
            }
            val target = checkNotNull(scroll.target)
            assertEquals(question.id, target.id)
            // A seek places the short question at the top with a reply below it. Move back to
            // align the question, not the last visible reply, with the padded bottom.
            val delta = target.alignmentDelta(0, 96, 600, 12, true, true)
            assertEquals(-492, delta)
            assertEquals(0, target.alignmentDelta(-delta, 96, 600, 12, true, true))
            scroll.settled(target, second.id, atEnd = false)
            assertEquals(question.id, scroll.target?.id)
        }
    }

    @Test fun lateImageAndViewportChangesRecomputeFromMeasuredBottomUntilManualScroll() {
        val scroll = GroupScrollState()
        scroll.appended(listOf(previous, question), previous.id, moving = false)
        scroll.settled(scroll.target, question.id, atEnd = true)
        val pin = checkNotNull(scroll.target)
        assertEquals(164, pin.alignmentDelta(492, 260, 600, 12, true, true))
        assertEquals(140, pin.alignmentDelta(328, 260, 460, 12, true, true))
        assertEquals(0, pin.alignmentDelta(188, 260, 460, 12, true, false))

        scroll.onPreScroll(Offset(0f, 20f), NestedScrollSource.UserInput)
        scroll.settled(pin, question.id, atEnd = true) // Late completion must not undo the drag.
        scroll.appended(listOf(previous, question, first), question.id, moving = false)
        assertNull(scroll.target)
    }

    @Test fun interruptedSearchDoesNotReplayAndNewSendSupersedesAnOlderJump() {
        val scroll = GroupScrollState()
        scroll.open(previous.id, search = true)
        val search = checkNotNull(scroll.target)
        scroll.onPreScroll(Offset(0f, -18f), NestedScrollSource.UserInput)
        scroll.appended(listOf(previous, first), previous.id, moving = false)
        assertNull(scroll.target)

        scroll.open(first.id)
        val later = GroupEvent(text = "Another question")
        scroll.appended(listOf(previous, first, question, second, later), first.id, moving = false)
        scroll.settled(search, later.id, atEnd = false)
        assertEquals(later.id, scroll.target?.id)
    }

    @Test fun enteringAtLatestCorrectsTheLastLineAfterMeasurement() {
        val events = listOf(previous, second)
        for (anchor in listOf(null, TranscriptAnchor(previous.id, 42, true), TranscriptAnchor("gone", 42, false))) {
            val scroll = GroupScrollState()
            scroll.enter(events, anchor)
            val target = checkNotNull(scroll.target)
            assertEquals(second.id, target.id)
            assertEquals(24, target.alignmentDelta(12, 600, 600, 12, true, true))
            scroll.settled(target, second.id, atEnd = true)
            assertEquals(24, checkNotNull(scroll.target).alignmentDelta(-12, 600, 576, 12, true, true))
        }
    }

    @Test fun restoringAnEarlierMessageKeepsItsOffsetUntilAnExplicitJump() {
        val scroll = GroupScrollState()
        scroll.enter(listOf(previous, first, second), TranscriptAnchor(previous.id, offset = 88, following = false))
        val restored = checkNotNull(scroll.target)
        assertEquals(previous.id, restored.id)
        assertEquals(88, restored.alignmentDelta(0, 600, 480, 12, true, true))
        assertEquals(0, restored.alignmentDelta(-88, 600, 480, 12, true, true))
        scroll.open(first.id, search = true)
        val searched = checkNotNull(scroll.target)
        assertEquals(first.id, searched.id)
        assertEquals(0, searched.alignmentDelta(0, 600, 480, 12, true, true))
        scroll.latest(second.id)
        assertEquals(second.id, scroll.target?.id)
    }

    @Test fun latestReachesTheBottomOfAPartlyVisibleLongRowAndClampsAtListEdges() {
        val scroll = GroupScrollState()
        scroll.latest(previous.id)
        val end = checkNotNull(scroll.target)
        assertEquals(1012, end.alignmentDelta(200, 1400, 600, 12, true, true))
        assertEquals(0, end.alignmentDelta(0, 96, 600, 12, false, true))
        scroll.open(first.id)
        assertEquals(0, checkNotNull(scroll.target).alignmentDelta(400, 188, 600, 12, true, false))
    }
}
