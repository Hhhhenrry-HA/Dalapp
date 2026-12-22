package com.henry.dalapp.storage

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ConversationNotice
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.modelUserText
import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationNoticeStorageTest {
    @Test fun persistedNoticeRoundTripsWithoutChangingTheOriginalTextColumn() {
        val question = AgentMessage(role = MessageRole.USER, content = "Continue this",
            conversationNotice = ConversationNotice("group:other", "Old title", 1234))
        val row = question.toEntity("assistant", 7)
        val reopened = row.toDomain()
        assertEquals(question.content, row.content)
        assertEquals(question.conversationNotice, reopened.conversationNotice)
        assertEquals(question.modelUserText(), reopened.modelUserText())
    }
}
