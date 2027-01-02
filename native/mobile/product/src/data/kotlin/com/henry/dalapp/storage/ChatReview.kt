package com.henry.dalapp.storage

import com.henry.dalapp.contract.resident.*

import com.henry.dalapp.mobile.*
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** The owner's answer: refuse, or accept what the page showed. */
internal sealed interface ReviewAnswer {
    data object Refuse : ReviewAnswer
    /** Accept the ticketed action (delegation, group post or task) shown on screen. */
    data object Ticket : ReviewAnswer
    /** Accept exactly the command the inspected preview offered. */
    data class Inspected(val intent: WireReviewIntent) : ReviewAnswer
}

/** Immutable identity from the visible window. Never substitute the most recent run. */
internal class ChatReview(val ref: TurnRef, val operation: String?, val delegation: WireApproval?) {
    suspend fun inspect(resident: AndroidResident): WireReviewView = resident.read {
        WireReviewView.read(command(Command.InspectReview(recipient(ref.owner), ref.run, checkNotNull(operation)))).also {
            check(it.target == recipient(ref.owner) && it.run == ref.run && it.operation == operation)
        }
    }

    suspend fun proposed(resident: AndroidResident, size: Long, digest: String, side: WireWriteSide?, position: Int = 0) = verifiedFile(size, digest) { offset ->
        resident.read {
            command(if (side == null) Command.ReadReviewReply(recipient(ref.owner), ref.run, checkNotNull(operation), position, offset, 64 * 1024)
                else Command.ReadReviewWrite(recipient(ref.owner), ref.run, checkNotNull(operation), side, offset, 64 * 1024)).jsonArray
        }
    }

    suspend fun decide(resident: AndroidResident, answer: ReviewAnswer, focused: () -> Boolean) = resident.change {
        check(focused())
        if (delegation != null) {
            check(answer !is ReviewAnswer.Inspected)
            check(delegation.assistant == ref.owner && delegation.ticket.run == ref.run)
            command(Command.Decide(recipient(ref.owner), delegation.ticket, answer == ReviewAnswer.Ticket))
        } else {
            check(answer != ReviewAnswer.Ticket)
            val who = recipient(ref.owner)
            val id = checkNotNull(operation)
            val intent = (answer as? ReviewAnswer.Inspected)?.intent
            command(intent?.bindReview(who, ref.run, id) ?: Command.Review(who, ref.run, id, false))
        }
        Unit
    }
}

internal suspend fun AndroidResident.released(ref: TurnRef, audience: WireAudience = WireAudience.Private) = read {
    WireReply.read(command(Command.Released(recipient(ref.owner), ref.run, audience)))
}

internal suspend fun AndroidResident.fileBytes(ref: TurnRef, file: WireFileVersion, receipt: WireReply?, part: Int) = verifiedFile(file.size.toLong(), file.digest) { offset ->
    read {
        command(if (receipt == null) Command.WrittenChunk(recipient(ref.owner), ref.run, file, offset)
            else Command.Download(recipient(ref.owner), receipt, part, offset)).jsonArray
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

internal fun WirePendingReceipt.unresolved(ref: TurnRef): Unresolved {
    check(run == ref.run)
    return Unresolved(ref, id, question, call, summary, forwarded, can_end)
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
