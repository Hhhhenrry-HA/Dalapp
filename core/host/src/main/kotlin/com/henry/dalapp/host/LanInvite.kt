package com.henry.dalapp.host

import kotlinx.serialization.Serializable

/** Only the Windows named pipe can issue this operation. A peer on TLS cannot ask for its own code. */
const val LOCAL_PAIRING = "localPairing"

/** Named pipe only: the window stops this computer's host so an installer can replace its files. */
const val LOCAL_SHUTDOWN = "localShutdown"

@Serializable
class LocalPairing(
    val paired: Boolean,
    val addresses: List<String> = emptyList(),
    val invite: String? = null,
    val remainingSeconds: Int = 0,
)

/** Canonical slide from screen to camera, never a URL to open or a reusable phone credential. */
data class LanInvite(val address: String, val port: Int, val serverId: String, val fingerprint: String, val code: String) {
    init {
        FamilyEndpoint(address, port, serverId, fingerprint)
        require(canonicalUuid.matches(code))
    }

    fun encode(): String = "$PREFIX$address:$port/$serverId/$fingerprint/$code"
    fun pair(token: String) = HostRequest("pair", serverId, token, text = code)
    override fun toString() = "LanInvite($serverId)"

    companion object {
        private const val PREFIX = "dalapp:lan:1/"
        fun parse(raw: String): LanInvite {
            require(raw.length <= 200 && raw.startsWith(PREFIX))
            val parts = raw.substring(PREFIX.length).split('/')
            require(parts.size == 4)
            val address = parts[0].substringBefore(':')
            val port = requireNotNull(parts[0].substringAfter(':').toIntOrNull())
            return LanInvite(address, port, parts[1], parts[2], parts[3]).also { require(it.encode() == raw) }
        }
    }
}
