package com.henry.dalapp.host

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

const val HOST_UNPAIR = "unpair"

/** A paired phone opens the return path over its existing pinned connection. The desktop can
 * address a chat, never an endpoint; pairing tokens and SSH logins stay on the managing phone. */
object OwnerActions {
    const val HOMES = "ownerHomes"
    const val CALL = "ownerCall"
    const val POLL = "ownerPoll"
    const val RESULT = "ownerResult"
    const val ROSTER = "ownerRoster"
    const val UNKNOWN = "OWNER_UNKNOWN"
    val local = setOf(HOMES, CALL)
    val phone = setOf(POLL, RESULT)
}

/** Access identifies this live authorization, not a persistent credential. */
@Serializable
data class OwnerHome(val server: String, val name: String, val access: String, val phone: Boolean = false)

@Serializable
data class OwnerFrame(
    val homes: List<OwnerHome> = emptyList(),
    val access: String = "",
    val id: String = "",
    val payload: JsonObject? = null,
) {
    fun operation(): HostRequest = HostWire.json.decodeFromJsonElement<HostRequest>(requireNotNull(payload)).also {
        require(it.ownerChatAllowed())
    }
    fun answer(reply: HostReply) = copy(payload = HostWire.json.encodeToJsonElement(reply).jsonObject)
    fun response(): HostReply = HostWire.json.decodeFromJsonElement<HostReply>(requireNotNull(payload)).also {
        require(it.version == HostWire.VERSION && it.ownerFrame == null)
    }
    override fun toString() = "OwnerFrame($id)"

    companion object {
        fun call(home: OwnerHome, request: HostRequest): OwnerFrame {
            require(request.ownerChatAllowed())
            return OwnerFrame(access = home.access, payload = HostWire.json.encodeToJsonElement(request).jsonObject)
        }
    }
}

/** This whitelist is checked independently on both sides. Reuse the existing private-chat
 * envelope, not an invitation or a delegation grant. Never forward management or nested calls. */
fun HostRequest.ownerChatAllowed(): Boolean {
    if (version != HostWire.VERSION || serverId.isNotEmpty() || token.isNotEmpty() || proof != null || ownerFrame != null) return false
    if (action == HOST_SELECT_MODEL) return assistantId.isNotBlank() && modelGrant != null && modelId.isNotBlank() && revision > 0 &&
        this == HostRequest(action, assistantId = assistantId, modelId = modelId, modelGrant = modelGrant, revision = revision)
    if (action != "list" && assistantId.isBlank()) return false
    val rights = ClientRights(send = true, approve = true, stop = true, files = true)
    val chat = if (action == "send") copy(userGrant = null) else this
    return privateChatPermits(chat, HostRequest(action), rights)
}
