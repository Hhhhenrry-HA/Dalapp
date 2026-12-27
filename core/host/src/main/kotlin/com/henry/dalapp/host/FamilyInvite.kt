package com.henry.dalapp.host

import com.henry.dalapp.env.dalappLanAddress
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

internal val canonicalUuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
private val digest = Regex("[0-9a-f]{64}")

/** A transport address is not a conversation id. Verify the pin *and* the home before use. */
@Serializable
data class FamilyEndpoint(val address: String, val port: Int, val serverId: String, val fingerprint: String,
    val sshUser: String? = null) {
    init {
        require(canonicalUuid.matches(serverId))
        if (sshUser == null) {
            require(dalappLanAddress(address).isSiteLocalAddress && port in 1024..65535 && digest.matches(fingerprint))
        } else {
            require(port in 1..65535 && com.henry.dalapp.env.isSshHostFingerprint(fingerprint))
            require(sshUser.matches(Regex("[A-Za-z_][A-Za-z0-9_.-]{0,63}")))
            require(address.matches(Regex("[A-Za-z0-9][A-Za-z0-9.-]{0,252}")) ||
                ':' in address && address.matches(Regex("[0-9a-fA-F:.]{2,45}")) &&
                runCatching { java.net.InetAddress.getByName(address) is java.net.Inet6Address }.getOrDefault(false))
        }
    }

    val vpsBinding get() = sshUser?.let { contentDigest(HostWire.json.encodeToString(this)) }
    override fun toString() = "FamilyEndpoint($serverId)"
}

/** Not interchangeable with the management QR. Only the endpoint and the new key's id survive enrollment. */
class FamilyInvite(val endpoint: FamilyEndpoint, val invitation: ClientInvitation) {
    init {
        require(canonicalUuid.matches(invitation.id) && canonicalUuid.matches(invitation.secret))
        require(invitation.vpsBinding == endpoint.vpsBinding)
    }

    fun encode(): String = with(endpoint) {
        if (sshUser == null) "$PREFIX$address:$port/$serverId/$fingerprint/${invitation.id}/${invitation.secret}"
        else "$VPS${pack(HostWire.json.encodeToString(this))}/${invitation.id}/${invitation.secret}"
    }

    companion object {
        private const val PREFIX = "dalapp:family:1/"
        private const val VPS = "dalapp:vps:1/"
        fun parse(raw: String): FamilyInvite {
            if (raw.startsWith(VPS)) {
                require(raw.length <= 1024)
                val parts = raw.removePrefix(VPS).split('/')
                require(parts.size == 3)
                val endpoint = HostWire.json.decodeFromString<FamilyEndpoint>(unpack(parts[0]))
                require(endpoint.sshUser != null)
                return FamilyInvite(endpoint, ClientInvitation(parts[1], parts[2], endpoint.vpsBinding)).also { require(it.encode() == raw) }
            }
            require(raw.length <= 224 && raw.startsWith(PREFIX))
            val parts = raw.removePrefix(PREFIX).split('/')
            require(parts.size == 5)
            val endpoint = FamilyEndpoint(parts[0].substringBefore(':'), requireNotNull(parts[0].substringAfter(':').toIntOrNull()),
                parts[1], parts[2])
            return FamilyInvite(endpoint, ClientInvitation(parts[3], parts[4])).also { require(it.encode() == raw) }
        }
    }
}

/** Human comparison only. Authentication and the final grant still use the full fingerprint. */
fun clientCheckCode(fingerprint: String): String {
    val bytes = java.util.Base64.getDecoder().decode(fingerprint)
    require(bytes.size == 32)
    return bytes.take(8).joinToString("") { "%02X".format(it) }.chunked(4).joinToString(" ")
}

fun validClientName(name: String) = name.length in 1..64 && name.isNotBlank() && name.trim() == name &&
    name.none { it.isISOControl() || it.category == CharCategory.FORMAT }
