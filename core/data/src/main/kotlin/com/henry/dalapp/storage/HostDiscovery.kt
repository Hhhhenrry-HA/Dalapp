package com.henry.dalapp.storage

import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.ServiceGrant
import com.henry.dalapp.host.HOST_GROUP_REPLICA_BEGIN
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Use existing discovery rounds for retries, never start another poller. */
internal class ConfigRetry {
    private var failures = 0
    private var lastFailure = 0L

    fun due(recovered: Boolean, now: Long = System.nanoTime()): Boolean {
        if (failures == 0) return false
        if (recovered) return true
        val seconds = when (failures) { 1 -> 8; 2 -> 55; 3 -> 300; else -> return false }
        return now - lastFailure >= seconds * 1_000_000_000L
    }

    fun record(pending: Boolean, now: Long = System.nanoTime()) {
        failures = if (pending) (failures + 1).coerceAtMost(4) else 0
        lastFailure = now
    }
}

/** Recalculate only this device's deadline. A change never cancels an in-flight exchange. */
internal suspend fun StateFlow<Map<String, HostDevice>>.awaitDiscovery(id: String): Boolean {
    suspend fun waitForChange(): Boolean {
        while (true) {
            val device = value[id] ?: return false
            val interval = device.discoveryDelay()
            val changed = withTimeoutOrNull(interval) {
                first { hosts ->
                    val next = hosts[id]
                    next == null || next.online != device.online || next.discoveryDelay() != interval
                }
            } ?: return false
            if (!device.online && changed[id]?.online == true) return true
        }
    }
    return withTimeoutOrNull(DISCOVERY_IDLE_MS) { waitForChange() } ?: false
}

internal fun canReopenHostChannel(action: String) = when (action) {
    "list", "chat", "run", "groupRun", "handoff", HOST_GROUP_REPLICA_BEGIN -> true
    else -> false
}

/** Only meaningful alongside the corresponding in-memory roster. Never persisted across processes. */
internal class HostDiscovery(
    list: HostReply, val retry: ConfigRetry = ConfigRetry(), private val checked: Long = System.nanoTime(),
) {
    val token = list.changeToken
    val roster = list.assistants
    private val memoryRevision = list.revision

    fun justChecked() = System.nanoTime() - checked < 2_000_000_000L

    fun withRoster(list: HostReply) = HostDiscovery(list.copy(revision = memoryRevision), retry, checked)

    fun memoryChanged(grant: ServiceGrant?, list: HostReply): Boolean = grant?.shared == true &&
        (list.changeToken.isEmpty() || list.revision != memoryRevision)
}

/** Minimal roster fields allowed to survive process death in the encrypted pairing store. */
internal fun HostAssistant.forOfflineRoster() = HostAssistant(id, name, modelId, mode, preview = preview, latestTask = latestTask,
    expression = com.henry.dalapp.agent.FriendExpression(voice = expression.voice))

/** An empty roster on a changed token is a real removal, not a cache hit. */
internal fun HostReply.resolveRoster(sent: String, previous: List<HostAssistant>): List<HostAssistant> =
    if (sent.isNotEmpty() && changeToken == sent) previous else assistants

// The native bridge exits after a minute without a frame. Leave scheduling headroom.
internal const val DISCOVERY_IDLE_MS = 55_000L

internal fun HostDevice.discoveryDelay(): Long =
    if (online && assistants.any { it.active != null || it.pendingContinuations > 0 }) 8_000L else DISCOVERY_IDLE_MS
