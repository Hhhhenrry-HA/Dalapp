package com.henry.dalapp.tasks

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

@Serializable enum class TaskRepeat { ONCE, DAILY, WEEKLY, MONTHLY, INTERVAL }

/** Keep the local calendar anchor, not yesterday's actual wake-up time. */
@Serializable
data class TaskTiming(
    val start: String,
    val zone: String,
    val repeat: TaskRepeat = TaskRepeat.ONCE,
    val minutes: Int = 60,
) {
    fun nextAfter(after: Long): Long? {
        val location = ZoneId.of(zone)
        val anchor = LocalDateTime.parse(start)
        require(anchor.year in 1970..9999)
        val first = anchor.atZone(location).toInstant().toEpochMilli()
        if (repeat == TaskRepeat.INTERVAL) require(minutes >= MIN_INTERVAL)
        if (after < first) return first
        if (repeat == TaskRepeat.ONCE) return null
        if (repeat == TaskRepeat.INTERVAL) {
            val step = minutes * 60_000L
            return after + (step - (after - first) % step)
        }
        val date = Instant.ofEpochMilli(after).atZone(location).toLocalDate()
        val unit = when (repeat) {
            TaskRepeat.WEEKLY -> ChronoUnit.WEEKS
            TaskRepeat.MONTHLY -> ChronoUnit.MONTHS
            else -> ChronoUnit.DAYS
        }
        var index = unit.between(anchor.toLocalDate(), date).coerceAtLeast(0)
        // Resolve local gaps forward and take the earlier offset in an overlap, once per date.
        while (true) {
            val occurrence = anchor.plus(index++, unit).atZone(location).toInstant().toEpochMilli()
            if (occurrence > after) return occurrence
        }
    }

    companion object { const val MIN_INTERVAL = 15 }
}
