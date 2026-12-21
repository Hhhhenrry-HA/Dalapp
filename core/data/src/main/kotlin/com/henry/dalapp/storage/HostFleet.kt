package com.henry.dalapp.storage

import android.content.Context
import android.util.AtomicFile
import com.henry.dalapp.agent.AssistantAvailability
import com.henry.dalapp.agent.AssistantConnection
import com.henry.dalapp.agent.AssistantWork
import com.henry.dalapp.agent.DelegationBlock
import com.henry.dalapp.agent.DelegationTarget
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.env.*
import com.henry.dalapp.host.*
import com.henry.dalapp.speech.TtsConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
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
    val memory: ServiceGrant? = null,
    val services: Map<HostServiceKind, ServiceGrant> = emptyMap(),
) {
    override fun toString() = "Pairing($sshId)"
}

data class HostedModel(
    val id: String, val name: String, val service: String, val grant: HostModelGrant,
    val supportsReasoning: Boolean = false,
    val reasoningLevel: com.henry.dalapp.agent.ReasoningLevel = com.henry.dalapp.agent.ReasoningLevel.OFF,
    val draftPreset: com.henry.dalapp.agent.ModelPreset? = null,
)

/** Pairings saved before protocol 7 cached each assistant's separate command grant in the roster.
 * That grant no longer exists; drop it here once. Remove with the next pairing format change. */
internal fun decodePairings(text: String): List<Pairing> {
    val rows = HostWire.json.parseToJsonElement(text).jsonArray.map { row ->
        val pairing = row.jsonObject
        val roster = pairing["roster"]?.jsonArray ?: return@map pairing
        JsonObject(pairing + ("roster" to JsonArray(roster.map { JsonObject(it.jsonObject - "commands") })))
    }
    return HostWire.json.decodeFromJsonElement<List<Pairing>>(JsonArray(rows))
}

data class HostDevice(
    val sshId: String, val name: String, val serverId: String,
    val paired: Boolean, val grants: Map<String, ServiceGrant>, val user: ServiceGrant?,
    val assistants: List<HostAssistant>, val online: Boolean = false,
    val unsupported: Set<String> = emptySet(),
    val memorySyncFailed: Boolean = false,
    val extensions: Map<String, ServiceGrant> = emptyMap(),
    val memory: ServiceGrant? = null,
    val outdated: Boolean = false,
    val services: Map<HostServiceKind, ServiceGrant> = emptyMap(),
    val serviceFailures: Map<HostServiceKind, HostServiceSyncFailure> = emptyMap(),
) {
    val needsUpgrade get() = outdated || unsupported.any { grants[it]?.shared == true }

    /** Only an unambiguous model in a confirmed service can be selected or delegated to. */
    fun models(profiles: List<ProviderProfile>): List<HostedModel> = profiles.flatMap { profile ->
        val grant = grants[profile.id]
        if (grant == null || !grant.shared || grant.pending || grant.digest != providerDigest(profile)) emptyList()
        else profile.models.map { model ->
            HostedModel(model.id, model.effectiveDisplayName(), profile.effectiveName(), HostModelGrant(profile.id, grant.applied),
                model.supportsReasoning, model.reasoningLevel, profile.toPreset(model).copy(apiKey = ""))
        }
    }.groupBy { it.id }.values.mapNotNull { it.singleOrNull() }
}

class HostFailure(val code: String) : Exception(code)
class HostAlreadyPaired(val deviceName: String) : Exception()

// Keep the persisted endpoint digest format; presentation and assistant consent are not this pairing.
internal fun SshEnvironmentConfig.dalappBinding() = contentDigest(HostWire.json.encodeToString(
    copy(name = "", remoteRootDir = "", updatedAt = 0L, assistantHostKey = null, assistantIds = emptySet()),
))

internal fun decodeDalappReply(raw: JsonObject): HostReply {
    if (raw["version"] != JsonPrimitive(HostWire.VERSION)) throw IOException("Incompatible Dalapp server protocol")
    return try { HostWire.json.decodeFromJsonElement<HostReply>(raw) }
    catch (_: IllegalArgumentException) { throw IOException("Invalid Dalapp server reply") }
}

private fun verifiedPing(raw: JsonObject): HostReply = decodeDalappReply(raw).also {
    if (!it.ok || it.serverId.isBlank()) throw IOException("Invalid Dalapp server identity")
}

