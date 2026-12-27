package com.henry.dalapp.feature.extensions

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.storage.hostSkillDigest
import com.henry.dalapp.storage.hostSkillId
import com.henry.dalapp.storage.hostSkillKey

internal enum class HostedSkillStatus(val label: Int) {
    UNKNOWN(R.string.hosted_skill_unknown),
    WAITING_CONFIRMATION(R.string.hosted_skill_waiting_confirmation),
    SYNCING(R.string.hosted_skill_syncing),
    PENDING_OFFLINE(R.string.hosted_skill_pending_offline),
    SYNCED(R.string.hosted_skill_synced),
    DISABLED(R.string.hosted_skill_disabled),
    REMOVING(R.string.hosted_skill_removing),
}

internal data class HostedSkillScope(
    val device: HostDevice?,
    val statuses: Map<String, HostedSkillStatus>,
    val removing: List<String>,
)

private fun Collection<HostDevice>.pairedServer(target: HostedId): HostDevice? =
    singleOrNull { it.paired && it.serverId == target.server && it.removal == null }

internal fun hostedSkillScope(target: HostedId, devices: Collection<HostDevice>, skills: List<SkillDocument>): HostedSkillScope {
    val device = devices.pairedServer(target)
    val statuses = skills.associate { skill ->
        val grant = device?.extensions?.get(hostSkillKey(skill.id))
        skill.id to when {
            device == null -> HostedSkillStatus.UNKNOWN
            !skill.enabled && (grant?.shared == true || grant?.pending == true) -> HostedSkillStatus.REMOVING
            !skill.enabled -> HostedSkillStatus.DISABLED
            !device.unified && grant?.shared != true -> HostedSkillStatus.WAITING_CONFIRMATION
            grant?.shared == true && !grant.pending && grant.digest == hostSkillDigest(skill) -> HostedSkillStatus.SYNCED
            device.online -> HostedSkillStatus.SYNCING
            else -> HostedSkillStatus.PENDING_OFFLINE
        }
    }
    val removing = device?.extensions.orEmpty().mapNotNull { (key, grant) ->
        hostSkillId(key)?.takeIf { it !in statuses && (grant.shared || grant.pending) }
    }.sorted()
    return HostedSkillScope(device, statuses, removing)
}

internal data class HostedSkillControls(
    val scope: String,
    val notice: String?,
    val statuses: Map<String, HostedSkillStatus>,
    val removing: List<String>,
    val onOpenCatalog: () -> Unit,
)

/** A read-only view of delivery to this friend's device. All edits use the one phone catalogue. */
@Composable
fun HostedSkillsScreen(
    fleet: HostFleet,
    target: HostedId,
    onGenerate: (HostedId, String) -> Boolean,
    onOpenCatalog: () -> Unit,
    onBack: () -> Unit,
) = key(target) {
    val devices by fleet.devices.collectAsStateWithLifecycle()
    val skills by fleet.skillCatalog.collectAsStateWithLifecycle()
    val scope = remember(target, devices, skills) { hostedSkillScope(target, devices.values, skills) }
    val device = scope.device
    var generationFailed by remember { mutableStateOf(false) }
    val generate: (() -> Unit)? = if (device?.assistants?.any { it.id == target.assistant } != true) null else ({
        val current = fleet.devices.value.values.pairedServer(target)
        generationFailed = current?.assistants?.any { it.id == target.assistant } != true || !onGenerate(target, SKILL_GENERATION_DRAFT)
    })
    SkillsContent(
        skills = skills, onGenerate = generate, onBack = onBack, isMutating = false,
        hosted = HostedSkillControls(
            scope = when {
                device == null -> stringResource(R.string.hosted_skills_unavailable)
                !device.unified -> stringResource(R.string.hosted_skills_legacy, device.name)
                else -> stringResource(R.string.hosted_skills_scope, device.name)
            },
            notice = stringResource(when {
                generationFailed -> R.string.hosted_skills_generation_failed
                generate == null -> R.string.hosted_skills_generation_unavailable
                else -> R.string.hosted_skills_generation_scope
            }),
            statuses = scope.statuses, removing = scope.removing, onOpenCatalog = onOpenCatalog,
        ),
    )
}
