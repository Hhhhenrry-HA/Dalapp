package com.henry.dalapp.tasks

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class TaskTimingTest {
    private fun at(iso: String) = Instant.parse(iso).toEpochMilli()

    @Test fun delayedMonthEndRepeatsFromOriginalAnchor() {
        val timing = TaskTiming("2028-01-31T08:00", "Asia/Shanghai", TaskRepeat.MONTHLY)
        assertEquals(at("2028-02-29T00:00:00Z"), timing.nextAfter(at("2028-02-23T12:00:00Z")))
        assertEquals(at("2028-03-31T00:00:00Z"), timing.nextAfter(at("2028-02-29T00:00:00Z")))
        assertEquals(at("2029-02-28T00:00:00Z"), timing.nextAfter(at("2029-01-31T03:15:00Z")))
    }

    @Test fun gapShiftsOnceAndOverlapDoesNotRunTwice() {
        val clock = TaskTiming("2026-03-07T02:30", "America/New_York", TaskRepeat.DAILY)
        assertEquals(at("2026-03-08T07:30:00Z"), clock.nextAfter(at("2026-03-08T06:59:00Z")))
        assertEquals(at("2026-03-09T06:30:00Z"), clock.nextAfter(at("2026-03-08T07:30:00Z")))
        val overlap = clock.copy(start = "2026-10-31T01:30")
        assertEquals(at("2026-11-01T05:30:00Z"), overlap.nextAfter(at("2026-11-01T04:55:00Z")))
        assertEquals(at("2026-11-02T06:30:00Z"), overlap.nextAfter(at("2026-11-01T05:30:00Z")))
    }

    @Test fun oneShotStopsAndFixedMinutesAreElapsedTime() {
        val once = TaskTiming("2026-03-08T01:55", "America/New_York")
        val first = at("2026-03-08T06:55:00Z")
        assertEquals(first, once.nextAfter(first - 1))
        assertNull(once.nextAfter(first))
        val interval = once.copy(repeat = TaskRepeat.INTERVAL, minutes = 15)
        assertEquals(first + 900_000, interval.nextAfter(first))
        assertEquals(first + 3 * 900_000, interval.nextAfter(first + 2 * 900_000 + 1))
        assertThrows(IllegalArgumentException::class.java) { interval.copy(minutes = 14).nextAfter(0) }
    }

    @Test fun onlyAConfirmedNewReleaseNotifiesAndErrorsCannotReplaceBaseline() {
        val first = TaskResult.release(null, "v1")
        assertEquals(RunStatus.QUIET, first.status)
        assertFalse(TaskResult.release(first.baseline, "v1").shouldNotify(TaskNotice.ALL))
        val error = TaskResult.failure("offline")
        assertNull(error.baseline)
        assertTrue(error.shouldNotify(TaskNotice.ERRORS))
        assertFalse(error.shouldNotify(TaskNotice.NONE))
        val changed = TaskResult.release(first.baseline, "v2")
        assertTrue(changed.shouldNotify(TaskNotice.ALL))
        assertFalse(changed.shouldNotify(TaskNotice.ERRORS))
        assertFalse(TaskResult.release(changed.baseline, "v2").shouldNotify(TaskNotice.ALL))
        assertTrue(TaskSpec.validProject("owner/project.name"))
        for (bad in listOf("a/..", "a/.", "a/b/releases", "a/b?key=x", "https://github.com/a/b")) assertFalse(TaskSpec.validProject(bad))
    }
}
