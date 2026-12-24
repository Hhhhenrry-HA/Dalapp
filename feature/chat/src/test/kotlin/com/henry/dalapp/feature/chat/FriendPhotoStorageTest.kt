package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.PortraitRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FriendPhotoStorageTest {
    private fun ref(digit: Char) = PortraitRef(digit.toString().repeat(64), "image/jpeg", 10)
    private val first = ref('a')
    private val second = ref('b')
    private val third = ref('c')
    private val fourth = ref('d')
    private val new = ref('e')
    private val full = listOf(first, second, third, fourth)

    @Test fun fullSetRequiresAnExplicitCurrentPhotoToReplace() {
        assertNull(revisedPortraits(full, new, null, makePrimary = false))
        assertNull(revisedPortraits(full, new, new.id, makePrimary = true))
        assertEquals(listOf(first, second, new, fourth), revisedPortraits(full, new, third.id, makePrimary = false))
    }

    @Test fun replacementCanTakeOrKeepThePrimarySlotWithoutChangingOtherPhotos() {
        assertEquals(listOf(new, first, second, fourth), revisedPortraits(full, new, third.id, makePrimary = true))
        assertEquals(listOf(new, second, third, fourth), revisedPortraits(full, new, first.id, makePrimary = false))
    }

    @Test fun retryAfterLostReceiptDoesNotDuplicateOrReplaceASavedPhoto() {
        assertEquals(full, revisedPortraits(full, second, fourth.id, makePrimary = false))
        assertEquals(listOf(second, first, third, fourth), revisedPortraits(full, second, null, makePrimary = true))
    }

    @Test fun appendingPreservesTheCurrentPrimaryUnlessExplicitlyChanged() {
        assertEquals(listOf(new), revisedPortraits(emptyList(), new, null, makePrimary = false))
        assertEquals(listOf(first, second, new), revisedPortraits(listOf(first, second), new, null, makePrimary = false))
        assertEquals(listOf(new, first, second), revisedPortraits(listOf(first, second), new, null, makePrimary = true))
    }
}
