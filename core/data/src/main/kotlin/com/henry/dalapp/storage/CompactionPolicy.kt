package com.henry.dalapp.storage

import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.host.HostCompaction
import com.henry.dalapp.host.HostModelGrant
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.ServiceGrant
import com.henry.dalapp.host.contentDigest
import com.henry.dalapp.host.providerDigest
import kotlinx.serialization.encodeToString

/** Only an explicit, unambiguous choice is a separate model. Missing never means follow-chat. */
private fun Collection<ProviderProfile>.selectedPreset(id: String?): ModelPreset? {
    if (id == null) return null
    return asSequence().flatMap { profile ->
        profile.models.asSequence().filter { it.id == id }.map(profile::toPreset)
    }.singleOrNull()?.takeIf { it.model.isNotBlank() }
}

fun AppSettings.selectedCompactionPreset(profiles: Collection<ProviderProfile>) = profiles.selectedPreset(compactionPresetId)

fun AppSettings.summaryPreset(main: ModelPreset, profiles: Collection<ProviderProfile>): ModelPreset? =
    if (compactionPresetId == null) main else selectedCompactionPreset(profiles)

/** Short-lived confirmation for a manual cut, never persisted. Re-selecting a threshold or
 * summary model affects future admissions; losing either admitted provider invalidates this one. */
class ManualCompaction(val main: ModelPreset, val summary: ModelPreset, private val followChat: Boolean) {
    fun authorized(profiles: Collection<ProviderProfile>): Boolean {
        val available = profiles.selectedPreset(main.id)?.copy(reasoningLevel = main.reasoningLevel)
        return available == main && (if (followChat) main else profiles.selectedPreset(summary.id)) == summary
    }
}

val AppSettings.compactionPolicy get() = HostCompaction(autoCompactPercent, compactionPresetId)

internal fun HostCompaction.digest() = contentDigest(HostWire.json.encodeToString(this))

enum class CompactionSync { READY, PENDING, UNAVAILABLE, UPGRADE }

/** A saved receipt stays valid offline, but it must match today's preference and provider. */
fun HostDevice.compactionSync(settings: AppSettings, profiles: List<ProviderProfile>): CompactionSync {
    if (outdated) return CompactionSync.UPGRADE
    val policy = compactionPolicy(settings, profiles)
    if (policy.modelId != null) {
        val id = settings.selectedCompactionPreset(profiles)?.providerProfileId ?: return CompactionSync.UNAVAILABLE
        val service = grants[id] ?: return CompactionSync.PENDING
        if (!service.shared) return CompactionSync.UNAVAILABLE
        if (id in unsupported) return CompactionSync.UPGRADE
        if (service.pending || policy.grant == null) return CompactionSync.PENDING
    }
    return if (compaction != null && !compaction.pending && compaction.digest == policy.digest()) CompactionSync.READY
        else CompactionSync.PENDING
}

/** When following chat the grant lives on the chat request, not inside the global policy. */
internal fun HostDevice.confirmsCompaction(request: HostRequest, current: HostCompaction, profiles: List<ProviderProfile>): Boolean {
    if (request.compaction != current) return false
    val available = models(profiles)
    val main = available.singleOrNull { it.id == request.modelId && it.grant == request.modelGrant } ?: return false
    return current.summaryModel(main, available) != null
}

fun HostCompaction.summaryModel(main: HostedModel?, models: List<HostedModel>): HostedModel? {
    if (modelId == null) return main
    val expected = grant ?: return null
    return models.singleOrNull { it.id == modelId && it.grant == expected }
}

/** Bind to the desired revision even before its ACK: the server cannot use a stale copy or a namesake. */
internal fun HostCompaction.forDevice(profiles: Collection<ProviderProfile>, grants: Map<String, ServiceGrant>): HostCompaction =
    copy(grant = profiles.desiredModelGrant(modelId, grants))

internal fun Collection<ProviderProfile>.desiredModelGrant(modelId: String?, grants: Map<String, ServiceGrant>): HostModelGrant? {
    if (modelId.isNullOrBlank()) return null
    val service = selectedPreset(modelId)?.providerProfileId ?: return null
    val profile = singleOrNull { it.id == service && it.id.isNotBlank() } ?: return null
    val grant = grants[service]?.takeIf { it.shared && it.digest == providerDigest(profile) } ?: return null
    return HostModelGrant(service, grant.revision)
}
