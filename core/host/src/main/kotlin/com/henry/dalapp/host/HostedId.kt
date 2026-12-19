package com.henry.dalapp.host

import java.util.UUID

/** Stable across SSH edits. Never route by a device alias, name or current selection. */
data class HostedId(val server: String, val assistant: String) {
    init { require(canonical(server) && canonical(assistant)) }
    val key get() = "host:$server:$assistant"

    companion object {
        private fun canonical(id: String) = id.length == 36 && runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
        fun parse(key: String?): HostedId? {
            val parts = key?.split(':', limit = 3) ?: return null
            if (parts.size != 3 || parts[0] != "host" || !canonical(parts[1]) || !canonical(parts[2])) return null
            return HostedId(parts[1], parts[2])
        }
    }
}
