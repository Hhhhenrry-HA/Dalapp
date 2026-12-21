package com.henry.dalapp.feature.extensions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.storage.hostSkillDigest
import com.henry.dalapp.storage.hostSkillId
import com.henry.dalapp.storage.hostSkillKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal enum class HostedSkillStatus(val label: Int, val shared: Boolean = false) {
    UNKNOWN(R.string.hosted_skill_unknown),
    NOT_SHARED(R.string.hosted_skill_not_shared),
    SYNCING(R.string.hosted_skill_syncing, true),
    PENDING_OFFLINE(R.string.hosted_skill_pending_offline, true),
    SYNCED(R.string.hosted_skill_synced, true),
    SYNCED_DISABLED(R.string.hosted_skill_synced_disabled, true),
    REVOKING(R.string.hosted_skill_revoking),
    REVOKED(R.string.hosted_skill_revoked),
    SOURCE_MISSING(R.string.hosted_skill_source_missing, true),
}

internal data class UnlistedHostedSkill(val id: String, val status: HostedSkillStatus)
internal data class HostedSkillScope(
    val device: HostDevice?,
    val statuses: Map<String, HostedSkillStatus>,
    val unlisted: List<UnlistedHostedSkill>,
)

private fun Collection<HostDevice>.pairedServer(target: HostedId): HostDevice? =
    singleOrNull { it.paired && it.serverId == target.server }

internal fun hostedSkillScope(target: HostedId, devices: Collection<HostDevice>, skills: List<SkillDocument>): HostedSkillScope {
    val device = devices.pairedServer(target)
    val statuses = skills.associate { skill ->
        val grant = device?.extensions?.get(hostSkillKey(skill.id))
        skill.id to when {
            device == null -> HostedSkillStatus.UNKNOWN
            grant == null -> HostedSkillStatus.NOT_SHARED
            !grant.shared && grant.pending -> HostedSkillStatus.REVOKING
            !grant.shared -> HostedSkillStatus.REVOKED
            grant.pending || grant.digest != hostSkillDigest(skill) ->
                if (device.online) HostedSkillStatus.SYNCING else HostedSkillStatus.PENDING_OFFLINE
            skill.enabled -> HostedSkillStatus.SYNCED
            else -> HostedSkillStatus.SYNCED_DISABLED
        }
    }
    val unlisted = device?.extensions.orEmpty().mapNotNull { (key, grant) ->
        val id = hostSkillId(key)?.takeUnless { it in statuses } ?: return@mapNotNull null
        when {
            grant.shared -> UnlistedHostedSkill(id, HostedSkillStatus.SOURCE_MISSING)
            grant.pending -> UnlistedHostedSkill(id, HostedSkillStatus.REVOKING)
            else -> null
        }
    }.sortedBy { it.id }
    return HostedSkillScope(device, statuses, unlisted)
}

internal data class HostedSkillControls(
    val scope: String,
    val notice: String?,
    val statuses: Map<String, HostedSkillStatus>,
    val unlisted: List<UnlistedHostedSkill>,
    val canChange: Boolean,
    val onOpenCatalog: () -> Unit,
    val onRevokeUnlisted: (String) -> Unit,
)

private data class SkillSharingChange(val id: String, val source: SkillDocument?, val allow: Boolean)

// Server skills are shared snapshots. Generation produces portable Markdown for deliberate import and sharing.
private const val HOSTED_SKILL_GENERATION = "请把这段对话中可复用的流程整理成一份 SKILL.md。" +
    "文件的 YAML 前置区写出 name 和 description，正文用 Markdown 写清流程。" +
    "请给我完整的文件内容；我会在手机技能库中导入，并决定是否授权给这台服务器。"

/** This page shares a phone catalogue with one paired server. It never reads or changes local chat selection. */
@Composable
fun HostedSkillsScreen(
    fleet: HostFleet,
    target: HostedId,
    onGenerate: (HostedId, String) -> Boolean,
    onOpenCatalog: () -> Unit,
    onBack: () -> Unit,
) = key(target) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val devices by fleet.devices.collectAsStateWithLifecycle()
    val skills by fleet.skillCatalog.collectAsStateWithLifecycle()
    val scope = remember(target, devices, skills) { hostedSkillScope(target, devices.values, skills) }
    val device = scope.device
    var change by remember { mutableStateOf<SkillSharingChange?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<Int?>(null) }

    val generate: (() -> Unit)? = if (device?.assistants?.any { it.id == target.assistant } != true) null else ({
        val current = fleet.devices.value.values.pairedServer(target)
        if (current?.assistants?.any { it.id == target.assistant } != true || !onGenerate(target, HOSTED_SKILL_GENERATION)) {
            notice = R.string.hosted_skills_generation_failed
        }
    })
    SkillsContent(
        skills = skills,
        onToggleSkill = { skill, allow -> change = SkillSharingChange(skill.id, skill, allow) },
        onGenerate = generate, onBack = onBack, isMutating = busy,
        hosted = HostedSkillControls(
            scope = if (device == null) stringResource(R.string.hosted_skills_unavailable)
                else stringResource(R.string.hosted_skills_scope, device.name),
            notice = listOfNotNull(
                notice?.let { context.getString(it) },
                if (device?.online == false) stringResource(R.string.hosted_skills_offline) else null,
                stringResource(if (generate == null) R.string.hosted_skills_generation_unavailable else R.string.hosted_skills_generation_scope),
            ).joinToString("\n"),
            statuses = scope.statuses, unlisted = scope.unlisted, canChange = device != null,
            onOpenCatalog = onOpenCatalog, onRevokeUnlisted = { change = SkillSharingChange(it, null, false) },
        ),
    )
    val pending = change
    if (pending != null && device != null) {
        val sourceChanged = pending.allow && pending.source !in skills
        AlertDialog(
            onDismissRequest = { change = null },
            title = { Text(stringResource(if (pending.allow) R.string.hosted_skills_grant else R.string.hosted_skills_revoke)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(pending.source?.name ?: pending.id)
                    Text(stringResource(if (pending.allow) R.string.hosted_skills_grant_scope else R.string.hosted_skills_revoke_scope, device.name))
                    if (sourceChanged) Text(stringResource(R.string.hosted_skills_source_changed))
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && !sourceChanged, onClick = {
                    change = null
                    notice = null
                    busy = true
                    coroutineScope.launch {
                        try {
                            val current = checkNotNull(fleet.devices.value.values.pairedServer(target))
                            fleet.shareExtension(current.sshId, hostSkillKey(pending.id), pending.allow,
                                expectedServerId = target.server,
                                expectedDigest = pending.source?.takeIf { pending.allow }?.let(::hostSkillDigest))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            notice = R.string.hosted_skills_sync_failed
                        } finally {
                            busy = false
                        }
                    }
                }) { Text(stringResource(if (pending.allow) R.string.hosted_skills_grant else R.string.hosted_skills_revoke)) }
            },
            dismissButton = { TextButton(onClick = { change = null }) { Text(stringResource(R.string.skills_cancel)) } },
        )
    }
}
