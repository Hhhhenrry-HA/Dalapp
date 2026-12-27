package com.henry.dalapp.server

import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.agent.isValidSkillId
import com.henry.dalapp.host.HostPhoneEdit
import com.henry.dalapp.host.PhoneProposal
import com.henry.dalapp.host.HostReply
import kotlinx.serialization.encodeToString
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostService
import com.henry.dalapp.host.HostServiceKind
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.HOST_COMPACTION_POLICY
import com.henry.dalapp.host.HOST_DEFAULT_MODEL
import com.henry.dalapp.host.HostCompaction
import com.henry.dalapp.server.ServerEngine.Companion.error
import kotlinx.coroutines.Job
import java.security.MessageDigest

internal const val MAX_PROFILE = com.henry.dalapp.agent.ResidentProfile.MAX_FIELD_LENGTH

/** Device configuration has one writer. Admission and revocation share this short critical section;
 * it never waits on an assistant lane, a remote call, or a job's completion. */
internal class ServerSharing(private val store: ServerStore) {
    @Volatile var config = store.config()
        private set

    private data class Lease(val model: ModelPreset, val job: Job, val summaryId: String?)
    private val leases = mutableMapOf<String, Lease>()

    fun authenticate(req: HostRequest, admitFirst: () -> Boolean): Boolean {
        if (req.serverId != config.serverId || !validUuid(req.token)) return false
        if (req.action == "pair" && config.token.isEmpty()) synchronized(this) {
            if (config.token.isEmpty()) {
                // Never ask for another code when checking a lost receipt for the committed token.
                if (!admitFirst()) return false
                store.pair(req.token)
                config = config.copy(token = req.token)
            }
        }
        return MessageDigest.isEqual(config.token.encodeToByteArray(), req.token.encodeToByteArray())
    }

    /** No live turn or unreturned memory edit may outlive the pairing. Configuration revocations
     * have their own acknowledged writes; do not turn a partial cleanup into success. */
    @Synchronized fun unpair(retire: () -> Boolean): HostReply {
        if (leases.isNotEmpty() || store.activeRuns().isNotEmpty()) return error("BUSY")
        val memory = store.replica().item
        if (config.user.isNotEmpty() || config.providers.values.any { it.item != null } ||
            config.skills.values.any { it.item != null } || config.mcps.values.any { it.item != null } ||
            config.services.values.any { it.item != null } || memory?.enabled == true || !memory?.edits.isNullOrEmpty())
            return error("STALE")
        if (!retire()) return error("BUSY")
        store.unpair()
        config = store.config()
        return HostReply(true, serverId = config.serverId)
    }

    enum class Compression { NONE, AUTO, MANUAL }

    @Synchronized fun admit(owner: String, modelId: String, grant: com.henry.dalapp.host.HostModelGrant?,
        expectedPolicy: HostCompaction? = null, compression: Compression = Compression.AUTO, requirePolicyMatch: Boolean = false,
        launch: (ServerConfig, ModelPreset) -> Job): HostReply? {
        if (leases.size >= 32 || owner in leases) return error("BUSY")
        val model = config.preset(modelId) ?: return error("MODEL_UNAVAILABLE")
        if (grant == null || config.grant(modelId) != grant) return error("STALE")
        if (compression == Compression.MANUAL && expectedPolicy == null) return error("COMPACTION_STALE")
        if ((requirePolicyMatch || expectedPolicy != null) && expectedPolicy != config.policy.item) return error("COMPACTION_STALE")
        val summary = when (compression) {
            Compression.NONE -> null
            Compression.AUTO -> if (config.compaction.percent == com.henry.dalapp.agent.ContextBudget.OFF) null else config.summaryPreset(model)
            Compression.MANUAL -> config.summaryPreset(model) ?: return error("COMPACTION_UNAVAILABLE")
        }
        leases[owner] = Lease(model, launch(config, model), summary?.id)
        return null
    }

    @Synchronized fun <T> withModelGrant(modelId: String, grant: com.henry.dalapp.host.HostModelGrant, block: () -> T): T? =
        if (config.grant(modelId) == grant) block() else null

    @Synchronized fun revokeMemory() { leases.values.toList().forEach { it.job.cancel() } }

    @Synchronized fun release(owner: String) { leases.remove(owner) }

    /** Only the lane holding this exact approval may continue after the phone returns its edit. */
    @Synchronized fun acceptPhoneEdit(owner: String, proposal: PhoneProposal, receipt: HostPhoneEdit): HostReply {
        // Sync may have revoked this lane after it matched the pending approval ID.
        if (leases[owner]?.job?.isActive != true) return error("STALE")
        val revision = receipt.revision
        return when (proposal) {
            is PhoneProposal.User -> {
                if (receipt.skill != null || config.user != proposal.before) return error("STALE")
                sync(HostRequest("user", text = proposal.text, revision = revision), owner)
            }
            is PhoneProposal.Skill -> {
                val edit = proposal.proposal
                if (!edit.updating) return if (receipt.skill == null && revision == 0L) HostReply(true) else error("INVALID")
                val skill = receipt.skill ?: return error("INVALID")
                if (skill != edit.document.copy(updatedAt = skill.updatedAt)) return error("INVALID")
                if (!edit.matches(config.skills[skill.id]?.item)) return error("STALE")
                sync(HostRequest("skill", itemId = skill.id, text = HostWire.json.encodeToString(skill), revision = revision), owner)
            }
        }
    }

    @Synchronized fun sync(req: HostRequest): HostReply = sync(req, null)

