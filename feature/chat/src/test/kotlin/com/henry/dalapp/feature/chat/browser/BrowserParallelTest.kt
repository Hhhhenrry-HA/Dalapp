package com.henry.dalapp.feature.chat.browser

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BrowserParallelTest {
    @Test fun independentPageAdmissionUsesResolvedAccessAndRejectsNativeChanges() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val url = buildJsonObject { put("url", "https://example.org/") }
            val offline = buildJsonObject { put("source", "<p>Offline</p>") }
            for (op in listOf(BrowserOp.OPEN, BrowserOp.READ, BrowserOp.CAPTURE)) {
                assertNotNull(browserParallelAdmission(op, url) {
                    BrowserAccess.resolve("owner", url, saving = false) { false }
                })
                assertNotNull(browserParallelAdmission(op, offline) {
                    BrowserAccess.resolve("owner", offline, saving = true) { false }
                })
                val remembered = BrowserAccess(BrowserMode.INTERACTIVE, remembered = true)
                assertNull(browserParallelAdmission(op, url) { remembered })
                assertNull(browserParallelAdmission(op, url) { BrowserAccess(BrowserMode.INCOGNITO) })
                assertThrows(IllegalStateException::class.java) { requireBrowserParallelAccess(remembered) }
                assertThrows(IllegalStateException::class.java) {
                    requireBrowserParallelAccess(remembered.copy(remembered = false))
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun existingReadsSharePageKeyAcrossToolKindsAndMutationsStayExclusive() = runTest {
        val first = buildJsonObject { put("page", "first") }
        val other = buildJsonObject { put("page", "other") }
        suspend fun admit(op: BrowserOp, arguments: JsonObject) = browserParallelAdmission(op, arguments) {
            error("Existing pages must not resolve URL access")
        }
        val firstRead = admit(BrowserOp.READ, first)
        assertNotNull(firstRead?.orderKey)
        assertEquals(firstRead, admit(BrowserOp.CAPTURE, first))
        assertEquals(firstRead, admit(BrowserOp.EVALUATE, first))
        assertNotEquals(firstRead, admit(BrowserOp.READ, other))
        for (op in listOf(BrowserOp.ACT, BrowserOp.CLOSE, BrowserOp.FILES, BrowserOp.OPEN)) {
            assertNull(admit(op, first))
        }
    }

    @Test fun malformedAdmissionArgumentsStayOnNormalErrorPath() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val malformed = listOf(
                buildJsonObject { put("page", 1) },
                buildJsonObject { put("page", JsonObject(emptyMap())) },
                buildJsonObject { put("page", "first"); put("url", "https://example.org/") },
                buildJsonObject { put("url", "bad"); put("mode", "unknown") },
                buildJsonObject { put("url", "https://example.org/"); put("mode", "unknown") },
            )
            for (args in malformed) {
                assertNull(browserParallelAdmission(BrowserOp.READ, args) {
                    BrowserAccess.resolve("owner", args, saving = false) { false }
                })
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}
