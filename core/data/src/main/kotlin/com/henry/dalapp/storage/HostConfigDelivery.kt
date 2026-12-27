package com.henry.dalapp.storage

import com.henry.dalapp.host.*

/** A null protocol list is the removal pass, which must work even if the roster cannot be read. */
internal suspend fun HostConfigPlan.deliver(
    current: Pairing, protocols: List<String>?,
    exchange: suspend (HostRequest) -> HostReply, persist: suspend (Pairing) -> Unit,
): Set<String> {
    var saved = current
    val sending = protocols != null
    val unsupported = mutableSetOf<String>()
    val base = HostRequest("list", saved.serverId, saved.token)
    suspend fun apply(grant: ServiceGrant, request: HostRequest, update: (ServiceGrant) -> Pairing) {
        val response = try { exchange(request.copy(revision = grant.revision)) }
        catch (e: HostFailure) {
            if (e.code !in setOf("STALE", "INVALID", "UNSUPPORTED")) throw e
            if (e.code == "UNSUPPORTED" && request.action == "sync") unsupported += request.itemId
            return // The journal remains pending. Continue with independent updates.
        }
        check(response.ok && response.revision == grant.revision)
        saved = update(grant.confirmed(response.revision))
        persist(saved)
    }
    val updatePolicy = sending == (saved.removal == null)
    // Publish the compression policy before new models. Only their exact revisions can satisfy it.
    saved.compaction?.takeIf { updatePolicy && it.pending }?.let { grant ->
        apply(grant, base.copy(action = HOST_COMPACTION_POLICY, compaction = policy)) { saved.copy(compaction = it) }
    }
    for ((id, grant) in saved.grants) {
        if (!grant.pending || grant.shared != sending) continue
        val profile = if (sending) profiles.getValue(id) else null
        if (profile != null && profile.provider.name !in protocols.orEmpty()) {
            unsupported += id
            continue
        }
        apply(grant, base.copy(action = "sync", itemId = id, provider = profile)) {
            saved.copy(grants = saved.grants + (id to it))
        }
    }
    // Never make a default usable through an older grant or a different provider with the same model ID.
    saved.defaultModel?.takeIf { updatePolicy && it.pending }?.let { grant ->
        val required = default.grant
        if (required == null || saved.grants[required.serviceId]?.applied == required.revision) {
            apply(grant, base.copy(action = HOST_DEFAULT_MODEL, defaultModel = default)) { saved.copy(defaultModel = it) }
        }
    }
    saved.user?.takeIf { it.pending && it.shared == sending }?.let { grant ->
        apply(grant, base.copy(action = "user", text = if (sending) user else "")) { saved.copy(user = it) }
    }
    for ((key, grant) in saved.extensions) {
        if (!grant.pending || grant.shared != sending) continue
        apply(grant, base.copy(action = key.substringBefore(':'), itemId = key.substringAfter(':'),
            text = if (sending) extensions.getValue(key) else "")) {
            saved.copy(extensions = saved.extensions + (key to it))
        }
    }
    return unsupported
}
