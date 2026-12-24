package com.henry.dalapp.feature.memory

import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.MediaPermission
import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.agent.VoiceBinding
import com.henry.dalapp.speech.TtsProvider
import com.henry.dalapp.storage.AssistantPersona
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FriendExpressionEditorTest {
    private fun photo(key: Char) = PortraitRef(key.toString().repeat(64), "image/jpeg", 1024)

    @Test fun replacingAReferenceDoesNotMoveItsSlotAndRejectsDuplicatesOrAStaleTarget() {
        val main = photo('a')
        val secondary = photo('b')
        val candidate = photo('c')
        val original = listOf(main, secondary)
        assertEquals(listOf(candidate, secondary), PortraitTarget(main).use(original, candidate))
        assertEquals(listOf(main, candidate), PortraitTarget(secondary).use(original, candidate))
        assertNull(PortraitTarget(secondary).use(original, main))
        assertNull(PortraitTarget(photo('d')).use(original, candidate))
        assertEquals(original, PortraitTarget(main).use(original, main))
        assertNull(PortraitTarget().use(original + listOf(photo('d'), photo('e')), candidate))
    }

    @Test fun renamingWithTheLatestSnapshotPreservesAllExistingExpressionSettings() {
        val old = AssistantPersona("小白", "", "安静")
        val latest = old.copy(expression = FriendExpression("女", "戴眼镜", VoiceBinding(TtsProvider.FISH_AUDIO, "voice-a"),
            listOf(photo('a')), MediaPermission.ASK, MediaPermission.DENY))
        val next = ProfileDraft(old, old.copy(name = " 阿白 ")).replacement(latest)
        assertEquals(latest.copy(name = "阿白"), next)
    }

    @Test fun rejectedPortraitWriteKeepsTheBaseAndCanRetryTheSameDraftBytes() = runBlocking {
        val base = AssistantPersona("小白", "", "")
        val ref = photo('a')
        val draft = base.copy(expression = base.expression.copy(portraits = listOf(ref)))
        val bytes = mapOf(ref.id to byteArrayOf(1, 2, 3))
        var stored = base
        var writeCount = 0
        val editor = ProfileEditor(this, { flowOf(stored) }, { expected, next, files ->
            assertEquals(base, expected)
            assertEquals(draft, next)
            assertEquals(bytes.keys, files.keys)
            assertArrayEquals(bytes.getValue(ref.id), files.getValue(ref.id))
            if (++writeCount == 1) null else next.also { stored = next }
        }) { change, expected -> change.replacement(expected) }

        assertEquals(base, editor.refresh())
        assertFalse(editor.commit(base, draft, bytes))
        assertEquals(base, editor.profile.value.saved)
        assertTrue(editor.commit(base, draft, bytes))
        assertEquals(draft, editor.profile.value.saved)
        assertEquals(2, writeCount)
    }
}
