package com.henry.dalapp.host

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** The original pairing owns administration. A client key is unique to one grant on one home. */
object ClientActions {
    const val DIRECTORY = "clientDirectory"
    const val INVITE = "clientInvite"
    const val CANCEL = "clientCancel"
    const val CONFIRM = "clientConfirm"
    const val REVOKE = "clientRevoke"
    const val JOIN = "clientJoin"
    const val CHALLENGE = "clientChallenge"
    const val VPS_INVITE = "clientVpsInvite"
    const val VPS_APPLY = "clientVpsApply"
    val management = setOf(DIRECTORY, INVITE, CANCEL, CONFIRM, REVOKE)
    val vpsManagement = setOf(VPS_INVITE, VPS_APPLY)
}

/** Presence is permission to read the private conversation. Nothing implies administration. */
@Serializable
data class ClientRights(
    val send: Boolean = false,
    val approve: Boolean = false,
    val stop: Boolean = false,
    val files: Boolean = false,
    /** A restricted SSH login can be granted conversation, never an assistant tool invocation. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val textOnly: Boolean = false,
) {
    val canSend get() = send || textOnly
    val canUpload get() = files && send && !textOnly
    fun validFor(viaSsh: Boolean) = if (viaSsh) !send && !approve else !textOnly
}

/** [delegation] marks a family delegation link held by another Dalapp host: it may only list the
 * named assistants, hand them a task and read that task's status, never read a conversation. */
@Serializable
data class ClientGrant(
    val id: String, val name: String, val fingerprint: String, val assistants: Map<String, ClientRights>,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val delegation: Boolean = false,
)

@Serializable
data class ClientInvitation(val id: String, val secret: String, val vpsBinding: String? = null) {
    override fun toString() = "ClientInvitation($id)"
    companion object { const val LIFETIME_SECONDS = 120 }
}

@Serializable
data class ClientApplicant(val id: String, val name: String, val fingerprint: String)

@Serializable
enum class VpsAccess { DISABLED, READY, CHECK }

@Serializable
data class ClientDirectoryView(
    val clients: List<ClientGrant>,
    val invitation: ClientInvitation? = null,
    val applicant: ClientApplicant? = null,
    val secondsRemaining: Int = 0,
    val vpsAccess: VpsAccess? = null,
    val vpsBinding: String? = null,
)

@Serializable
data class ClientProof(val id: String, val challenge: String, val signature: String) {
    override fun toString() = "ClientProof($id)"
}

/** A fresh challenge belongs to an authenticated transport to the intended home. No private key
 * is exported, and the signature covers the entire typed request including the destination. */
object ClientIdentity {
    fun encode(key: PublicKey): String = Base64.getEncoder().encodeToString(key.encoded)

    private val p256 by lazy {
        java.security.AlgorithmParameters.getInstance("EC").run {
            init(java.security.spec.ECGenParameterSpec("secp256r1"))
            getParameterSpec(java.security.spec.ECParameterSpec::class.java)
        }
    }

    fun decode(encoded: String): PublicKey? {
        if (encoded.length !in 1..256) return null
        return try {
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(encoded))) as? ECPublicKey
                ?: return null
            val spec = key.params
            key.takeIf { spec.curve == p256.curve && spec.generator == p256.generator && spec.order == p256.order &&
                spec.cofactor == p256.cofactor && encode(it) == encoded }
        } catch (_: GeneralSecurityException) { null }
          catch (_: IllegalArgumentException) { null }
    }

    fun fingerprint(serverId: String, id: String, encoded: String, login: VpsLogin? = null): String =
        if (login == null) contentDigest("Dalapp client v1\n$serverId\n$id\n$encoded")
        else contentDigest("Dalapp VPS client v1\n$serverId\n$id\n$encoded\n${login.endpoint}\n${login.publicKey}")

    fun join(serverId: String, invitation: ClientInvitation, name: String, publicKey: PublicKey, privateKey: PrivateKey,
        login: VpsLogin? = null): HostRequest =
        HostRequest(ClientActions.JOIN, serverId, name = name, text = encode(publicKey), clientLogin = login)
            .signed(invitation.id, invitation.secret, privateKey)

    fun HostRequest.signed(id: String, nonce: String, key: PrivateKey): HostRequest {
        require(proof == null && token.isEmpty() && serverId.isNotEmpty())
        val unsigned = copy(proof = ClientProof(id, nonce, ""))
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(unsigned.signingBytes())
            Base64.getEncoder().encodeToString(sign())
        }
        return unsigned.copy(proof = ClientProof(id, nonce, signature))
    }

    internal fun verify(request: HostRequest, key: PublicKey): Boolean {
        val proof = request.proof ?: return false
        if (request.token.isNotEmpty() || proof.signature.length !in 1..128) return false
        return try {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(request.copy(proof = proof.copy(signature = "")).signingBytes())
                verify(Base64.getDecoder().decode(proof.signature))
            }
        } catch (_: GeneralSecurityException) { false }
          catch (_: IllegalArgumentException) { false }
    }

    private fun HostRequest.signingBytes() = ("Dalapp client request v1\n" + HostWire.json.encodeToString(this)).encodeToByteArray()
}
