package com.henry.dalapp.feature.chat

import org.junit.Test
import org.junit.Assert.*

class SystemDraftTest {
    @Test
    fun `offer keeps first draft and requires matching consume`() {
        val inbox = SystemDraftInbox()
        val first = SystemDraft("phone", "one")
        val second = SystemDraft("phone", "two")

        assertTrue(inbox.offer(first))
        assertFalse(inbox.offer(second))
        assertEquals(first, inbox.state.value["phone"])
        assertNull(inbox.consume("phone", second.id))
        assertEquals(first, inbox.consume("phone", first.id))
        assertTrue(inbox.offer(second))
        assertEquals(second, inbox.consume("phone", second.id))
        assertTrue(inbox.state.value.isEmpty())
    }

    @Test
    fun `invalid action and blank target are rejected`() {
        val inbox = SystemDraftInbox()
        assertFalse(inbox.offer(SystemDraft("", "text")))
        assertFalse(inbox.offer(SystemDraft("phone", action = "send")))
    }

    @Test
    fun independentTargetsNeverConsumeEachOthersContent() {
        val inbox = SystemDraftInbox()
        val voice = SystemDraft("a", action = "voice")
        val group = SystemDraft("group:b", "hello")
        assertTrue(inbox.offer(voice))
        assertTrue(inbox.offer(group))
        assertNull(inbox.consume(group.target, voice.id))
        assertEquals(group, inbox.consume(group.target, group.id))
        assertEquals(voice, inbox.state.value[voice.target])
    }
}
