package com.henry.dalapp.mobile

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal data class MemoryChangeCounts(val created: Int, val updated: Int, val shared: Int)

@Serializable
internal data class MemoryChange(
    val id: Long, val path: String, val shared: Boolean, val created_ms: Long,
    val thread: Long?, val from: Long, val through: Long, val revision: Long, val created: Boolean,
)

@Serializable
internal data class MemoryChanges(
    val entries: List<MemoryChange>, val next: Long?, val counts: MemoryChangeCounts, val paused: List<Long>,
)

internal data class MemoryDiff(
    val before: String?, val after: String, val source: String, val location: ChatLocation,
)

internal class AutomaticMemories(private val resident: AndroidResident, private val owner: String) {
    suspend fun list(before: Long? = null) = resident.read {
        Json.decodeFromJsonElement<MemoryChanges>(command("memory_changes") {
            put("target", target(owner))
            if (before != null) put("before", before)
        })
    }

    suspend fun detail(id: Long) = resident.read {
        val item = command("memory_change") {
            put("target", target(owner))
            put("id", id)
        }.jsonObject
        MemoryDiff(item.getValue("before").jsonPrimitive.contentOrNull, item.string("after"),
            item.string("source"), ChatLocation(item.number("from"), item.number("history")))
    }

    suspend fun undo(id: Long) = resident.change {
        command("undo_memory") {
            put("target", target(owner))
            put("id", id)
        }
    }

    suspend fun retry(through: Long) = resident.change {
        command("retry_memory") {
            put("target", target(owner))
            put("through", through)
        }
    }
}
