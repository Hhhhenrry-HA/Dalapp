package com.henry.dalapp.storage

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MessageRole
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/** Only the outgoing draft and the choice shown at send time. */
@Serializable
data class Letter(
    val message: AgentMessage,
    val model: String,
    val revision: Long,
    val mode: ApprovalMode,
    val during: String? = null,
    val later: Boolean = false,
) {
    init {
        require(message.role == MessageRole.USER && (message.content.isNotBlank() || message.attachments.isNotEmpty()))
    }
}

enum class Delivery { CHECKING, FAILED }

data class SentLetter(
    val address: String,
    val position: Long,
    val revision: Long,
    val state: Delivery,
    val letter: Letter,
) {
    val id get() = letter.message.id
}

/** A retry carries only the receipt the owner tapped, never a new payload. */
sealed interface MailIntent {
    val address: String
    data class Send(override val address: String, val letter: Letter) : MailIntent
    data class Retry(val item: SentLetter) : MailIntent {
        override val address get() = item.address
    }
}

/** The Android view of the device's Rust outbox. Each operation returns its committed revision. */
class DeviceMail(private val call: suspend (String, JsonObjectBuilder.() -> Unit) -> JsonArray) {
    private fun JsonElement.parse(address: String): SentLetter {
        val row = jsonObject
        val letter = Json.decodeFromString<Letter>(row.getValue("packet").jsonPrimitive.content)
        check(letter.message.id == row.getValue("id").jsonPrimitive.content)
        return SentLetter(
            address,
            row.getValue("position").jsonPrimitive.long,
            row.getValue("revision").jsonPrimitive.long,
            Delivery.valueOf(row.getValue("state").jsonPrimitive.content.uppercase()),
            letter
        )
    }

    suspend fun pending(address: String): List<SentLetter> = buildList {
        while (true) {
            val cursor = lastOrNull()?.position
            val batch = call("pending_local") {
                put("address", address)
                cursor?.let { put("after", it) }
            }
            if (batch.isEmpty()) break
            for (row in batch) add(row.parse(address))
        }
    }

    private suspend fun change(address: String, fields: JsonObjectBuilder.() -> Unit) = call("outbox") {
        put("address", address)
        putJsonObject("change", fields)
    }

    suspend fun discard(item: SentLetter) {
        check(change(item.address) {
            put("op", "move")
            put("id", item.id)
            put("revision", item.revision)
            put("event", "discard")
        }.isEmpty())
    }
}
