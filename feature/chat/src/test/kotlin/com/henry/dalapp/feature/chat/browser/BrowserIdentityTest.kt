package com.henry.dalapp.feature.chat.browser

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class BrowserIdentityTest {
    private var stored: String? = null
    private var serial = 0
    private fun fresh() = "profile-${++serial}"
    private fun restart() = BrowserIdentity({ stored }, { stored = it }, ::fresh)

    @Test fun assistantsShareLoginButTemporaryDataBelongsToOneRun() {
        val phone = restart()
        val first = BrowserRun("a")
        val other = BrowserRun("b")
        assertTrue(phone.enabled)
        val anonymous = first.profile(BrowserMode.PUBLIC, phone, ::fresh)
        val offline = first.profile(BrowserMode.OFFLINE, phone, ::fresh)
        val incognito = first.profile(BrowserMode.INCOGNITO, phone, ::fresh)
        assertNull(stored)
        val login = first.profile(BrowserMode.INTERACTIVE, phone, ::fresh)
        assertEquals(4, setOf(anonymous, offline, incognito, login).size)
        assertEquals(login, other.profile(BrowserMode.INTERACTIVE, phone, ::fresh))
        assertNotEquals(incognito, other.profile(BrowserMode.INCOGNITO, phone, ::fresh))
        assertEquals(setOf(anonymous, offline, incognito), first.release().toSet())
        assertTrue(first.release().isEmpty())
        assertFalse(login in other.release())
        assertEquals(login, BrowserRun("new").profile(BrowserMode.INTERACTIVE, restart(), ::fresh))
    }

    @Test fun clearRotatesSharedIdentityAndTemporaryChoiceSurvivesRestart() {
        val phone = restart()
        val original = phone.persistent()
        assertEquals(original, phone.reset(keep = true))
        val replacement = restart().persistent()
        assertNotEquals(original, replacement)
        assertEquals(replacement, phone.reset(keep = false))
        assertFalse(restart().enabled)
        val run = BrowserRun("a")
        val temporary = run.profile(BrowserMode.INTERACTIVE, restart(), ::fresh)
        assertNotEquals(temporary, BrowserRun("a").profile(BrowserMode.INTERACTIVE, phone, ::fresh))
        assertNull(phone.reset(keep = false))
        assertNull(restart().persistent())
        assertNull(phone.reset(keep = true))
        assertNotEquals(temporary, run.profile(BrowserMode.INTERACTIVE, phone, ::fresh))
        assertEquals(listOf(temporary), run.release())
    }

    private data class Tab(override val id: String, override val owner: String, override val runId: String) : BrowserTabs.Tab

    @Test fun finishingOneRunDropsAllItsTabsExactlyOnceAndNeverRestoresThem() {
        val disposed = mutableListOf<Tab>()
        val live = mutableListOf<Tab>()
        val tabs = BrowserTabs(live) { disposed.add(it) }
        val others = listOf(Tab("other", "b", "second"), Tab("new", "a", "third"))
        others.forEach(tabs::add)
        val old = List(20) { Tab("tab-$it", "a", "first") }
        old.forEach(tabs::add)
        assertNull(tabs.find("b", "first", old.first().id))
        assertNull(tabs.find("a", "third", old.first().id))
        tabs.close(old.first())
        tabs.closeAll { it.runId == "first" }
        tabs.closeAll { it.runId == "first" }
        assertEquals(old, disposed)
        assertEquals(others, live)
        old.forEach { assertNull(tabs.find("a", "first", it.id)) }
        val reopened = BrowserTabs(mutableListOf<Tab>()) { fail() }
        assertNull(reopened.find("a", "first", old.first().id))
    }

    @Test fun cleanupFailureCannotReplaceAReceiptFailureOrCancellation() {
        val receipt = Any()
        val failingClose: () -> Unit = { throw IllegalStateException() }
        assertSame(receipt, useBrowserPage(BrowserOp.CAPTURE, failingClose) { receipt })
        val failedLoad = BrowserNetworkException(BrowserNetworkProblem.DNS)
        assertSame(failedLoad, assertThrows(BrowserNetworkException::class.java) {
            useBrowserPage(BrowserOp.OPEN, failingClose) { throw failedLoad }
        })
        val stop = CancellationException()
        assertSame(stop, assertThrows(CancellationException::class.java) {
            browserStage("read") { useBrowserPage(BrowserOp.READ, failingClose) { throw stop } }
        })
    }

    @Test fun emptyExceptionStillIdentifiesTheOriginalStageAndType() {
        val original = IllegalStateException()
        val failure = assertThrows(BrowserOperationFailure::class.java) {
            browserStage("capture") { browserStage("load") { throw original } }
        }
        assertSame(original, failure.cause)
        assertEquals("load", failure.stage)
        assertTrue(failure.message.orEmpty().contains(original.javaClass.simpleName))
    }

    @Test fun oneShotReadsCapturesAndFailedOrCancelledOpensReleaseImmediately() {
        var released = 0
        for (op in listOf(BrowserOp.READ, BrowserOp.CAPTURE)) {
            repeat(20) { useBrowserPage(op, { released++ }) { Unit } }
        }
        assertEquals(40, released)
        useBrowserPage(BrowserOp.OPEN, { released++ }) { Unit }
        assertEquals(40, released)
        assertThrows(CancellationException::class.java) {
            useBrowserPage(BrowserOp.OPEN, { released++ }) { throw CancellationException() }
        }
        assertThrows(IllegalStateException::class.java) {
            useBrowserPage(BrowserOp.OPEN, { released++ }) { error("load failed") }
        }
        assertEquals(42, released)
    }
}
