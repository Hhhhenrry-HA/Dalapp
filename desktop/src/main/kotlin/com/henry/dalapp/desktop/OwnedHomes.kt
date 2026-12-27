package com.henry.dalapp.desktop

import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import java.io.IOException

/** Only the local, OS-authenticated pipe can expose these routes. No keys or second invitation
 * in the window. A replacement pairing gets a new home object even if its server id is reused. */
internal class OwnedHomes(
    private val scope: CoroutineScope, private val local: DesktopHome,
    private val attach: (DesktopHome) -> Unit, private val forget: (DesktopHome) -> Unit,
) {
    private val active = mutableMapOf<OwnerHome, DesktopHome>()

    fun start() = scope.launch {
        while (isActive) {
            val response = try { local.call(HostRequest(OwnerActions.HOMES)).ownerFrame }
                catch (_: Exception) { ensureActive(); null }
            // A local pipe outage isn't a revocation. Do not discard unsent drafts on a lost poll.
            if (response != null) {
                val routes = response.homes
                for (old in active.keys - routes.toSet()) active.remove(old)?.let(forget)
                for (route in routes) {
                    val home = active[route]
                    if (home == null) {
                        val remote = DesktopHome(route.server, route.name, { call(route, it) }, pairedHome = route)
                        active[route] = remote
                        attach(remote)
                    } else if (home.state == HomeState.DENIED) attach(home)
                }
            }
            delay(if (response == null) 5_000 else 2_000)
        }
    }

    private suspend fun call(home: OwnerHome, operation: HostRequest): HostReply {
        val frame = OwnerFrame.call(home, operation)
        val result = try { local.call(HostRequest(OwnerActions.CALL, ownerFrame = frame)).ownerFrame }
            catch (e: Rejected) {
                if (e.code == OwnerActions.UNKNOWN) throw IOException("Missing owner receipt")
                throw e
            }
        if (result == null || result.access != home.access || result.id.isEmpty()) throw IOException("Invalid owner receipt")
        val reply = result.response()
        if (reply.error == OwnerActions.UNKNOWN || reply.ok && reply.serverId != home.server)
            throw IOException("Unconfirmed owner operation")
        return reply
    }
}
