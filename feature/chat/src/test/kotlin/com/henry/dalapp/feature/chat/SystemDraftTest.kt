package com.henry.dalapp.feature.chat

import android.net.Uri
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SystemDraftTest {
    @Test
    fun `offer keeps first draft and requires matching consume`() {
        val inbox = SystemDraftInbox()
        val first = SystemDraft("phone", "one")
        val second = SystemDraft("phone", "two")

        assertTrue(inbox.offer(first))
        assertTrue(inbox.offer(second))
        assertEquals("one\ntwo", inbox.peek("phone")?.text)
        assertEquals(first.files + second.files, inbox.peek("phone")?.files)
        assertNull(inbox.consume("phone", first.id))
        assertEquals(second.id, inbox.consume("phone", second.id)?.id)
        assertNull(inbox.peek("phone"))
    }

    @Test
    fun `invalid action and blank target are rejected`() {
        val inbox = SystemDraftInbox()
        assertFalse(inbox.offer(SystemDraft("", "text")))
        assertFalse(inbox.offer(SystemDraft("phone", action = "send")))
    }

    @Test
    fun `draft retains text files action and generated identity`() {
        val draft = SystemDraft("phone", "text", listOf(Uri.parse("content://one")), "camera")
        assertEquals("phone", draft.target)
        assertEquals("text", draft.text)
        assertEquals("content://one", draft.files.single().toString())
        assertEquals("camera", draft.action)
        assertTrue(draft.id.isNotBlank())
    }
}
