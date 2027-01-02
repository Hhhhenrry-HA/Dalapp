package com.henry.dalapp.mobile

import com.henry.dalapp.contract.resident.*

internal class MemoryBinding(private val resident: AndroidResident, private val friend: String?) {
    private fun PhoneHome.book() = if (friend == null) WireMemoryBook.Shared
        else WireMemoryBook.Private(recipient(friend))

    suspend fun page(query: String, after: WireMemoryCursor?) = resident.read {
        WireMemoryPage.read(command(Command.Memories(book(), query, after)))
    }

    suspend fun read(key: WireMemoryKey) = resident.read {
        WireMemoryDoc.read(command(Command.Memory(book(), key)))
    }

    suspend fun save(edit: WireMemoryEdit) = resident.change {
        WireMemoryDoc.read(command(Command.SaveMemory(book(), edit)))
    }

    suspend fun delete(key: WireMemoryKey) = resident.change {
        command(Command.DeleteMemory(book(), key))
    }
}

internal fun WireMemoryDoc.edit() = WireMemoryEdit(key, path, description, body)

internal suspend fun AndroidResident.ownerProfile() = read {
    WireOwnerProfile.read(command(Command.OwnerProfile))
}

internal suspend fun AndroidResident.saveProfile(shown: WireOwnerProfile, draft: String) = change {
    WireOwnerProfile.read(command(Command.SetOwnerProfile(shown.revision, draft)))
}
