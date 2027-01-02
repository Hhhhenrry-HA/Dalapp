package com.henry.dalapp.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatAvatarTest {
    @Test fun fallbackUsesTheFirstVisibleCharacterIncludingSupplementaryUnicode() {
        assertEquals("小", avatarInitial("  小白"))
        assertEquals("A", avatarInitial("alice"))
        assertEquals("𠮷", avatarInitial("𠮷野"))
        assertEquals("e\u0301", avatarInitial("e\u0301lan"))
        assertEquals("?", avatarInitial("   "))
    }
}
