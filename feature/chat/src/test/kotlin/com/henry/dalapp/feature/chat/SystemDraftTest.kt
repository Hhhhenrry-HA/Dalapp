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
        assertTrue(inbox.offer(second))
        assertEquals(first, inbox.state.value["phone"])
        assertNull(inbox.consume("phone", second.id))
        assertEquals(first, inbox.consume("phone", first.id))
        assertEquals(second, inbox.state.value["phone"])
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
    fun boundedQueueRejectsOverflowWithoutReplacingAcceptedContent() {
        val inbox = SystemDraftInbox()
        val requests = List(5) { SystemDraft("group:1", it.toString()) }
        requests.take(4).forEach { assertTrue(inbox.offer(it)) }
        assertFalse(inbox.offer(requests.last()))
        requests.take(4).forEach { assertEquals(it, inbox.consume(it.target, it.id)) }
        assertTrue(inbox.offer(requests.last()))
    }

    @Test fun recreationPreservesAcceptedContentButNeverReplaysLaunchesOrResurrectsConsumedItems() {
        val original = SystemDraftInbox()
        val first = SystemDraft("phone", "one")
        val second = SystemDraft("phone", "two")
        val group = SystemDraft("group:team", "group text")
        listOf(first, second, group, SystemDraft("other", action = "camera")).forEach { assertTrue(original.offer(it)) }
        val saved = original.snapshot()
        assertEquals(first, original.consume(first.target, first.id))
        original.restore(saved)
        assertEquals(second, original.state.value[first.target])
        val restored = SystemDraftInbox().apply { restore(saved) }
        assertEquals(setOf(first.target, group.target), restored.state.value.keys)
        assertEquals(first, restored.consume(first.target, first.id))
        assertEquals(second, restored.state.value[first.target])
        restored.remove(first.target)
        assertEquals(mapOf(group.target to group), restored.state.value)
        assertFalse(restored.offer(first.copy(text = "x".repeat(MAX_SAVED_UNITS))))
        assertEquals(group, restored.consume(group.target, group.id))
    }

    @Test fun recreatedProducerCanTransferItsExistingRequestWithoutDuplicatingOrRetargetingIt() {
        val original = SystemDraftInbox()
        val request = SystemDraft("group:team", "draft", id = "request-a")
        val earlier = SystemDraft(request.target, "earlier")
        assertTrue(original.offer(earlier))
        assertTrue(original.offer(request))

        val recreated = SystemDraftInbox().apply { restore(original.snapshot()) }
        assertTrue(recreated.offer(request))
        assertFalse(recreated.offer(request.copy(target = "phone")))
        assertFalse(recreated.offer(request.copy(text = "different")))
        assertFalse(recreated.isHead(request))
        assertEquals(earlier, recreated.consume(earlier.target, earlier.id))
        assertTrue(recreated.isHead(request))
        assertEquals(request, recreated.consume(request.target, request.id))
        assertTrue(recreated.state.value.isEmpty())
    }

    @Test fun preparingAShareDoesNotChangeThePhoneDraftBeforeCommit() {
        val editor = ChatDraft("phone")
        editor.text = "unsent"
        val prepared = editor.append(SystemDraft("phone", "shared"), emptyList())
        assertEquals("unsent", editor.text)
        editor.committed(prepared)
        assertEquals("unsent\nshared", editor.text)
    }

    @Test fun groupImportWaitsForManagementAndSendWithoutLosingEditorReadiness() {
        var managing = false
        val editor = GroupComposer("team") { managing }
        assertFalse(editor.canImport)
        editor.loaded = true
        managing = true
        assertFalse(editor.canImport)
        managing = false
        editor.sending = true
        assertFalse(editor.canImport)
        editor.sending = false
        assertTrue(editor.canImport)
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
