package com.henry.dalapp.tasks

import org.junit.Assert.*
import org.junit.Test

class WakeTicketTest {
    private val plan = ScheduledTask("task", "version", TaskSpec("Title", TaskKind.ASSISTANT, "Instruction",
        TaskTiming("2026-12-20T08:00", "UTC"), "preset"), 100L)

    @Test fun calendarAndContinuationTicketsAreNotInterchangeable() {
        val tick = WakeTicket(plan.id, plan.revision, 100L)
        assertTrue(tick.matches(plan))
        assertFalse(tick.matches(plan.copy(nextAt = null)))
        assertFalse(tick.matches(plan.copy(nextAt = 200L)))
        assertFalse(tick.matches(plan.copy(revision = "changed")))
        val parked = TaskRun("run", plan.id, plan.spec.title, 0L, RunStatus.CONTINUING, cursor = "first")
        val next = WakeTicket(plan.id, plan.revision, 0L, parked.id, parked.cursor)
        assertNotEquals(tick.name, next.name)
        assertTrue(next.matches(plan.copy(nextAt = null), parked))
        assertFalse(next.matches(plan, parked.copy(status = RunStatus.RUNNING)))
        assertFalse(next.matches(plan, parked.copy(status = RunStatus.STOPPED)))
        assertFalse(next.matches(plan, parked.copy(cursor = "second")))
        assertFalse(next.matches(plan, parked.copy(taskId = "other")))
        assertFalse(next.matches(plan, null))
    }
}
