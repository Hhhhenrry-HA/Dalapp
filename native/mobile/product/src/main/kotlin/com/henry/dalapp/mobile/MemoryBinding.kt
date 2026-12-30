package com.henry.dalapp.mobile

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal data class MemoryKey(val id: String, val revision: Long)

@Serializable
internal data class MemoryRow(
    val key: MemoryKey, val path: String, val title: String, val preview: String, val individual: Boolean,
)

@Serializable
internal data class MemoryPage(val entries: List<MemoryRow>, val next: JsonObject?, val description_limit: Int)

@Serializable
internal data class MemoryDoc(val key: MemoryKey?, val path: String, val description: String, val body: String)

internal class MemoryBinding(private val resident: AndroidResident, private val friend: String?) {
    private fun PhoneHome.request(action: String, fields: JsonObjectBuilder.() -> Unit) = command(action) {
        putJsonObject("book") {
            if (friend == null) put("kind", "shared") else {
                put("kind", "private")
                put("target", target(friend))
            }
        }
        fields()
    }

    suspend fun page(query: String, after: JsonObject?) = resident.read {
        Json.decodeFromJsonElement<MemoryPage>(request("memories") {
            put("query", query)
            after?.let { put("after", it) }
        })
    }

    suspend fun read(key: MemoryKey) = resident.read {
        Json.decodeFromJsonElement<MemoryDoc>(request("memory") { put("key", Json.encodeToJsonElement(key)) })
    }

    suspend fun save(doc: MemoryDoc) = resident.change {
        Json.decodeFromJsonElement<MemoryDoc>(request("save_memory") {
            put("edit", Json.encodeToJsonElement(doc))
        })
    }

    suspend fun delete(key: MemoryKey) = resident.change {
        request("delete_memory") { put("key", Json.encodeToJsonElement(key)) }
    }
}

@Serializable
internal data class OwnerProfile(val body: String, val revision: Long)

internal suspend fun AndroidResident.ownerProfile() = read {
    Json.decodeFromJsonElement<OwnerProfile>(command("owner_profile"))
}

internal suspend fun AndroidResident.saveProfile(shown: OwnerProfile, draft: String) = change {
    Json.decodeFromJsonElement<OwnerProfile>(command("set_owner_profile") {
        put("revision", shown.revision)
        put("body", draft)
    })
}
