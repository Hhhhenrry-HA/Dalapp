package com.henry.dalapp.mobile

import com.henry.dalapp.contract.resident.*

internal class AutomaticMemories(private val resident: AndroidResident, private val owner: String) {
    suspend fun list(before: Long? = null) = resident.read {
        WireMemoryChanges.read(command(Command.MemoryChanges(recipient(owner), before)))
    }

    suspend fun detail(id: Long) = resident.read {
        WireMemoryChangeDetail.read(command(Command.MemoryChange(recipient(owner), id)))
    }

    suspend fun undo(id: Long) = resident.change {
        command(Command.UndoMemory(recipient(owner), id))
    }

    suspend fun retry(through: Long) = resident.change {
        command(Command.RetryMemory(recipient(owner), through))
    }
}
