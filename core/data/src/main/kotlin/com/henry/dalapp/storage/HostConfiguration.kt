package com.henry.dalapp.storage

import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.host.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** Unlike a connection attempt, a withdrawal of consent must survive process death. */
@Serializable
enum class HostRemoval { CLEARING, UNPAIR_REQUESTED }

/** A cached chat screen may still be open during cleanup. It can inspect or stop existing work,
 * but never start a turn (including translation), approve an edit, upload, or write new state. */
internal fun Pairing.requireAssistantRequest(request: HostRequest) {
    if (removal == null) return
    when (request.action) {
        "stop", "cancelContinuations", "run", "handoff", "tasks", "taskLog", "delegationRuns",
        HOST_COMMAND_TAIL, "download", HOST_PRIVATE_MEMORY_READ, HostPortraitActions.READ,
        HostHistoryActions.SEARCH, HostHistoryActions.LOCATE, HostHistoryActions.DELETE_RECEIPT,
        HostHistoryActions.VERSIONS, HostHistoryActions.VERSION -> return
        "chat", "groupRun", "delegationLog" -> if (request.waitMillis == 0) return
    }
    throw HostFailure("STALE")
}

/** Tombstones retain sequence numbers. Only explicit unified consent can turn one back on. */
internal fun <K, V> Map<K, ServiceGrant>.project(
    source: Map<K, V>, unified: Boolean, unreadable: Set<K> = emptySet(), digest: (V) -> String,
): Map<K, ServiceGrant> = buildMap {
    for ((key, grant) in this@project) {
        put(key, if (key in unreadable || !unified && !grant.shared) grant else grant.change(source[key]?.let(digest)))
    }
    if (unified) for ((key, value) in source) {
        if (key !in this && key !in unreadable) put(key, ServiceGrant(1, digest(value)))
    }
}

internal fun activeExtensions(skills: List<SkillDocument>, mcp: List<McpServerConfig>): Map<String, String> = buildMap {
    for (item in skills) if (item.enabled) put(hostSkillKey(item.id), hostSkillPayload(item))
    for (item in mcp) if (item.enabled) put("mcp:${item.id}", HostWire.json.encodeToString(item))
}

private fun ServiceGrant?.desired(digest: String) = this?.change(digest) ?: ServiceGrant(1, digest)
private fun HostDefaultModel.digest() = contentDigest(HostWire.json.encodeToString(this))

/** One ephemeral snapshot for both digest calculation and delivery. No credentials in the journal. */
internal class HostConfiguration(
    val profiles: Map<String, ProviderProfile>, val user: String, val extensions: Map<String, String>,
    val settings: HostServiceInputs,
) {
    fun plan(row: Pairing): HostConfigPlan {
        check(row.removal == null)
        val services = settings.reconcile(row.services, row.unified)
        val providers = row.grants.project(profiles, row.unified, digest = ::providerDigest)
        val policy = settings.policy.forDevice(profiles.values, providers)
        val default = settings.defaultPresetId?.takeIf { row.unified }?.let { id ->
            profiles.values.desiredModelGrant(id, providers)?.let { HostDefaultModel(id, it) }
        } ?: HostDefaultModel()
        val next = row.copy(
            grants = providers,
            compaction = row.compaction.desired(policy.digest()),
            defaultModel = if (row.unified) row.defaultModel.desired(default.digest()) else row.defaultModel,
            user = if (row.unified || row.user?.shared == true) row.user.desired(contentDigest(user)) else row.user,
            memory = if (row.unified) row.memory.desired(contentDigest("shared")) else row.memory,
            extensions = row.extensions.project(extensions, row.unified, digest = ::contentDigest),
            services = services.grants,
        )
        return HostConfigPlan(next, profiles, user, extensions, services.payloads, policy, default)
    }
}

internal class HostConfigPlan(
    val row: Pairing,
    val profiles: Map<String, ProviderProfile> = emptyMap(),
    val user: String = "",
    val extensions: Map<String, String> = emptyMap(),
    val services: Map<HostServiceKind, String> = emptyMap(),
    val policy: HostCompaction = HostCompaction(),
    val default: HostDefaultModel = HostDefaultModel(),
)

/** Do not read the phone catalogue during cleanup. Even an unreadable credential can be revoked. */
internal fun Pairing.withdraw(): HostConfigPlan {
    check(paired)
    val cleared = copy(
        unified = false, removal = removal ?: HostRemoval.CLEARING,
        grants = grants.mapValues { it.value.change(null) },
        user = user?.change(null), memory = memory?.change(null),
        services = services.mapValues { it.value.change(null) },
        extensions = extensions.mapValues { it.value.change(null) },
        compaction = compaction?.change(HostCompaction().digest()),
        defaultModel = defaultModel?.change(HostDefaultModel().digest()),
    )
    return HostConfigPlan(cleared)
}

internal val Pairing.cleared: Boolean get() = removal != null && !unified && !pendingConfig && memory?.pending != true &&
    (grants.values + extensions.values + services.values + listOfNotNull(user, memory)).none { it.shared }