private fun HostReply.checkedFor(req: HostRequest): HostReply {
    if (!ok) throw HostFailure(error)
    check(serverId == req.serverId)
    return this
}

/** Verify the service before a newly opened transport receives a pairing token or a configuration. */
private class PairedTransport(private val connection: DalappSshHost.RpcConnection) : java.io.Closeable {
    private val start = Mutex()
    private var verified = false

    suspend fun verified(serverId: String, admit: suspend (suspend () -> Unit) -> Unit): DalappSshHost.RpcConnection {
        start.withLock {
            if (!verified) {
                val raw = connection.rpc(buildJsonObject { put("action", "ping") }, 30_000L, admit)
                if (raw["error"] == JsonPrimitive("UNAVAILABLE")) throw IOException("Dalapp server unavailable")
                if (raw["version"] != JsonPrimitive(HostWire.VERSION)) {
                    val version = (raw["version"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                    if (version != null && version in 1 until HostWire.VERSION) throw HostFailure("OUTDATED")
                    throw HostFailure("UNSUPPORTED")
                }
                if (verifiedPing(raw).serverId != serverId) throw HostFailure("AUTH")
                verified = true
            }
        }
        return connection
    }

    fun openSibling() = connection.openSibling()?.let(::PairedTransport)

    override fun close() = connection.close()
}

private fun Pairing.binding() = DalappConnectionPool.Binding(sshId, endpoint, key, serverId, token)

internal fun pairingFileAbsent(file: File): Boolean {
    fun absent(path: File): Boolean = try {
        Files.readAttributes(path.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        false
    } catch (_: NoSuchFileException) { true }
    // A directory/access failure, unfinished first write, or unreadable legacy backup is not an empty store.
    check(Files.readAttributes(checkNotNull(file.parentFile).toPath(), BasicFileAttributes::class.java).isDirectory)
    return absent(file) && absent(File("${file.path}.bak")) && absent(File("${file.path}.new"))
}

data class HostExtension(val key: String, val name: String, val kind: String)

class HostFleet(
    private val context: Context, private val repo: DalappRepository, private val scope: CoroutineScope,
    private val catalog: com.henry.dalapp.session.SkillCatalog,
    speech: Flow<TtsConfig?>,
) {
    val skillCatalog get() = catalog.skills
    val extensions = combine(skillCatalog, repo.observeMcpServers()) { skills, mcp ->
        skills.map { HostExtension(hostSkillKey(it.id), it.name, "skill") } +
            mcp.map { HostExtension("mcp:${it.id}", it.name, "mcp") }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private suspend fun extensionValues(): Map<String, String> {
        val skills = repo.editSkills { listSkills() }
        val mcp = repo.observeMcpServers().first()
        return buildMap {
            for (item in skills) put(hostSkillKey(item.id), hostSkillPayload(item))
            for (item in mcp) put("mcp:${item.id}", HostWire.json.encodeToString(item))
        }
    }
    private val serviceSources = combine(repo.preferences.settings, speech, ::HostServiceInputs).distinctUntilChanged()
    val serviceAvailability = serviceSources.map { source ->
        HostServiceKind.entries.associateWith(source::availability)
    }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    private val pairingFile = File(context.noBackupFilesDir, "dalapp-pairings.json")
    private val mediaCache = HostedMediaCache(File(context.cacheDir, "hosted-media"))
    private val storage = AtomicFile(pairingFile)
    private val disk = Mutex()
    private val connections = DalappConnectionPool<PairedTransport>(scope)
    private val lanes = ConcurrentHashMap<String, Mutex>()
    private val saved = MutableStateFlow<Map<String, Pairing>>(emptyMap())
    private val live = MutableStateFlow<Map<String, HostDevice>>(emptyMap())
    val devices = live.asStateFlow()
    val profiles = repo.observeProviderProfiles().stateIn(scope, SharingStarted.Eagerly, emptyList())
    private val sshConfigs = repo.observeSshEnvironments().retryWhen { error, _ ->
        if (error !is Exception || error is CancellationException) throw error
        connections.invalidate { true }
        live.update { map -> map.mapValues { (_, device) -> device.copy(online = false) } }
        emit(emptyList())
        delay(5_000)
        true
    }.shareIn(scope, SharingStarted.Eagerly, replay = 1)
    val servers = sshConfigs.stateIn(scope, SharingStarted.Eagerly, emptyList())
    val storageFailed = MutableStateFlow(false)
    private val initialized = MutableStateFlow(false)
    val storageReady = initialized.asStateFlow()
    private val loaded = scope.async(Dispatchers.IO) {
        try {
            val raw = if (pairingFileAbsent(pairingFile)) null else storage.readFully().decodeToString(throwOnInvalidSequence = true)
            // The previous pairing file was a JSON array. Upgrade it before any transport starts.
            val legacy = raw?.trimStart()?.startsWith("[") == true
            val rows = when {
                raw == null -> emptyList()
                legacy -> decodePairings(raw)
                else -> decodePairings(SecretCipher.decrypt(raw))
            }
            val indexed = rows.associateBy { it.sshId }
            check(indexed.size == rows.size && rows.filter { it.paired }.groupBy { it.serverId }.values.none { it.size > 1 })
            if (legacy) {
                for (config in repo.observeSshEnvironments().first()) {
                    val row = indexed[config.id] ?: continue
                    if (config.assistantHostKey == null && config.dalappBinding() == row.endpoint) {
                        check(repo.saveSshEnvironment(config.copy(assistantHostKey = row.key), config))
                    }
                }
                storePairings(rows)
            }
            saved.value = indexed
            live.value = rows.associate { it.sshId to it.view() }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { storageFailed.value = true }
        finally { initialized.value = true }
    }

    private val sshBindings = sshConfigs.map { configs -> configs.associate { it.id to it.dalappBinding() } }
        .distinctUntilChanged()
        .onEach { bindings -> connections.invalidate { bindings[it.sshId] != it.endpoint } }
        .shareIn(scope, SharingStarted.Eagerly, replay = 1)

    init {
        scope.launch(Dispatchers.IO) {
            loaded.await()
            combine(repo.observeProviderProfiles(), repo.hostUser(), sshBindings,
                catalog.skills, repo.observeMcpServers()) { _, _, _, _, _ -> Unit }
                .conflate().collect { refreshAll() }
        }
        scope.launch(Dispatchers.IO) {
            loaded.await()
            serviceSources.conflate().collect {
                refreshDevices { row -> row.services.values.any { grant -> grant.shared || grant.pending } }
            }
        }
        scope.launch(Dispatchers.IO) {
            loaded.await()
            // No reader or retained copy of the global index until at least one replica is authorized.
            saved.map { rows -> rows.values.any { it.paired && it.memory?.shared == true } }
                .distinctUntilChanged().collectLatest { active ->
                    if (!active) return@collectLatest
                    repo.sharedChanges.drop(1).conflate().collect {
                        supervisorScope {
                            for (row in saved.value.values.filter { it.paired && it.memory?.shared == true }) launch {
                                try { refresh(row.sshId) } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { /* refresh exposes connectivity and replica status */ }
                            }
                        }
                    }
                }
        }
    }

    private fun Pairing.view(previous: HostDevice? = null) = HostDevice(sshId, name, serverId, paired, grants, user,
        previous?.assistants ?: roster, previous?.online == true, previous?.unsupported.orEmpty(),
        previous?.memorySyncFailed == true, extensions, memory, previous?.outdated == true, services,
        previous?.serviceFailures.orEmpty().filterKeys { previous?.services?.get(it) == services[it] })

    private fun storePairings(rows: List<Pairing>) {
        try {
            val bytes = SecretCipher.encrypt(HostWire.json.encodeToString(rows)).encodeToByteArray()
            val stream = storage.startWrite()
            try {
                stream.write(bytes)
                stream.fd.sync()
                storage.finishWrite(stream)
            } catch (e: Throwable) { storage.failWrite(stream); throw e }
            // AtomicFile may log a failed rename without throwing. Do not publish an uncommitted token.
            check(storage.readFully().contentEquals(bytes))
        } catch (e: Exception) {
            storageFailed.value = true
            connections.invalidate { true }
            throw e
        }
    }

    private fun writePairing(row: Pairing) {
        check(!storageFailed.value)
        val next = saved.value + (row.sshId to row)
        storePairings(next.values.toList())
        saved.value = next
        live.update { it + (row.sshId to row.view(it[row.sshId])) }
    }

    private suspend fun persist(row: Pairing) = disk.withLock { writePairing(row) }

    private suspend fun <T> serial(id: String, action: suspend () -> T): T = withContext(Dispatchers.IO) {
        loaded.await()
        lanes.computeIfAbsent(id) { Mutex() }.withLock {
            check(!storageFailed.value)
            action()
        }
    }

    private suspend fun currentConfig(row: Pairing): SshEnvironmentConfig = try {
        repo.observeSshEnvironments().first().single { it.id == row.sshId }.also {
            check(it.dalappBinding() == row.endpoint)
            if (it.assistantHostKey != row.key) throw com.henry.dalapp.env.SshHostChanged()
        }
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) {
        connections.invalidate { it == row.binding() }
        throw e
    }

    private fun checkPairing(row: Pairing) {
        check(!storageFailed.value)
        val current = saved.value[row.sshId]
        check(current?.paired == true && current.binding() == row.binding())
    }

    private suspend fun exchange(row: Pairing, req: HostRequest, lane: DalappConnectionPool.Lane = DalappConnectionPool.Lane.RPC): HostReply {
        checkPairing(row)
        val config = currentConfig(row)
        val binding = row.binding()
        val wire = HostWire.json.encodeToJsonElement(req).jsonObject
        val readOnly = lane == DalappConnectionPool.Lane.CHAT || lane == DalappConnectionPool.Lane.DOWNLOAD
        suspend fun send(admit: suspend (suspend () -> Unit) -> Unit): HostReply = connections.use(binding, lane,
            open = { sibling ->
                checkPairing(row)
                sibling?.openSibling() ?: PairedTransport(DalappSshHost(config, row.key).openRpc())
            }) { transport, checkCurrent ->
            val startChecked: suspend (suspend () -> Unit) -> Unit = { start ->
                admit {
                    checkPairing(row)
                    checkCurrent()
                    start()
                }
            }
            val conn = transport.verified(row.serverId, startChecked)
            val raw = try {
                val timeout = if (readOnly && req.action != com.henry.dalapp.host.HOST_TRANSLATE_ACTION) 30_000L else 120_000L
                conn.rpc(wire, responseTimeoutMs = timeout, admit = startChecked)
            } catch (_: DalappRequestTooLarge) {
                // No command was dispatched. Resolve as a definite rejection, not an unknown write.
                return@use HostReply(ok = false, error = "INVALID")
            }
            if (readOnly) {
                // The long poll holds no repo lease. A device edit can proceed, and its old result cannot escape.
                repo.useHostConnection(currentConfig(row)) { checkPairing(row); checkCurrent() }
            }
            decodeDalappReply(raw).also { reply ->
                if (reply.ok) check(reply.serverId == row.serverId)
                else if (reply.error == "AUTH") throw HostFailure(reply.error)
            }
        }
        val reply = if (readOnly) send { start -> repo.useHostConnection(config) { start() } }
            else repo.useHostConnection(config) { send { it() } }
        return reply.checkedFor(req)
    }

    private fun markOffline(id: String) = live.update { map ->
        map[id]?.let { map + (id to it.copy(online = false)) } ?: map
    }

    private suspend fun <T> reportFailure(id: String, syncing: Boolean = false, action: suspend () -> T): T = try { action() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (e is HostFailure && e.code == "OUTDATED") {
                live.update { map -> map[id]?.let { map + (id to it.copy(online = false, outdated = true)) } ?: map }
            } else if (syncing || e !is HostFailure || e.code == "AUTH") markOffline(id)
            throw e
        }

    suspend fun verifyIdentity(config: SshEnvironmentConfig, fingerprint: String) = serial(config.id) {
        val pairing = saved.value[config.id]
        if (pairing != null && pairing.key != fingerprint) throw com.henry.dalapp.env.SshHostChanged()
        check(repo.saveSshEnvironment(config.copy(assistantHostKey = fingerprint), config))
    }

    suspend fun inspect(config: SshEnvironmentConfig, key: String) = repo.useHostConnection(config) {
        DalappSshHost(config, key).inspect()
    }

    suspend fun recoverDeployment(config: SshEnvironmentConfig, key: String) = serial(config.id) {
        connections.exclusive(config.id) {
            markOffline(config.id)
            repo.useHostConnection(config) { DalappSshHost(config, key).recoverDeployment() }
        }
    }

    private suspend fun deploy(client: DalappSshHost, upgrade: Boolean, expectedServer: String?,
        progress: (BackendInstallStep) -> Unit = {}) {
        val zip = File.createTempFile("dalapp-server-", ".zip", context.cacheDir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            context.assets.open("dalapp-server.zip").use { input ->
                java.security.DigestOutputStream(zip.outputStream(), digest).use { input.copyTo(it) }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            val validate: (JsonObject) -> Unit = { raw ->
                val ping = verifiedPing(raw)
                if (expectedServer != null && ping.serverId != expectedServer) throw IOException("Dalapp server changed")
            }
            if (upgrade) client.upgrade(zip, hash, validate) else client.install(zip, hash, progress, validate)
        } finally { zip.delete() }
    }

    suspend fun enroll(config: SshEnvironmentConfig, key: String, installed: Boolean,
        progress: (BackendInstallStep) -> Unit) = serial(config.id) {
        require(repo.getProviderProfiles().any { it.models.isNotEmpty() })
        connections.exclusive(config.id) {
            markOffline(config.id)
            repo.useHostConnection(config) {
                val client = DalappSshHost(config, key)
                val old = saved.value[config.id]
                if (!installed) deploy(client, false, old?.serverId, progress)
                progress(BackendInstallStep.VERIFY)
                val ping = verifiedPing(client.ping())
                val row = disk.withLock {
                    check(old == null || old.serverId == ping.serverId)
                    // A pending pairing still owns its server token if the ACK was lost. Reserve it before first contact.
                    saved.value.values.firstOrNull {
                        it.sshId != config.id && it.serverId == ping.serverId && (it.paired || old == null)
                    }?.let { throw HostAlreadyPaired(it.name) }
                    val next = old?.copy(endpoint = config.dalappBinding(), key = key, name = config.name)
                        ?: Pairing(config.id, config.dalappBinding(), key, ping.serverId, UUID.randomUUID().toString(), config.name)
                    if (old == null || next.binding() != old.binding()) writePairing(next.copy(paired = false))
                    next
                }
                progress(BackendInstallStep.PAIR)
                val request = HostRequest("pair", row.serverId, row.token)
                PairedTransport(client.openRpc()).use { transport ->
                    val connection = transport.verified(row.serverId) { start -> start() }
                    decodeDalappReply(connection.rpc(HostWire.json.encodeToJsonElement(request).jsonObject)).checkedFor(request)
                }
                // syncLocked shares all phone services except explicit removals.
                persist(row.copy(paired = true))
            }
        }
        progress(BackendInstallStep.SYNC)
        syncLocked(config.id)
    }

    suspend fun upgrade(id: String) = serial(id) {
        connections.exclusive(id) {
            markOffline(id)
            val row = saved.value.getValue(id)
            val config = currentConfig(row)
            repo.useHostConnection(config) { deploy(DalappSshHost(config, row.key), true, row.serverId) }
        }
        syncLocked(id)
    }

    suspend fun uninstall(id: String) = serial(id) {
        val row = saved.value.getValue(id)
        check((row.grants.values + row.extensions.values + row.services.values + listOfNotNull(row.user, row.memory)).none { it.shared || it.pending })
        connections.exclusive(id) {
            markOffline(id)
            val config = currentConfig(row)
            repo.useHostConnection(config) {
                DalappSshHost(config, row.key).uninstall()
                persist(row.copy(paired = false))
                live.update { it + (id to saved.value.getValue(id).view()) }
            }
        }
    }

    suspend fun share(id: String, service: String, allow: Boolean) = serial(id) {
        val row = saved.value.getValue(id)
        val digest = if (allow) providerDigest(repo.getProviderProfiles().single { it.id == service }) else null
        val grant = row.grants[service]?.change(digest) ?: ServiceGrant(1, digest)
        persist(row.copy(grants = row.grants + (service to grant)))
        syncLocked(id)
    }

    suspend fun shareExtension(
        id: String, key: String, allow: Boolean, expectedServerId: String? = null, expectedDigest: String? = null,
    ) = serial(id) {
        val row = saved.value.getValue(id)
        require(row.paired && (key in row.extensions || allow))
        check(expectedServerId == null || row.serverId == expectedServerId)
        val digest = if (allow) contentDigest(extensionValues().getValue(key)) else null
        check(expectedDigest == null || digest == expectedDigest)
        val grant = row.extensions[key]?.change(digest) ?: ServiceGrant(1, digest)
        persist(row.copy(extensions = row.extensions + (key to grant)))
        syncLocked(id)
    }

    suspend fun shareService(id: String, kind: HostServiceKind, allow: Boolean) = serial(id) {
        val row = saved.value.getValue(id)
        require(row.paired)
        val digest = if (allow) contentDigest(checkNotNull(serviceSources.first().payload(kind))) else null
        val grant = row.services[kind]?.change(digest) ?: ServiceGrant(1L, digest)
        persist(row.copy(services = row.services + (kind to grant)))
        syncLocked(id)
    }

    suspend fun shareMemory(id: String, allow: Boolean) = serial(id) {
        val row = saved.value.getValue(id)
        require(row.paired)
        val marker = if (allow) contentDigest("shared") else null
        persist(row.copy(memory = row.memory?.change(marker) ?: ServiceGrant(1L, marker)))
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

    /** Read a current roster, not a full sync (which can write grants, memory and services).
     * The persisted roster supplies names only if the connection could not be verified. */
    suspend fun delegationTargets(target: HostedId?, providerProfiles: List<ProviderProfile>): List<DelegationTarget<ConversationSummary>> = coroutineScope {
        loaded.await()
        check(!storageFailed.value)
        saved.value.values.filter { it.paired && (target == null || it.serverId == target.server) }.map { row ->
            async(Dispatchers.IO) { readDelegationTargets(row, target, providerProfiles) }
        }.awaitAll().flatten()
    }

    private suspend fun readDelegationTargets(
        row: Pairing, target: HostedId?, providerProfiles: List<ProviderProfile>,
    ): List<DelegationTarget<ConversationSummary>> {
        var failure = AssistantAvailability(AssistantWork.UNKNOWN, AssistantConnection.UNKNOWN, DelegationBlock.CONNECTION_UNCONFIRMED)
        val fresh = try {
            withTimeoutOrNull(8_000L) {
                exchange(row, HostRequest("list", row.serverId, row.token), DalappConnectionPool.Lane.DOWNLOAD).assistants
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            failure = when {
                e is HostFailure && e.code in setOf("OUTDATED", "UNSUPPORTED") -> failure.copy(reason = DelegationBlock.SERVER_INCOMPATIBLE)
                (e is HostFailure && e.code == "AUTH") || e is SshHostChanged ->
                    failure.copy(reason = DelegationBlock.PAIRING_REQUIRED)
                e is DalappHostOperationUnconfirmed -> failure
                e is IOException -> failure.copy(connection = AssistantConnection.OFFLINE, reason = DelegationBlock.SERVER_UNREACHABLE)
                else -> failure
            }
            null
        }
        val current = saved.value[row.sshId]?.takeIf { it.paired && it.binding() == row.binding() } ?: return emptyList()
        return current.view(devices.value[row.sshId]?.takeIf { it.serverId == row.serverId })
            .projectDelegationTargets(target, providerProfiles, fresh, failure)
    }

    /** The model grant must still be shared. The receiving server checks mode, model and activity on send. */
    suspend fun delegationGrantCurrent(target: ConversationSummary): Boolean {
        val key = HostedId.parse(target.id) ?: return false
        val grant = target.hostModelGrant ?: return false
        val providerProfiles = repo.getProviderProfiles()
        val row = saved.value[target.hostSshId ?: return false] ?: return false
        return !storageFailed.value && row.paired && row.serverId == key.server &&
            row.view().models(providerProfiles).any { it.id == target.presetId && it.grant == grant }
    }

    suspend fun dispatch(item: Delegation, target: ConversationSummary, issuer: String, instruction: String) {
        val key = requireNotNull(HostedId.parse(item.targetId))
        val row = devices.value.getValue(checkNotNull(target.hostSshId))
        require(row.serverId == key.server && target.id == item.targetId)
        try {
            val reply = request(row.sshId, HostRequest("send", key.server, assistantId = key.assistant,
                runId = item.id, delegationSource = item.phoneSource(issuer), delegationTitle = item.title,
                text = com.henry.dalapp.agent.delegationText(item.title, instruction), mode = target.approvalMode,
                modelId = requireNotNull(target.presetId),
                modelGrant = checkNotNull(target.hostModelGrant)))
            repo.delegations.reconcile(item, checkNotNull(reply.run))
        } catch (error: HostFailure) {
            if (error.code !in setOf("BUSY", "MODEL_UNAVAILABLE", "NOT_FOUND", "INVALID", "STALE")) throw error
            repo.delegations.finish(item.id, DelegationStatus.FAILED, "接手助手忙碌、配置已变化或不可用，未接手任务。")
        }
    }

    private suspend fun checkHandoffs(row: Pairing, roster: List<HostAssistant>) {
        for (item in repo.delegations.outstanding()) {
            val target = HostedId.parse(item.targetId) ?: continue
            if (target.server != row.serverId || item.id in dispatching) continue
            val active = roster.singleOrNull { it.id == target.assistant }?.active
            try {
                val run = active?.takeIf { it.id == item.id } ?: exchange(row, HostRequest("run", row.serverId,
                    row.token, assistantId = target.assistant, runId = item.id)).run ?: continue
                repo.delegations.reconcile(item, run)
            } catch (e: HostFailure) {
                if (e.code != "NOT_FOUND") throw e
                repo.delegations.finish(item.id, DelegationStatus.INTERRUPTED, "未查到原运行记录，请核实，不会自动重发。")
            }
        }
    }

    suspend fun refreshAll() = refreshDevices { true }

    private suspend fun refreshDevices(filter: (Pairing) -> Boolean) = supervisorScope {
        loaded.await()
        for (row in saved.value.values.filter { it.paired && filter(it) }) launch {
            try { refresh(row.sshId) } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* syncLocked publishes failures while holding the current device's write lane. */ }
        }
    }

    suspend fun refresh(id: String) = serial(id) { syncLocked(id) }

    private suspend fun syncLocked(id: String) = reportFailure(id, syncing = true) {
        var row = saved.value.getValue(id)
        check(row.paired)
        val base = HostRequest("list", row.serverId, row.token)
        val rejectedServices = mutableSetOf<HostServiceKind>()
        fun publishServiceFailure(kind: HostServiceKind, failure: HostServiceSyncFailure) = live.update { hosts ->
            val device = hosts[id] ?: return@update hosts
            hosts + (id to device.copy(serviceFailures = device.serviceFailures + (kind to failure)))
        }
        suspend fun syncServices(payloads: Map<HostServiceKind, String>, sharing: Boolean) {
            syncPendingHostServices(row.services, payloads, sharing, rejectedServices,
                exchange = { kind, payload, revision ->
                    exchange(row, base.copy(action = "service", itemId = kind.wireId, text = payload, revision = revision)).revision
                }, confirmed = { kind, grant ->
                    row = row.copy(services = row.services + (kind to grant))
                    persist(row)
                }, reject = ::publishServiceFailure)
        }
        // Explicit revocations need no local configuration; attempt them first.
        syncServices(emptyMap(), sharing = false)
        val services = if (row.services.values.any { it.shared }) {
            val plan = serviceSources.first().reconcile(row.services)
            if (plan.grants != row.services) { row = row.copy(services = plan.grants); persist(row) }
            plan.payloads
        } else emptyMap()
        syncServices(emptyMap(), sharing = false)

        val profiles = repo.getProviderProfiles().associateBy { it.id }
        val user = repo.hostUser().first().orEmpty()
        val values = if (row.extensions.values.any { it.shared }) extensionValues() else emptyMap()
        val desired = row.copy(grants = row.grants.syncProviders(profiles),
            extensions = row.extensions.mapValues { (key, grant) -> if (grant.shared) grant.change(values[key]?.let(::contentDigest)) else grant },
            user = row.user?.let { if (it.shared) it.change(contentDigest(user)) else it })
        if (desired != row) { persist(desired); row = desired }
        val unsupported = mutableSetOf<String>()
        var memoryFailed = false
        suspend fun reconcileMemory(grant: ServiceGrant) {
            val library = repo.sharedMemory
            try {
                synchronizeMemory(grant, library::sharedSnapshot, library::mergeShared) { req ->
                    exchange(row, req.copy(serverId = row.serverId, token = row.token))
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (e is HostFailure && e.code == "AUTH") throw e
                memoryFailed = true
                live.update { hosts -> hosts[id]?.let { hosts + (id to it.copy(memorySyncFailed = true)) } ?: hosts }
                return
            }
            if (grant.pending) {
                row = row.copy(memory = grant.confirmed(grant.revision))
                persist(row)
            }
        }
        row.memory?.takeIf { !it.shared && it.pending }?.let { reconcileMemory(it) }
        val list = exchange(row, base)
        checkHandoffs(row, list.assistants)
        for (sharing in listOf(false, true)) {
            for ((key, grant) in row.grants) {
                if (!grant.pending || grant.shared != sharing) continue
                val profile = if (sharing) profiles.getValue(key) else null
                if (profile != null && profile.provider.name !in list.protocols) { unsupported += key; continue }
                val reply = exchange(row, base.copy(action = "sync", itemId = key, revision = grant.revision, provider = profile))
                check(reply.revision == grant.revision)
                row = row.copy(grants = row.grants + (key to grant.confirmed(reply.revision)))
                persist(row)
            }
            row.user?.takeIf { it.pending && it.shared == sharing }?.let { grant ->
                val reply = exchange(row, base.copy(action = "user", text = if (sharing) user else "", revision = grant.revision))
                check(reply.revision == grant.revision)
                row = row.copy(user = grant.confirmed(reply.revision)); persist(row)
            }
            for ((key, grant) in row.extensions) {
                if (!grant.pending || grant.shared != sharing) continue
                val reply = try {
                    exchange(row, base.copy(action = key.substringBefore(':'), itemId = key.substringAfter(':'),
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
        syncServices(services, sharing = true)
        row.memory?.takeIf { it.shared }?.let { reconcileMemory(it) }
        repo.useHostConnection(currentConfig(row)) {
            checkPairing(row)
            val roster = list.assistants.map { HostAssistant(it.id, it.name, it.modelId, it.mode) }
            if (roster != row.roster) { row = row.copy(roster = roster); persist(row) }
            live.update { hosts ->
                hosts + (id to row.view(hosts[id]).copy(assistants = list.assistants, online = true,
                    outdated = false, unsupported = unsupported, memorySyncFailed = memoryFailed))
            }
        }
    }

    suspend fun evictHostedMedia(owner: com.henry.dalapp.host.HostedId) = mediaCache.evict(owner)

    suspend fun mediaFile(id: String, serverId: String, assistantId: String,
        attachment: com.henry.dalapp.agent.MessageAttachment,
    ): File = withContext(Dispatchers.IO) {
        loaded.await()
        val row = saved.value.getValue(id)
        check(row.serverId == serverId)
        checkPairing(row)
        val binding = row.binding()
        val route = listOf(id, serverId, assistantId, binding.endpoint, binding.key, binding.token).joinToString("\u0000")
        suspend fun verifyLease() = repo.useHostConnection(currentConfig(row)) { checkPairing(row) }
        verifyLease()
        mediaCache.file(com.henry.dalapp.host.HostedId(serverId, assistantId), route, attachment, ::verifyLease) { file ->
            checkPairing(row)
            val response = reportFailure(id) {
                exchange(row, HostRequest("download", serverId = serverId, assistantId = assistantId, token = row.token,
                    download = file), DalappConnectionPool.Lane.DOWNLOAD)
            }
            checkNotNull(response.file)
        }
    }

    suspend fun request(id: String, request: HostRequest): HostReply {
        val lane = assistantRequestLane(request.action)
        suspend fun send(): HostReply {
            val row = saved.value.getValue(id)
            require(row.paired && request.serverId == row.serverId)
            return exchange(row, request.copy(token = row.token), lane)
        }
        if (lane == DalappConnectionPool.Lane.RPC) return serial(id) { reportFailure(id) { send() } }
        // Approval keeps its write lease, but is ordered by the assistant rather than all device traffic.
        require(request.waitMillis in 0..HostWire.MAX_WAIT_MILLIS)
        return withContext(Dispatchers.IO) {
            loaded.await()
            check(!storageFailed.value)
            reportFailure(id) { send() }
        }
    }
}
