package com.henry.dalapp.storage

import android.content.Context
import android.util.AtomicFile
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.env.*
import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Local pairing material is neither portable backup data nor an assistant workspace. */
@Serializable
internal data class Pairing(
    val sshId: String, val endpoint: String, val key: String, val serverId: String,
    val token: String, val name: String, val paired: Boolean = false,
    val grants: Map<String, ServiceGrant> = emptyMap(), val user: ServiceGrant? = null,
    val roster: List<HostAssistant> = emptyList(),
    val extensions: Map<String, ServiceGrant> = emptyMap(),
) {
    override fun toString() = "Pairing($sshId)"
}

data class HostDevice(
    val sshId: String, val name: String, val serverId: String,
    val paired: Boolean, val grants: Map<String, ServiceGrant>, val user: ServiceGrant?,
    val assistants: List<HostAssistant>, val online: Boolean = false,
    val unsupported: Set<String> = emptySet(),
    val extensions: Map<String, ServiceGrant> = emptyMap(),
) {
    fun models(profiles: List<ProviderProfile>) = profiles.filter { profile ->
        val grant = grants[profile.id]
        grant != null && grant.shared && !grant.pending && grant.digest == providerDigest(profile)
    }.flatMap { it.models }
}

class HostFailure(val code: String) : Exception(code)
class HostAlreadyPaired(val deviceName: String) : Exception()

private fun SshEnvironmentConfig.binding() = contentDigest(HostWire.json.encodeToString(
    copy(name = "", remoteRootDir = "", updatedAt = 0L),
))
private suspend fun DalappSshHost.exchange(req: HostRequest): HostReply {
    val raw = rpc(HostWire.json.encodeToJsonElement(req).jsonObject)
    val result = HostWire.json.decodeFromJsonElement<HostReply>(raw)
    if (!result.ok) throw HostFailure(result.error)
    check(result.serverId == req.serverId)
    return result
}

data class HostExtension(val key: String, val name: String, val kind: String)

