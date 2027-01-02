package com.henry.dalapp.storage

import com.henry.dalapp.contract.resident.*
import kotlinx.serialization.json.JsonArray

internal data class SentLetter(
    val address: String,
    val position: Long,
    val revision: Long,
    val state: WirePendingState,
    val letter: WireLetter,
) {
    val id get() = letter.message.id
}

/** A retry carries only the receipt the owner tapped, never a new payload. */
internal sealed interface MailIntent {
    val address: String
    data class Send(override val address: String, val letter: WireLetter) : MailIntent
    data class Retry(val item: SentLetter) : MailIntent {
        override val address get() = item.address
    }
}

/** The Android view of the device's Rust outbox. Each operation returns its committed revision. */
internal class DeviceMail(private val call: suspend (Command) -> JsonArray) {
    suspend fun pending(address: String): List<SentLetter> = buildList {
        while (true) {
            val cursor = lastOrNull()?.position
            val batch = call(Command.PendingLocal(address, cursor))
            if (batch.isEmpty()) break
            for (row in batch) {
                val item = WirePendingLetter.read(row)
                add(SentLetter(address, item.position, item.revision, item.state, item.letter))
            }
        }
    }

    suspend fun discard(item: SentLetter) {
        val change = WireOutboxChange.Move(item.id, item.revision, WireEvent.Discard)
        check(call(Command.Outbox(item.address, change)).isEmpty())
    }
}
