package com.henry.dalapp.storage

import com.henry.dalapp.mobile.*
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Immutable identity from the visible window. Never substitute the most recent run. */
internal class ChatReview(val ref: TurnRef, val operation: String?, val delegation: JsonObject?) {
    private fun JsonObjectBuilder.identity(home: PhoneHome) {
        put("target", home.target(ref.owner))
        put("run", ref.run)
        put("operation", checkNotNull(operation))
    }

    suspend fun inspect(resident: AndroidResident): JsonObject = resident.read {
        command("inspect_review") { identity(this@read) }.jsonObject.also {
            check(it["target"] == target(ref.owner) && it.number("run") == ref.run && it.string("operation") == operation)
        }
    }

    suspend fun proposed(resident: AndroidResident, size: Long, digest: String, side: String?, position: Int = 0) = verifiedFile(size, digest) { offset ->
        resident.read {
            command(if (side == null) "read_review_reply" else "read_review_write") {
                identity(this@read)
                if (side == null) put("position", position) else put("side", side)
                put("offset", offset)
                put("limit", 64 * 1024)
            }.jsonArray
        }
    }

    suspend fun decide(resident: AndroidResident, accepted: JsonObject?, focused: () -> Boolean) = resident.change {
        check(focused())
        if (delegation != null) {
            check(delegation.string("assistant") == ref.owner)
            val ticket = delegation.getValue("ticket").jsonObject
            check(ticket.number("run") == ref.run)
            command("decide") {
                put("target", target(ref.owner))
                put("ticket", ticket)
                put("approve", accepted != null)
            }
        } else {
            val intent = accepted?.get("approval") as? JsonObject
            check(accepted == null || intent != null)
            command(intent?.string("action") ?: "review") {
                identity(this@change)
                if (intent == null) put("approve", false)
                else for ((name, value) in intent) if (name != "action") put(name, value)
            }
        }
        Unit
    }
}

internal suspend fun AndroidResident.released(ref: TurnRef, audience: JsonElement = JsonPrimitive("private")) = read {
    command("released") {
        put("target", target(ref.owner))
        put("run", ref.run)
        put("audience", audience)
    }.jsonObject.also { check(it.number("run") == ref.run && it["audience"] == audience) }
}

internal suspend fun AndroidResident.fileBytes(ref: TurnRef, file: JsonObject, receipt: JsonObject?, part: Int) = verifiedFile(file.number("size"), file.string("digest")) { offset ->
    read {
        command(if (receipt == null) "written_chunk" else "download") {
            put("target", target(ref.owner))
            if (receipt == null) {
                put("run", ref.run)
                put("version", file)
            } else {
                put("reply", receipt)
                put("position", part)
            }
            put("offset", offset)
        }.jsonArray
    }
}

internal suspend fun verifiedFile(length: Long, digest: String, read: suspend (Int) -> JsonArray): ByteArray = withContext(Dispatchers.Default) {
    require(length in 0..Int.MAX_VALUE.toLong())
    val bytes = ByteArray(length.toInt())
    var start = 0
    // Even an empty attachment must be fetched with a valid receipt.
    do {
        val part = read(start)
        check(part.size <= bytes.size - start && (part.isNotEmpty() || bytes.isEmpty()))
        for (byte in part) bytes[start++] = byte.jsonPrimitive.int.also { check(it in 0..255) }.toByte()
    } while (start < bytes.size)
    check(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } == digest)
    bytes
}

data class Unresolved(
    val ref: TurnRef,
    val id: String,
    val question: String,
    val call: String?,
    val summary: Boolean,
    val forwarded: Boolean,
    val canEnd: Boolean,
) {
    internal suspend fun record(resident: AndroidResident, receipt: String, focused: () -> Boolean) {
        resident.chat.reconcile(ref.owner, ref.run, id, receipt, focused)
    }
}

internal fun JsonObject.unresolved(ref: TurnRef): Unresolved {
    check(number("run") == ref.run)
    return Unresolved(
        ref,
        string("id"),
        string("question"),
        getValue("call").jsonPrimitive.contentOrNull,
        flag("summary"),
        flag("forwarded"),
        flag("can_end"),
    )
}

internal suspend fun resolveAttachment(
    cache: java.io.File,
    file: com.henry.dalapp.agent.MessageAttachment,
    bytes: ByteArray,
): java.io.File {
    return withContext(Dispatchers.IO) {
        val directory = java.io.File(cache, "attachments")
        check(directory.isDirectory || directory.mkdirs())
        val path = java.io.File(directory, java.util.UUID.fromString(file.id).toString())
        path.writeBytes(bytes)
        path
    }
}