class HostFleet(
    private val context: Context, private val repo: DalappRepository, private val scope: CoroutineScope,
    private val catalog: com.henry.dalapp.session.SkillCatalog,
) {
    val extensions = combine(catalog.skills, repo.observeMcpServers()) { skills, mcp ->
        skills.map { HostExtension("skill:${it.id}", it.name, "skill") } +
            mcp.map { HostExtension("mcp:${it.id}", it.name, "mcp") }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private suspend fun extensionValues(): Map<String, String> {
        val skills = repo.editSkills { listSkills() }
        val mcp = repo.observeMcpServers().first()
        return buildMap {
            for (item in skills) put("skill:${item.id}", HostWire.json.encodeToString(item))
            for (item in mcp) put("mcp:${item.id}", HostWire.json.encodeToString(item))
        }
    }
    private val storage = AtomicFile(File(context.noBackupFilesDir, "dalapp-pairings.json"))
    private val disk = Mutex()
    private val lanes = ConcurrentHashMap<String, Mutex>()
    private val saved = MutableStateFlow<Map<String, Pairing>>(emptyMap())
    private val live = MutableStateFlow<Map<String, HostDevice>>(emptyMap())
    val devices = live.asStateFlow()
    val profiles = repo.observeProviderProfiles().stateIn(scope, SharingStarted.Eagerly, emptyList())
    val servers = repo.observeSshEnvironments().stateIn(scope, SharingStarted.Eagerly, emptyList())
    val storageFailed = MutableStateFlow(false)
    private val initialized = MutableStateFlow(false)
    val storageReady = initialized.asStateFlow()
    private val loaded = scope.async(Dispatchers.IO) {
        try {
            val rows = try { HostWire.json.decodeFromString<List<Pairing>>(storage.readFully().decodeToString()) }
                catch (_: java.io.FileNotFoundException) { emptyList() }
            saved.value = rows.associateBy { it.sshId }
            live.value = rows.associate { it.sshId to it.view() }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { storageFailed.value = true }
        finally { initialized.value = true }
    }

    init {
        scope.launch(Dispatchers.IO) {
            loaded.await()
            combine(repo.observeProviderProfiles(), repo.hostUser(), repo.observeSshEnvironments(),
                catalog.skills, repo.observeMcpServers()) { _, _, _, _, _ -> Unit }
                .conflate().collect { refreshAll() }
        }
    }

    private fun Pairing.view(previous: HostDevice? = null) = HostDevice(sshId, name, serverId, paired, grants, user,
        previous?.assistants ?: roster, previous?.online == true, previous?.unsupported.orEmpty(), extensions)

    private suspend fun persist(row: Pairing) = disk.withLock {
        val next = saved.value + (row.sshId to row)
        val bytes = HostWire.json.encodeToString(next.values.toList()).encodeToByteArray()
        val stream = storage.startWrite()
        try { stream.write(bytes); storage.finishWrite(stream) }
        catch (e: Throwable) { storage.failWrite(stream); throw e }
        saved.value = next
        live.update { it + (row.sshId to row.view(it[row.sshId])) }
    }

    private suspend fun <T> serial(id: String, action: suspend () -> T): T = withContext(Dispatchers.IO) {
        loaded.await()
        check(!storageFailed.value)
        lanes.computeIfAbsent(id) { Mutex() }.withLock { action() }
    }

    private suspend fun <T> connected(row: Pairing, action: suspend (DalappSshHost) -> T): T {
        try {
            val config = repo.observeSshEnvironments().first().single { it.id == row.sshId }
            check(config.binding() == row.endpoint)
            return repo.useHostConnection(config) { action(DalappSshHost(config, row.key)) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (e !is HostFailure || e.code == "AUTH") live.update { it + (row.sshId to row.view()) }
            throw e
        }
    }

    suspend fun inspect(config: SshEnvironmentConfig, key: String) = repo.useHostConnection(config) {
        DalappSshHost(config, key).inspect()
    }

    suspend fun recoverDeployment(config: SshEnvironmentConfig, key: String) = serial(config.id) {
        repo.useHostConnection(config) { DalappSshHost(config, key).recoverDeployment() }
    }

    private suspend fun deploy(client: DalappSshHost, upgrade: Boolean) {
        val zip = File.createTempFile("dalapp-server-", ".zip", context.cacheDir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            context.assets.open("dalapp-server.zip").use { input ->
                java.security.DigestOutputStream(zip.outputStream(), digest).use { input.copyTo(it) }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (upgrade) client.upgrade(zip, hash) else client.install(zip, hash)
        } finally { zip.delete() }
    }

    suspend fun enroll(config: SshEnvironmentConfig, key: String, selected: ProviderProfile, installed: Boolean) = serial(config.id) {
        require(selected.models.isNotEmpty() && repo.hostProfiles().single { it.id == selected.id } == selected)
        repo.useHostConnection(config) {
            val client = DalappSshHost(config, key)
            if (!installed) deploy(client, false)
            val ping = HostWire.json.decodeFromJsonElement<HostReply>(client.ping())
            check(ping.ok && ping.serverId.isNotBlank())
            val old = saved.value[config.id]
            check(old == null || old.serverId == ping.serverId)
            // One Dalapp server has exactly one phone-side pairing; another saved SSH entry may reach the same machine.
            saved.value.values.firstOrNull { it.sshId != config.id && it.paired && it.serverId == ping.serverId }
                ?.let { throw HostAlreadyPaired(it.name) }
            val row = old?.copy(endpoint = config.binding(), key = key, name = config.name)
                ?: Pairing(config.id, config.binding(), key, ping.serverId, UUID.randomUUID().toString(), config.name)
            // Persist the pairing secret before first contact: losing the ACK must not orphan the server.
            if (old == null) persist(row)
            client.exchange(HostRequest("pair", row.serverId, row.token))
            val digest = providerDigest(selected)
            val grant = row.grants[selected.id]?.change(digest) ?: ServiceGrant(1, digest)
            persist(row.copy(paired = true, grants = row.grants + (selected.id to grant)))
        }
        syncLocked(config.id)
    }

    suspend fun upgrade(id: String) = serial(id) {
        connected(saved.value.getValue(id)) { deploy(it, true) }
        syncLocked(id)
    }

    suspend fun uninstall(id: String) = serial(id) {
        val row = saved.value.getValue(id)
        check((row.grants.values + row.extensions.values + listOfNotNull(row.user)).none { it.shared || it.pending })
        connected(row) { it.uninstall() }
        persist(row.copy(paired = false))
        live.update { it + (id to saved.value.getValue(id).view()) }
    }

    suspend fun share(id: String, service: String, allow: Boolean) = serial(id) {
        val row = saved.value.getValue(id)
        val digest = if (allow) providerDigest(repo.hostProfiles().single { it.id == service }) else null
        val grant = row.grants[service]?.change(digest) ?: ServiceGrant(1, digest)
        persist(row.copy(grants = row.grants + (service to grant)))
        syncLocked(id)
    }

    suspend fun shareExtension(id: String, key: String, allow: Boolean) = serial(id) {
        val row = saved.value.getValue(id)
        require(row.paired && (key in row.extensions || allow))
        val digest = if (allow) contentDigest(extensionValues().getValue(key)) else null
        val grant = row.extensions[key]?.change(digest) ?: ServiceGrant(1, digest)
        persist(row.copy(extensions = row.extensions + (key to grant)))
        syncLocked(id)
    }

    suspend fun shareUser(id: String, allow: Boolean) = serial(id) {
        val row = saved.value.getValue(id)
        val digest = if (allow) contentDigest(repo.hostUser().first().orEmpty()) else null
        persist(row.copy(user = row.user?.change(digest) ?: ServiceGrant(1, digest)))
        syncLocked(id)
    }

    private val dispatching = ConcurrentHashMap.newKeySet<String>()

    fun reserveHandoff(id: String): () -> Unit {
        check(dispatching.add(id))
        return { dispatching.remove(id) }
    }

    fun targets() = devices.value.values.filter { it.paired }.flatMap { host ->
        host.assistants.map { assistant ->
            ConversationSummary(HostedId(host.serverId, assistant.id).key, "${assistant.name} · ${host.name}",
                assistant.modelId, com.henry.dalapp.agent.ReasoningLevel.AUTO, assistant.mode,
                host.sshId, false, 0, 0, isAssistant = true)
        }
    }

    fun unavailable(target: HostedId): Boolean {
        val device = devices.value.values.singleOrNull { it.serverId == target.server && it.paired && it.online } ?: return true
        val assistant = device.assistants.singleOrNull { it.id == target.assistant } ?: return true
        return assistant.active != null || device.models(profiles.value).none { it.id == assistant.modelId }
    }

    suspend fun dispatch(item: Delegation, target: ConversationSummary, issuer: String, instruction: String) {
        val key = requireNotNull(HostedId.parse(item.targetId))
        val row = devices.value.getValue(target.workspacePath)
        require(row.serverId == key.server && target.id == item.targetId)
        try {
            val reply = request(row.sshId, HostRequest("send", key.server, assistantId = key.assistant,
                runId = item.id, issuer = issuer, text = "${item.title}\n\n$instruction", mode = target.approvalMode,
                modelId = requireNotNull(target.presetId)))
            repo.delegations.reconcile(item, checkNotNull(reply.run))
        } catch (error: HostFailure) {
            if (error.code !in setOf("BUSY", "MODEL_UNAVAILABLE", "NOT_FOUND", "INVALID", "STALE")) throw error
            repo.delegations.finish(item.id, DelegationStatus.FAILED, "接手助手忙碌、配置已变化或不可用，未接手任务。")
        }
    }

    private suspend fun checkHandoffs(row: Pairing, client: DalappSshHost, roster: List<HostAssistant>) {
        for (item in repo.delegations.outstanding()) {
            val target = HostedId.parse(item.targetId) ?: continue
            if (target.server != row.serverId || item.id in dispatching) continue
            val active = roster.singleOrNull { it.id == target.assistant }?.active
            try {
                val run = active?.takeIf { it.id == item.id } ?: client.exchange(HostRequest("run", row.serverId,
                    row.token, assistantId = target.assistant, runId = item.id)).run ?: continue
                repo.delegations.reconcile(item, run)
            } catch (e: HostFailure) {
                if (e.code != "NOT_FOUND") throw e
                repo.delegations.finish(item.id, DelegationStatus.INTERRUPTED, "未查到原运行记录，请核实，不会自动重发。")
            }
        }
    }

    suspend fun refreshAll() = supervisorScope {
        loaded.await()
        for (row in saved.value.values.filter { it.paired }) launch {
            try { refresh(row.sshId) } catch (e: CancellationException) { throw e }
            catch (_: Exception) { live.update { map -> map[row.sshId]?.let { map + (row.sshId to it.copy(online = false)) } ?: map } }
        }
    }

    suspend fun refresh(id: String) = serial(id) { syncLocked(id) }

    private suspend fun syncLocked(id: String) {
        var row = saved.value.getValue(id)
        check(row.paired)
        val profiles = repo.hostProfiles().associateBy { it.id }
        val user = repo.hostUser().first().orEmpty()
        val values = if (row.extensions.values.any { it.shared }) extensionValues() else emptyMap()
        val desired = row.copy(grants = row.grants.mapValues { (key, grant) -> grant.reconcile(profiles[key]) },
            extensions = row.extensions.mapValues { (key, grant) -> if (grant.shared) grant.change(values[key]?.let(::contentDigest)) else grant },
            user = row.user?.let { if (it.shared) it.change(contentDigest(user)) else it })
        if (desired != row) { persist(desired); row = desired }
        connected(row) { client ->
            val unsupported = mutableSetOf<String>()
            val base = HostRequest("list", row.serverId, row.token)
            val list = client.exchange(base)
            checkHandoffs(row, client, list.assistants)
            for (sharing in listOf(false, true)) {
                for ((key, grant) in row.grants) {
                    if (!grant.pending || grant.shared != sharing) continue
                    val profile = if (sharing) profiles.getValue(key) else null
                    if (profile != null && profile.provider.name !in list.protocols) { unsupported += key; continue }
                    val reply = client.exchange(base.copy(action = "sync", itemId = key, revision = grant.revision, provider = profile))
                    check(reply.revision == grant.revision)
                    row = row.copy(grants = row.grants + (key to grant.confirmed(reply.revision)))
                    persist(row)
                }
                row.user?.takeIf { it.pending && it.shared == sharing }?.let { grant ->
                    val reply = client.exchange(base.copy(action = "user", text = if (sharing) user else "", revision = grant.revision))
                    check(reply.revision == grant.revision)
                    row = row.copy(user = grant.confirmed(reply.revision)); persist(row)
                }
                for ((key, grant) in row.extensions) {
                    if (!grant.pending || grant.shared != sharing) continue
                    val reply = try {
                        client.exchange(base.copy(action = key.substringBefore(':'), itemId = key.substringAfter(':'),
                            text = if (sharing) values.getValue(key) else "", revision = grant.revision))
                    } catch (e: HostFailure) {
                        if (e.code !in setOf("UNSUPPORTED", "INVALID")) throw e
                        unsupported += key
                        continue
                    }
                    check(reply.revision == grant.revision)
                    row = row.copy(extensions = row.extensions + (key to grant.confirmed(reply.revision)))
                    persist(row)
                }
            }
            val roster = list.assistants.map { HostAssistant(it.id, it.name, it.modelId, it.mode) }
            if (roster != row.roster) { row = row.copy(roster = roster); persist(row) }
            live.update { it + (id to row.view().copy(assistants = list.assistants, online = true, unsupported = unsupported)) }
        }
    }

    suspend fun request(id: String, request: HostRequest): HostReply = serial(id) {
        val row = saved.value.getValue(id)
        require(row.paired && request.serverId == row.serverId)
        require(request.action in setOf("create", "update", "delete", "chat", "send", "approve", "stop", "run"))
        connected(row) { it.exchange(request.copy(token = row.token)) }
    }
}
