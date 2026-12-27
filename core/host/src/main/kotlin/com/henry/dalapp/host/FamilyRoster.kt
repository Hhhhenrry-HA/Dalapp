package com.henry.dalapp.host

import com.henry.dalapp.env.LanIdentityChanged

/** The cursor is scoped to one grant. A compact unchanged reply must still name the same
 * assistants and rights. Never merge a client's service view with the device's own providers. */
class FamilyRoster private constructor(
    val token: String,
    val friends: List<HostAssistant>,
    val grant: ClientGrant,
    val services: DesktopServices,
) {
    companion object {
        fun accept(reply: HostReply, serverId: String, clientId: String, previous: FamilyRoster?): FamilyRoster {
            val grant = reply.clientGrant
            if (!reply.ok || reply.serverId != serverId || grant == null || grant.id != clientId ||
                reply.changeToken.isBlank()) throw LanIdentityChanged()
            val services = reply.desktopServices ?: throw LanIdentityChanged()
            if (services.userGrant != null) throw LanIdentityChanged()
            val owners = if (previous != null && previous.token == reply.changeToken) {
                if (previous.grant != grant || reply.assistants.isNotEmpty() && reply.assistants != previous.friends) throw LanIdentityChanged()
                previous.friends
            } else reply.assistants
            if (owners.size != grant.assistants.size || owners.map { it.id }.toSet() != grant.assistants.keys ||
                owners.any { it.id.isBlank() || it.name.isBlank() }) throw LanIdentityChanged()
            return FamilyRoster(reply.changeToken, owners, grant, services)
        }
    }
}
