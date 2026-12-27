package com.henry.dalapp.host

import com.henry.dalapp.env.ClientLoginKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.KeyPair
import java.util.Base64

/** The two public keys have separate purposes. This binding is reviewed and sealed with the
 * application grant; no invite secret, manager token or login private key survives on the home. */
@Serializable
data class VpsLogin(val endpoint: String, val publicKey: String) {
    init { require(validBinding(endpoint) && ClientLoginKey.validPublicKey(publicKey)) }
    override fun toString() = "VpsLogin"
}

internal fun validBinding(value: String) = value.length == 44 && try {
    val bytes = Base64.getDecoder().decode(value)
    bytes.size == 32 && Base64.getEncoder().encodeToString(bytes) == value
} catch (_: IllegalArgumentException) { false }

/** The applicant cannot log in yet. The manager forwards these signed bytes over the original
 * authenticated channel, then reviews the full claim from the daemon. Never sign for the applicant. */
@Serializable
class VpsApplication private constructor(private val serverId: String, private val name: String,
    private val key: String, private val login: VpsLogin, private val proof: ClientProof, private val signature: String) {
    internal val request get() = HostRequest(ClientActions.JOIN, serverId, name = name, text = key, clientLogin = login, proof = proof)
    val checkCode get() = clientCheckCode(ClientIdentity.fingerprint(serverId, proof.id, key, login))

    fun encode() = PREFIX + pack(Json.encodeToString(this))
    fun matches(endpoint: FamilyEndpoint, offer: ClientInvitation) = serverId == endpoint.serverId &&
        login.endpoint == endpoint.vpsBinding && offer.vpsBinding == login.endpoint &&
        offer.id == proof.id && offer.secret == proof.challenge

    companion object {
        private const val PREFIX = "dalapp:vps-apply:1/"
        private fun message(request: HostRequest) = ("Dalapp SSH enrollment v1\n" + HostWire.json.encodeToString(request)).encodeToByteArray()

        fun create(offer: FamilyInvite, name: String, keys: KeyPair, ssh: ClientLoginKey): VpsApplication {
            require(validClientName(name))
            val login = VpsLogin(requireNotNull(offer.endpoint.vpsBinding), ssh.publicKey)
            val request = ClientIdentity.join(offer.endpoint.serverId, offer.invitation, name, keys.public, keys.private, login)
            return VpsApplication(request.serverId, name, request.text, login, checkNotNull(request.proof), ssh.signApplication(message(request)))
        }

        fun parse(raw: String): VpsApplication {
            require(raw.length <= 2048 && raw.startsWith(PREFIX))
            val value = Json.decodeFromString<VpsApplication>(unpack(raw.removePrefix(PREFIX)))
            require(value.encode() == raw && validClientName(value.name) && canonicalUuid.matches(value.serverId) &&
                canonicalUuid.matches(value.proof.id) && canonicalUuid.matches(value.proof.challenge))
            require(ClientLoginKey.verifyApplication(value.login.publicKey, message(value.request), value.signature))
            return value
        }
    }
}

internal fun pack(text: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(text.encodeToByteArray())
internal fun unpack(text: String): String = try {
    Base64.getUrlDecoder().decode(text).decodeToString(throwOnInvalidSequence = true)
} catch (_: java.nio.charset.CharacterCodingException) { throw IllegalArgumentException("Invalid invitation encoding") }
