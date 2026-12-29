package com.henry.dalapp.storage

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ApprovalMode
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

/** Only send-time facts. Neither service profiles nor HostRequest credentials belong on disk. */
@Serializable
data class Letter(
    val message: AgentMessage,
    val model: String,
    val revision: Long,
    val mode: ApprovalMode,
    val epoch: String = "",
    val grant: com.henry.dalapp.host.HostModelGrant? = null,
    val during: String? = null,
    val later: Boolean = false,
) {
    init { require(message.role == MessageRole.USER && (message.content.isNotBlank() || message.attachments.isNotEmpty())) }
}

enum class Delivery { DETACHING, READY, CHECKING, FAILED, ACCEPTED }
enum class MailEvent { DETACHED, DISPATCH, FAILED, ACCEPTED, RETRY, DISCARD, PUBLISHED }

data class SentLetter(
    val address: String, val position: Long, val revision: Long, val state: Delivery, val letter: Letter,
) {
    val id get() = letter.message.id
}

/** The Android view of the device's Rust outbox. Each operation returns its committed revision. */
class DeviceMail(private val exchange: suspend (String, JsonObject) -> JsonArray) {
    private fun JsonElement.parse(address: String): SentLetter {
        val row = jsonObject
        val letter = Json.decodeFromString<Letter>(row.getValue("packet").jsonPrimitive.content)
        check(letter.message.id == row.getValue("id").jsonPrimitive.content)
        return SentLetter(address, row.getValue("position").jsonPrimitive.long, row.getValue("revision").jsonPrimitive.long,
            Delivery.valueOf(row.getValue("state").jsonPrimitive.content.uppercase()), letter)
    }

    suspend fun read(address: String): List<SentLetter> = buildList<SentLetter> {
        while (true) {
            val batch = exchange(address, buildJsonObject {
                put("op", "read")
                this@buildList.lastOrNull()?.let { put("after", it.position) }
            })
            if (batch.isEmpty()) break
            for (row in batch) add(row.parse(address))
        }
    }

    suspend fun save(address: String, letter: Letter): SentLetter =
        exchange(address, buildJsonObject {
            put("op", "save")
            put("id", letter.message.id)
            put("packet", storedMessage.encodeToString(letter))
        }).single().parse(address)

    suspend fun move(item: SentLetter, event: MailEvent): SentLetter {
        require(event != MailEvent.PUBLISHED && event != MailEvent.DISCARD)
        return change(item, event).single().parse(item.address)
    }

    suspend fun remove(item: SentLetter) {
        val event = if (item.state == Delivery.ACCEPTED) MailEvent.PUBLISHED else MailEvent.DISCARD
        check(change(item, event).isEmpty())
    }

    private suspend fun change(item: SentLetter, event: MailEvent) =
        exchange(item.address, buildJsonObject {
            put("op", "move")
            put("id", item.id)
            put("revision", item.revision)
            put("event", event.name.lowercase())
        })

    suspend fun retire(address: String) {
        exchange(address, buildJsonObject { put("op", "retire") })
    }
}
