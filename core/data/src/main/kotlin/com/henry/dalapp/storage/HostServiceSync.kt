package com.henry.dalapp.storage

import com.henry.dalapp.host.HostService
import com.henry.dalapp.host.HostServiceKind
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.ServiceGrant
import com.henry.dalapp.host.contentDigest
import com.henry.dalapp.speech.TtsConfig

enum class HostServiceSyncFailure { INVALID_CONFIGURATION, UNSUPPORTED, STALE }

internal data class HostServiceInputs private constructor(
    private val config: HostService,
    val policy: com.henry.dalapp.host.HostCompaction,
    val defaultPresetId: String?,
    val unreadable: Set<HostServiceKind>,
) {
    constructor(app: AppSettings, speech: TtsConfig?) : this(
        HostService(speech = speech, image = app.imageGen, search = app.webSearch, web = true),
        app.compactionPolicy, app.defaultPresetId,
        buildSet {
            if (speech == null) add(HostServiceKind.SPEECH)
            if (app.imageGenUnavailable) add(HostServiceKind.IMAGE)
            if (app.webSearchUnavailable) add(HostServiceKind.SEARCH)
        },
    )

    /** A missing configuration is authoritative only if its source was readable. */
    fun payload(kind: HostServiceKind): String? = if (kind in unreadable) null
        else kind.project(config)?.let { HostWire.json.encodeToString(it) }

    fun reconcile(grants: Map<HostServiceKind, ServiceGrant>, unified: Boolean): HostServiceSyncPlan {
        val payloads = buildMap {
            for (kind in HostServiceKind.entries) {
                if (unified || grants[kind]?.shared == true) payload(kind)?.let { put(kind, it) }
            }
        }
        val next = grants.project(payloads, unified, unreadable, ::contentDigest)
        return HostServiceSyncPlan(next, payloads)
    }
}

internal class HostServiceSyncPlan(
    val grants: Map<HostServiceKind, ServiceGrant>,
    val payloads: Map<HostServiceKind, String>,
)

/** A logical rejection is scoped to one service; a broken connection or invalid acknowledgment is not. */
internal suspend fun syncPendingHostServices(
    grants: Map<HostServiceKind, ServiceGrant>,
    payloads: Map<HostServiceKind, String>,
    sharing: Boolean,
    rejected: MutableSet<HostServiceKind>,
    exchange: suspend (HostServiceKind, String, Long) -> Long,
    confirmed: suspend (HostServiceKind, ServiceGrant) -> Unit,
    reject: (HostServiceKind, HostServiceSyncFailure) -> Unit,
) {
    for ((kind, grant) in grants) {
        if (!grant.pending || grant.shared != sharing || kind in rejected) continue
        val payload = if (sharing) payloads[kind] ?: continue else ""
        val acknowledged = try {
            exchange(kind, payload, grant.revision)
        } catch (e: HostFailure) {
            val failure = when (e.code) {
                "INVALID" -> HostServiceSyncFailure.INVALID_CONFIGURATION
                "UNSUPPORTED" -> HostServiceSyncFailure.UNSUPPORTED
                "STALE" -> HostServiceSyncFailure.STALE
                else -> throw e
            }
            rejected += kind
            reject(kind, failure)
            continue
        }
        check(acknowledged == grant.revision)
        confirmed(kind, grant.confirmed(acknowledged))
    }
}
