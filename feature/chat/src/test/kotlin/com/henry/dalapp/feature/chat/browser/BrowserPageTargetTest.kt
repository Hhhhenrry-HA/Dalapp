package com.henry.dalapp.feature.chat.browser

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class BrowserPageTargetTest {
    private val url = "https://example.org/settings?account=private#security"

    @Test fun sameDocumentQueryAndFragmentChangesInvalidateAnIdenticalPreview() {
        val target = BrowserPageTarget("one")
        val prepared = target.approval(url)
        prepared.checkCurrent(target.approval(url))
        assertEquals("https://example.org/settings", browserDisplayAddress(url))
        for (other in listOf(url.replace("private", "another"), url.replace("#security", "#billing"))) {
            assertEquals(browserDisplayAddress(url), browserDisplayAddress(other))
            assertThrows(IllegalStateException::class.java) { prepared.checkCurrent(target.approval(other)) }
            target.approval(other).checkCurrent(target.approval(other))
        }
    }

    @Test fun approvalCannotFollowAnotherPageOrAChangedDocumentAtTheSameAddress() {
        val target = BrowserPageTarget("one")
        val prepared = target.approval(url)
        assertThrows(IllegalStateException::class.java) {
            prepared.checkCurrent(BrowserPageTarget("two").approval(url))
        }
        target.navigated()
        assertThrows(IllegalStateException::class.java) { prepared.checkCurrent(target.approval(url)) }
        target.approval(url).checkCurrent(target.approval(url))
    }

    @Test fun approvalCannotSurviveATakeoverEvenIfTheAddressAndDocumentStayTheSame() {
        val target = BrowserPageTarget("one")
        val beforeTake = target.approval(url)
        target.takeControl(blockedNavigations = 0)
        val duringTake = target.approval(url)
        assertThrows(IllegalStateException::class.java) { beforeTake.checkCurrent(duringTake) }
        target.returnControl(blockedNavigations = 0)
        val afterReturn = target.approval(url)
        assertThrows(IllegalStateException::class.java) { beforeTake.checkCurrent(afterReturn) }
        assertThrows(IllegalStateException::class.java) { duringTake.checkCurrent(afterReturn) }
        afterReturn.checkCurrent(target.approval(url))
    }

    @Test fun returnedControlReportsOnlyCrossSiteBlocksFromThatTakeover() {
        val target = BrowserPageTarget("one")
        val page = buildJsonObject { put("page", "one"); put("address", browserDisplayAddress(url)) }
        target.takeControl(blockedNavigations = 2)
        val blocked = target.returnControl(blockedNavigations = 3).receipt(page)
        target.takeControl(blockedNavigations = 3)
        val unblocked = target.returnControl(blockedNavigations = 3).receipt(page)

        assertEquals(JsonPrimitive(true), blocked["controlReturned"])
        assertEquals(JsonPrimitive(true), blocked["crossSiteNavigationBlocked"])
        assertEquals(page["address"], blocked["address"])
        assertEquals(page["page"], blocked["page"])
        assertEquals(page.keys + setOf("controlReturned", "crossSiteNavigationBlocked", "message"), blocked.keys)
        assertEquals(JsonPrimitive(true), unblocked["controlReturned"])
        assertEquals(JsonPrimitive(false), unblocked["crossSiteNavigationBlocked"])
        assertFalse(unblocked.containsKey("message"))
    }
}
