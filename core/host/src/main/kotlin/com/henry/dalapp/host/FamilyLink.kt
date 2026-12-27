package com.henry.dalapp.host

import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.env.ClientLoginKey
import com.henry.dalapp.env.dalappLanAddress
import kotlinx.serialization.Serializable

/**
 * A family delegation link lets the assistants on one Dalapp host (the issuer) hand tasks to chosen
 * assistants on another host (the target). The managing phone sets both ends up over its own pairings:
 * the issuer creates a key that never leaves it, the target registers that key as a delegation-only
 * client grant, and the issuer saves the route. The target checks the current grant on every request.
 */
object FamilyLinkActions {
    /** Issuer host, management pairing only. */
    const val LIST = "familyLinks"
    const val PREPARE = "familyLinkPrepare"
    const val INSTALL = "familyLinkInstall"
    const val REMOVE = "familyLinkRemove"
    /** Target host, management pairing only. Removal uses [ClientActions.REVOKE]. */
    const val GRANT = "familyLinkGrant"
    /** Target host, signed by the link key. */
    const val TARGETS = "familyLinkTargets"
    const val DELEGATE = "familyLinkDelegate"
    const val STATUS = "familyLinkStatus"
    val issuerManagement = setOf(LIST, PREPARE, INSTALL, REMOVE)
    val signed = setOf(TARGETS, DELEGATE, STATUS)
}

private val sha256Hex = Regex("[0-9a-f]{64}")

/**
 * How the issuer reaches the target. Either the target's LAN TLS listener (pinned certificate;
 * loopback only on the VPS that carries the target's relay) or the target VPS's restricted SSH
 * client login (pinned host key). The route never authorizes anything by itself.
 */
@Serializable
data class FamilyLinkRoute(
    val serverId: String,
    val address: String,
    val port: Int,
    val fingerprint: String,
    val sshUser: String? = null,
) {
    init {
        require(canonicalUuid.matches(serverId))
        if (sshUser == null) {
            dalappLanAddress(address)
            require(port in 1024..65535 && sha256Hex.matches(fingerprint))
        } else {
            FamilyEndpoint(address, port, serverId, fingerprint, sshUser)
        }
    }

    /** The VPS client endpoint for an SSH route; its binding names the login at the target. */
    val sshEndpoint: FamilyEndpoint? get() = sshUser?.let { FamilyEndpoint(address, port, serverId, fingerprint, it) }
    val relayed: Boolean get() = sshUser == null && dalappLanAddress(address).isLoopbackAddress
    override fun toString() = "FamilyLinkRoute($serverId)"
}

/** Issuer reply to [FamilyLinkActions.PREPARE]. Public halves only; the private keys stay on the issuer. */
@Serializable
data class FamilyLinkOffer(val id: String, val publicKey: String, val loginKey: String? = null) {
    init {
        require(canonicalUuid.matches(id) && ClientIdentity.decode(publicKey) != null)
        require(loginKey == null || ClientLoginKey.validPublicKey(loginKey))
    }

    fun login(route: FamilyLinkRoute): VpsLogin? = route.sshEndpoint?.let { VpsLogin(checkNotNull(it.vpsBinding), checkNotNull(loginKey)) }
    fun fingerprint(route: FamilyLinkRoute): String = ClientIdentity.fingerprint(route.serverId, id, publicKey, login(route))
}

/** What the issuer stores and shows. [fingerprint] is the grant the target committed. */
@Serializable
data class FamilyLink(val id: String, val name: String, val route: FamilyLinkRoute, val fingerprint: String) {
    init { require(canonicalUuid.matches(id) && validClientName(name)) }
    override fun toString() = "FamilyLink($id)"
}

/** One assistant the link may hand work to, as its own host currently reports it. */
@Serializable
data class FamilyLinkTarget(
    val id: String,
    val name: String,
    val mode: ApprovalMode,
    /** Live run status on the target, or null when idle. */
    val status: String? = null,
    /** The target's current model is available there. */
    val ready: Boolean = false,
)
