package com.henry.dalapp.feature.chat

import androidx.compose.runtime.*
import com.henry.dalapp.contract.resident.WireLetter
import com.henry.dalapp.storage.*

/** Only the rows visible in this editor. The Rust outbox owns their lifecycle. */
internal class SendingTray(val address: String) {
    var items by mutableStateOf<List<SentLetter>>(emptyList())
    var preview by mutableStateOf<WireLetter?>(null)
    operator fun get(id: String) = items.find { it.id == id }
    fun withdrawPreview() {
        preview = null
    }
    fun key(id: String) = "pending:$id"
}
