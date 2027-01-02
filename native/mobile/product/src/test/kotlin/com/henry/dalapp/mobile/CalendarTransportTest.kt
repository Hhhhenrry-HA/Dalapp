package com.henry.dalapp.mobile

import com.henry.dalapp.contract.resident.Command
import com.henry.dalapp.contract.resident.WireAssignment
import com.henry.dalapp.contract.resident.WireClockChange
import com.henry.dalapp.contract.resident.WirePlanEdit
import com.henry.dalapp.contract.resident.WirePlanStamp
import com.henry.dalapp.contract.resident.WireRepeat
import com.henry.dalapp.contract.resident.WireReleaseIssue
import com.henry.dalapp.contract.resident.WireTaskLink
import com.henry.dalapp.contract.resident.WireTaskNotice
import com.henry.dalapp.contract.resident.WireTaskOutcome
import com.henry.dalapp.contract.resident.WireTaskRow
import com.henry.dalapp.contract.resident.WireTaskSignals
import com.henry.dalapp.contract.resident.WireTiming
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class CalendarTransportTest : ResidentFixture() {
    // A device-only task must never borrow assistant credentials or trigger
    // a paid request. A duplicated click must acknowledge the existing read.
    @Test fun publicFeedUsesNoAssistantAndNoSavedSecret() {
        respondGet = { """{"tag_name":"v1.0"}""" }
        home(true).use { h ->
            val edit = WirePlanEdit(
                title = "查看更新", instruction = "sample/tool",
                timing = WireTiming("2099-01-01T12:00", "UTC", WireRepeat.Once),
                notice = WireTaskNotice.All, assignment = WireAssignment.Release,
            )
            val plan = h.command(Command.SavePlan(edit)).jsonPrimitive.long
            fun runOnce() = WireTaskLink.read(h.command(Command.ChangeCalendar(
                WirePlanStamp(plan, 1), WireClockChange.Run("sample-token"),
            ))) as WireTaskLink.Clock
            val clock = runOnce()
            assertEquals(clock, runOnce())
            fun current() = WireTaskRow.read(h.command(Command.TaskEntry(clock)))
            val deadline = System.nanoTime() + 8_000_000_000L
            while (current().active && System.nanoTime() < deadline) Thread.sleep(20)
            val row = current()
            assertEquals(clock, row.link)
            assertEquals(WireTaskOutcome.Baseline, row.status)
            assertEquals("v1.0", row.answer)
            assertNull(row.release_issue)
            val request = calls.single()
            assertEquals("https://api.github.com/repos/sample/tool/releases/latest", request.url)
            assertFalse(request.headers.contains("authorization", ignoreCase = true))
            assertTrue(request.body.isEmpty())
        }
        home(false).use { h ->
            val state = WireTaskSignals.read(h.command(Command.TaskSignals(foreground = false)))
            assertTrue(state.alerts.isEmpty())
            assertEquals(1, calls.size)
        }
    }

    @Test fun malformedReleaseKeepsTypedFailureAndLinkAfterReopen() {
        respondGet = { "{}" }
        val link = home(true).use { h ->
            val edit = WirePlanEdit(
                title = "查看更新", instruction = "sample/tool",
                timing = WireTiming("2099-01-01T12:00", "UTC", WireRepeat.Once),
                notice = WireTaskNotice.Errors, assignment = WireAssignment.Release,
            )
            val plan = h.command(Command.SavePlan(edit)).jsonPrimitive.long
            val link = WireTaskLink.read(h.command(Command.ChangeCalendar(
                WirePlanStamp(plan, 1), WireClockChange.Run("malformed-release"),
            ))) as WireTaskLink.Clock
            val deadline = System.nanoTime() + 8_000_000_000L
            while (WireTaskRow.read(h.command(Command.TaskEntry(link))).active && System.nanoTime() < deadline) Thread.sleep(20)
            assertEquals(WireTaskOutcome.Failed, WireTaskRow.read(h.command(Command.TaskEntry(link))).status)
            link
        }
        home(false).use { h ->
            val signals = WireTaskSignals.read(h.command(Command.TaskSignals(foreground = false)))
            val notified = signals.alerts.single().link
            assertEquals(link, notified)
            val row = WireTaskRow.read(h.command(Command.TaskEntry(notified)))
            assertEquals(link, row.link)
            assertEquals(WireTaskOutcome.Failed, row.status)
            assertEquals(WireReleaseIssue.Malformed, row.release_issue)
            assertNull(row.answer)
            assertEquals(1, calls.size)
        }
    }
}
