package com.henry.dalapp.server

import com.henry.dalapp.env.ClientLoginKey
import com.henry.dalapp.env.ClientSshHost
import com.henry.dalapp.env.DalappLanHost
import com.henry.dalapp.host.ClientConnection
import com.henry.dalapp.host.ClientIdentity
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostWire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.security.KeyFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * One short connection to a linked host. The pinned transport and the target's home id are checked
 * before the link id or any signed request is sent; every operation then carries a fresh challenge.
 */
internal suspend fun <T> StoredFamilyLink.connect(block: suspend (ClientConnection) -> T): T = withContext(Dispatchers.IO) {
    val route = link.route
    val ssh = route.sshEndpoint
    val socket = if (ssh != null) {
        val login = ClientLoginKey.restore(Base64.getDecoder().decode(checkNotNull(loginKey)))
        ClientSshHost(ssh.address, ssh.port, checkNotNull(ssh.sshUser), ssh.fingerprint, login).openRpc()
    } else DalappLanHost(route.address, route.port, route.fingerprint).openRpc()
    socket.use {
        suspend fun send(request: HostRequest): HostReply =
            HostWire.json.decodeFromJsonElement<HostReply>(socket.rpc(HostWire.json.encodeToJsonElement(request).jsonObject, 45_000))
        val hello = send(HostRequest("ping"))
        if (!hello.ok || hello.version != HostWire.VERSION || hello.serverId != route.serverId ||
            hello.restrictedClient != link.id.takeIf { ssh != null }) {
            throw IOException("Unexpected Dalapp host")
        }
        val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateKey)))
        block(ClientConnection(route.serverId, link.id, key) { send(it) })
    }
}

/** Checked at install: the stored keys are the ones whose public halves the target granted. */
internal fun StoredFamilyLink.matchesGrant(): Boolean {
    val ssh = link.route.sshEndpoint
    val login = loginKey?.let { ClientLoginKey.restore(Base64.getDecoder().decode(it)).publicKey }
    if ((ssh != null) != (login != null)) return false
    val vps = ssh?.let { com.henry.dalapp.host.VpsLogin(checkNotNull(it.vpsBinding), checkNotNull(login)) }
    return link.fingerprint == ClientIdentity.fingerprint(link.route.serverId, link.id, publicKey, vps)
}
