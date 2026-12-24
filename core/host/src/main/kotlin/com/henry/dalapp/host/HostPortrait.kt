package com.henry.dalapp.host

import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.PortraitRef
import kotlinx.serialization.Serializable
import java.util.Base64

object HostPortraitActions {
    const val READ = "portraitRead"
    const val STAGE = "portraitStage"
    const val DISCARD = "portraitDiscard"
    const val SAVE = "personaSave"
}

/** An edit's optional upload is scoped to its owner and existing revision. */
@Serializable
data class HostPersonaUpdate(val name: String, val identity: String, val soul: String, val expression: FriendExpression)

/** Only the portrait-specific actions carry chunks. No server or client paths cross the wire. */
@Serializable
data class HostPortraitChunk(val ref: PortraitRef, val offset: Int, val data: String? = null) {
    fun length(): Int? {
        if (!ref.valid() || offset < 0 || offset % BYTES != 0 || offset >= ref.sizeBytes) return null
        return minOf(BYTES.toLong(), ref.sizeBytes - offset).toInt()
    }

    fun bytes(): ByteArray? {
        val length = length() ?: return null
        val encoded = data ?: return null
        if (encoded.length != ((length + 2) / 3) * 4) return null
        return try { Base64.getDecoder().decode(encoded).takeIf { it.size == length } }
        catch (_: IllegalArgumentException) { null }
    }

    override fun toString() = "HostPortraitChunk(offset=$offset)"

    companion object { const val BYTES = 64 * 1024 }
}
