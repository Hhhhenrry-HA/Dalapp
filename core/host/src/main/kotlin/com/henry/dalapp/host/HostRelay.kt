package com.henry.dalapp.host

import com.henry.dalapp.env.RelayRoute
import com.henry.dalapp.env.RelayState
import kotlinx.serialization.Serializable

/** Management only, Windows hosts only. The phone that manages both devices sets up the relay. */
object HostRelayActions {
    /** Returns the host's relay login key, creating it once, with the current route and state. */
    const val STATUS = "relayStatus"
    /** Saves [HostRequest.relay] and starts publishing. */
    const val SET = "relaySet"
    /** Stops publishing and forgets the route. The key stays so a later relay reuses it. */
    const val CLEAR = "relayClear"
    val all = setOf(STATUS, SET, CLEAR)
}

@Serializable
data class HostRelayStatus(val publicKey: String, val route: RelayRoute? = null, val state: RelayState = RelayState.OFF)