    private fun sync(req: HostRequest, origin: String?): HostReply {
        if (req.revision <= 0) return error("INVALID")
        if (req.action == HOST_DEFAULT_MODEL) {
            val choice = req.defaultModel?.takeIf { it.valid() } ?: return error("INVALID")
            return syncGlobal(req, config.defaultModel, choice) { config.copy(defaultModel = it) }
        }
        if (req.action == HOST_COMPACTION_POLICY) {
            val policy = req.compaction?.takeIf { it.valid() } ?: return error("INVALID")
            return syncGlobal(req, config.policy, policy) { config.copy(policy = it) }
        }
        if (req.action == "user") {
            if (req.text.length > MAX_PROFILE) return error("INVALID")
            val previous = config.userRevision
            if (req.revision <= previous) return repeated(req, previous, req.text == config.user)
            if (origin != null && req.revision - 1 != previous) return error("STALE")
            store.user(req.text, req.revision)
            // An empty shared profile can still be editable. A newer revision replaces that right,
            // even if an offline revoke and re-share left the text unchanged.
            val invalidates = previous > 0 || config.user != req.text
            config = config.copy(user = req.text, userRevision = req.revision)
            if (invalidates) leases.filterKeys { it != origin }.values.forEach { it.job.cancel() }
            return synced(req.revision)
        }
        val id = req.itemId
        if (id.isBlank() || id.length > 256 || req.text.length > 1024 * 1024) return error("INVALID")
        return try { syncItem(req, id, origin) } catch (_: kotlinx.serialization.SerializationException) { error("INVALID") }
    }

    /** Neither global preference changes an existing assistant or an already admitted turn. */
    private inline fun <reified T : Any> syncGlobal(
        req: HostRequest, old: Revision<T>, value: T, replace: (Revision<T>) -> ServerConfig,
    ): HostReply {
        if (req.assistantId.isNotEmpty() || req.itemId.isNotEmpty()) return error("INVALID")
        if (req.revision <= old.revision) return repeated(req, old.revision, value == old.item)
        store.share(req.action, GLOBAL_POLICY, req.revision, HostWire.json.encodeToString(value), emptySet())
        config = replace(Revision(req.revision, value))
        return synced(req.revision)
    }

    private fun syncItem(req: HostRequest, id: String, origin: String?): HostReply = when (req.action) {
            "sync" -> update(req, config.providers, req.provider, { provider ->
                provider.id == id && provider.models.all { it.id.isNotBlank() && it.modelId.isNotBlank() } &&
                    provider.models.map { it.id }.distinct().size == provider.models.size
            }) { next -> config.copy(providers = next) }
            "skill" -> update(req, config.skills, decode<SkillDocument>(req), { skill ->
                skill.id == id && isValidSkillId(id) && skill.name.isNotBlank() &&
                    skill.body.isNotBlank() && skill.body.length <= MAX_PROFILE * 4
            }, origin) { next -> config.copy(skills = next) }
            "mcp" -> update(req, config.mcps, decode<McpServerConfig>(req), { mcp ->
                mcp.id == id && validMcp(mcp)
            }) { next -> config.copy(mcps = next) }
            "service" -> syncService(req, id)
            else -> error("UNSUPPORTED")
        }

    private fun syncService(req: HostRequest, id: String): HostReply {
        val kind = HostServiceKind.fromWireId(id) ?: return error("INVALID")
        return update(req, config.services, decode<HostService>(req), { kind.project(it) == it }) {
            config.copy(services = it)
        }
    }

    private inline fun <reified T : Any> decode(req: HostRequest): T? = if (req.text.isEmpty()) null
        else HostWire.json.decodeFromString<T>(req.text)

    private inline fun <reified T : Any> update(
        req: HostRequest, items: Map<String, Revision<T>>, item: T?, valid: (T) -> Boolean,
        origin: String? = null, replace: (Map<String, Revision<T>>) -> ServerConfig,
    ): HostReply {
        val id = req.itemId
        val old = items[id]
        if (old != null && req.revision <= old.revision) return repeated(req, old.revision, item == old.item)
        if (origin != null && req.revision - 1 != old?.revision) return error("STALE")
        if (item != null && !valid(item)) return error("INVALID")
        val next = replace(items + (id to Revision(req.revision, item)))
        val changedModels = if (req.action == "sync") {
            val ids = listOfNotNull(config.providers[id]?.item, next.providers[id]?.item)
                .flatMap { it.models }.map { it.id }.toSet()
            // Offline revoke + re-share can arrive as a single newer grant with the same payload.
            ids.filterTo(mutableSetOf()) { config.grant(it) != next.grant(it) }
        } else emptySet()
        store.share(req.action, id, req.revision, item?.let { HostWire.json.encodeToString(it) }, changedModels)
        config = next
        // All accepted revisions replace the previous grant, even for identical payloads.
        // A previously disabled or absent tool was not part of any admitted tool list.
        val toolRevoked = when (val previous = old?.item) {
            is McpServerConfig -> previous.enabled
            is SkillDocument -> previous.enabled
            is HostService -> true
            else -> false
        }
        for ((model, job, summaryId) in leases.filterKeys { it != origin }.values) {
            if (model.id in changedModels || summaryId != null && summaryId in changedModels ||
                model.supportsTools && toolRevoked) job.cancel()
        }
        return synced(req.revision)
    }

    private fun repeated(req: HostRequest, revision: Long, same: Boolean) =
        if (req.revision == revision && same) synced(revision) else error("STALE").copy(revision = revision)

    private fun synced(revision: Long) = HostReply(true, revision = revision)
}
