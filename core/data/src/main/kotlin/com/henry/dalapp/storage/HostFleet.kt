package com.henry.dalapp.storage

import android.content.Context
import android.util.AtomicFile
import com.henry.dalapp.agent.AssistantAvailability
import com.henry.dalapp.agent.AssistantConnection
import com.henry.dalapp.agent.AssistantWork
import com.henry.dalapp.agent.DelegationBlock
import com.henry.dalapp.agent.DelegationTarget
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.agent.SkillEditException
import com.henry.dalapp.agent.SkillSaveTool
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
    val compaction: ServiceGrant? = null,
    // LAN rows deliberately do not contain the invite code or QR payload. The token is
    // reserved before the first pair request so an unknown receipt can be recovered.
    val lanPort: Int? = null,
    /** LAN hosts only: reach the host through this paired VPS when the home network is out of reach. */
    val relay: PairingRelay? = null,
    // Pairings created before unified sync have never confirmed the broader scope.
    val unified: Boolean = false,
    val defaultModel: ServiceGrant? = null,
    val removal: HostRemoval? = null,
) {
    val isLan: Boolean get() = lanPort != null
    val lanAddress: String? get() = endpoint.takeIf { isLan }

    val pendingConfig: Boolean get() = defaultModel?.pending == true || compaction?.pending == true ||
        grants.values.any { it.pending } || user?.pending == true ||
        extensions.values.any { it.pending } || services.values.any { it.pending }

    override fun toString() = "Pairing($sshId)"
}

internal fun selectLanPairing(rows: Collection<Pairing>, invite: LanInvite, name: String, newId: String): Pairing {
    val matches = rows.filter { it.serverId == invite.serverId }
    check(matches.size <= 1)
    val existing = matches.singleOrNull()
    if (existing != null && (existing.paired || !existing.isLan)) throw HostAlreadyPaired(existing.name)
    if (existing != null && (existing.lanAddress != invite.address || existing.lanPort != invite.port ||
            existing.key != invite.fingerprint)) throw LanIdentityChanged()
    return existing ?: Pairing(
        sshId = newId,
        endpoint = invite.address,
        key = invite.fingerprint,
        serverId = invite.serverId,
        token = UUID.randomUUID().toString(),
        name = name,
        lanPort = invite.port,
        unified = true,
    )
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
    val connectionChecked: Boolean = online,
    val rosterConfirmed: Boolean = online,
    val compaction: ServiceGrant? = null,
    val lanAddress: String? = null,
    val familyEndpoint: FamilyEndpoint? = null,
    /** Last reported by the host's roster. Only in memory; the host checks every call itself. */
    val projects: List<HostProject> = emptyList(),
    /** The paired VPS this LAN host can be reached through, if the owner set one up. */
    val relayVpsId: String? = null,
    /** In memory: the latest connection went through the VPS relay. */
    val relayed: Boolean = false,
    val unified: Boolean = false,
    val removal: HostRemoval? = null,
    val pendingConfig: Boolean = false,
    val syncFailed: Boolean = false,
) {
    val isLan: Boolean get() = lanAddress != null

    fun compactionPolicy(settings: AppSettings, profiles: List<ProviderProfile>) =
        settings.compactionPolicy.forDevice(profiles, grants)

    /** A checked connection alone does not confirm the assistant list for this pairing. */
    val hasCurrentRoster get() = paired && online && connectionChecked && rosterConfirmed && !outdated
    fun confirmsAssistant(id: String) = hasCurrentRoster && assistants.any { it.id == id }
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

/** An absent or unverified device is never evidence that its assistants were removed. */
fun HostDevice.confirmedOwnerIds(): Set<String>? = when {
    !paired && assistants.isEmpty() -> emptySet()
    !hasCurrentRoster -> null
    else -> assistants.mapTo(hashSetOf()) { it.id }
}

fun Collection<HostDevice>.confirmsRemoval(owner: HostedId): Boolean {
    val matches = filter { it.serverId == owner.server }
    return matches.isNotEmpty() && matches.all { it.confirmedOwnerIds()?.contains(owner.assistant) == false }
}

internal suspend fun listAfterRevocations(
    revokeServices: suspend () -> Unit, revokeMemory: suspend () -> Unit, readList: suspend () -> HostReply,
): HostReply {
    revokeServices()
    revokeMemory()
    return readList()
}

class HostFailure(val code: String) : Exception(code)
class HostAlreadyPaired(val deviceName: String) : Exception()

// Keep the persisted endpoint digest format; presentation and assistant consent are not this pairing.
internal fun SshEnvironmentConfig.dalappBinding() = contentDigest(HostWire.json.encodeToString(
    copy(name = "", remoteRootDir = "", updatedAt = 0L, assistantHostKey = null, assistantIds = emptySet()),
))

internal fun Pairing.vpsClientEndpoint(config: SshEnvironmentConfig): FamilyEndpoint? {
    if (!paired || removal != null || isLan || sshId != config.id || key != config.assistantHostKey || endpoint != config.dalappBinding()) return null
    return try { FamilyEndpoint(config.host.trim(), config.port, serverId, key, config.username.trim()) }
    catch (_: IllegalArgumentException) { null }
}

/** Build only the three VPS mutations that need a current, verified login list. */
internal fun vpsClientMutation(
    endpoint: FamilyEndpoint, directory: ClientDirectoryView, action: String, grant: ClientGrant?, application: String,
): HostRequest {
    val binding = requireNotNull(endpoint.vpsBinding)
    if (directory.vpsAccess != VpsAccess.READY) throw HostFailure("VPS_NOT_READY")
    return when (action) {
        ClientActions.VPS_INVITE -> HostRequest(action, endpoint.serverId, itemId = binding)
        ClientActions.VPS_APPLY -> {
            val offer = directory.invitation
            if (directory.secondsRemaining <= 0 || directory.vpsBinding != binding || offer == null) throw HostFailure("STALE")
            val parsed = try { VpsApplication.parse(application) }
            catch (_: IllegalArgumentException) { throw HostFailure("VPS_APPLICATION_INVALID") }
            if (!parsed.matches(endpoint, offer)) throw HostFailure("VPS_APPLICATION_MISMATCH")
            HostRequest(action, endpoint.serverId, text = application)
        }
        ClientActions.CONFIRM -> {
            requireNotNull(grant)
            if (directory.secondsRemaining <= 0 || directory.vpsBinding != binding ||
                directory.applicant != ClientApplicant(grant.id, grant.name, grant.fingerprint)) throw HostFailure("STALE")
            require(grant.assistants.isNotEmpty() && grant.assistants.values.all { it.validFor(viaSsh = true) })
            HostRequest(action, endpoint.serverId, itemId = binding, clientGrant = grant)
        }
        else -> error("Not a VPS access mutation")
    }
}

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
private class PairedTransport(private val connection: DalappRpcConnection) : java.io.Closeable {
    private val start = Mutex()
    var verified = false
        private set

    suspend fun verified(serverId: String, admit: suspend (suspend () -> Unit) -> Unit): DalappRpcConnection {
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

private fun Pairing.lanHost() = DalappLanHost(checkNotNull(lanAddress), checkNotNull(lanPort), key)

internal fun pairingFileAbsent(file: File): Boolean {
    fun absent(path: File): Boolean = try {
        Files.readAttributes(path.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        false
    } catch (_: NoSuchFileException) { true }
    // A directory/access failure, unfinished first write, or unreadable legacy backup is not an empty store.
    check(Files.readAttributes(checkNotNull(file.parentFile).toPath(), BasicFileAttributes::class.java).isDirectory)
    return absent(file) && absent(File("${file.path}.bak")) && absent(File("${file.path}.new"))
}

class HostFleet(
    private val context: Context, private val repo: DalappRepository, private val scope: CoroutineScope,
    private val catalog: com.henry.dalapp.session.SkillCatalog,
    speech: Flow<TtsConfig?>,
) {
    val skillCatalog get() = catalog.skills
    private val serviceSources = combine(repo.preferences.settings, speech, ::HostServiceInputs).distinctUntilChanged()
    val unreadableServices = serviceSources.map { it.unreadable }.stateIn(scope, SharingStarted.Eagerly, emptySet())
    private val configuration = combine(
        repo.observeProviderProfiles(), repo.observeMyProfile(),
        combine(skillCatalog, repo.observeMcpServers(), ::activeExtensions).distinctUntilChanged(),
        serviceSources,
    ) { providers, user, extensions, inputs ->
        HostConfiguration(providers.associateBy { it.id }, user, extensions, inputs)
    }

    private val pairingFile = File(context.noBackupFilesDir, "dalapp-pairings.json")
    private val mediaCache = HostedMediaCache(File(context.cacheDir, "hosted-media"))
    private val storage = AtomicFile(pairingFile)
    private val disk = Mutex()
    private val connections = DalappConnectionPool<PairedTransport>(scope)
    private val tunnels = RelayTunnels(scope)
    /** LAN hosts last reached through the relay. Cleared once the home network answers again. */
    private val awayFromHome = ConcurrentHashMap.newKeySet<String>()
    private val lanes = ConcurrentHashMap<String, Mutex>()
    private val saved = MutableStateFlow<Map<String, Pairing>>(emptyMap())
    private val live = MutableStateFlow<Map<String, HostDevice>>(emptyMap())
    val devices = live.asStateFlow()
    val profiles = repo.observeProviderProfiles().stateIn(scope, SharingStarted.Eagerly, emptyList())
    private val sshConfigs = repo.observeSshEnvironments().retryWhen { error, _ ->
        if (error !is Exception || error is CancellationException) throw error
        connections.invalidate { true }
        live.update { map -> map.mapValues { (_, device) -> device.copy(online = false, rosterConfirmed = false) } }
        emit(emptyList())
        delay(5_000)
        true
    }.shareIn(scope, SharingStarted.Eagerly, replay = 1)
    val servers = sshConfigs.stateIn(scope, SharingStarted.Eagerly, emptyList())
    val vpsClientEndpoints = combine(saved, servers) { rows, configs ->
        configs.mapNotNull { config -> rows[config.id]?.vpsClientEndpoint(config)?.let { config.id to it } }.toMap()
    }.stateIn(scope, SharingStarted.WhileSubscribed(), emptyMap())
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
        .onEach { bindings ->
            connections.invalidate { saved.value[it.sshId]?.isLan != true && bindings[it.sshId] != it.endpoint }
            tunnels.close() // A changed VPS login must not keep carrying relayed connections.
        }
        .shareIn(scope, SharingStarted.Eagerly, replay = 1)

    private val visible = MutableStateFlow(false)
    val foreground = visible.asStateFlow()
    private val discovery = ConcurrentHashMap<String, HostDiscovery>()

    init {
        scope.launch(Dispatchers.IO) {
            loaded.await()
            var priorBindings: Map<String, String>? = null
            var unreadable = emptySet<HostServiceKind>()
            combine(configuration, sshBindings) { config, bindings ->
                val restored = unreadable - config.settings.unreadable
                unreadable = config.settings.unreadable
                // Compare to the durable journal, not the last emission. Conflation cannot lose a removal.
                val changed = saved.value.values.filter { row ->
                    row.paired && ((priorBindings == null && (row.pendingConfig || row.memory?.pending == true)) ||
                        priorBindings?.let { it[row.sshId] != bindings[row.sshId] } == true ||
                        row.removal == null && (restored.any { row.services[it]?.pending == true } || config.plan(row).row != row))
                }.mapTo(mutableSetOf()) { it.sshId }
                priorBindings = bindings
                changed
            }.collect { changed -> refreshDevices { it.sshId in changed } }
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
                                try {
                                    serial(row.sshId) {
                                        val current = saved.value[row.sshId] ?: return@serial
                                        if (current.paired && current.memory?.shared == true) reconcileMemory(current)
                                    }
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { /* Connectivity, memory and storage failures are published separately. */ }
                            }
                        }
                    }
                }
        }
    }

    private fun Pairing.view(previous: HostDevice? = null) = HostDevice(sshId, name, serverId, paired, grants, user,
        previous?.assistants ?: roster, previous?.online == true, previous?.unsupported.orEmpty(),
        previous?.memorySyncFailed == true, extensions, memory, previous?.outdated == true, services,
        previous?.serviceFailures.orEmpty().filterKeys { previous?.services?.get(it) == services[it] },
        connectionChecked = previous?.connectionChecked == true, rosterConfirmed = previous?.rosterConfirmed == true,
        compaction = compaction, lanAddress = lanAddress,
        familyEndpoint = if (paired && removal == null && isLan) FamilyEndpoint(checkNotNull(lanAddress), checkNotNull(lanPort), serverId, key) else null,
        projects = previous?.takeIf { it.serverId == serverId && paired }?.projects.orEmpty(),
        relayVpsId = relay?.vpsId, relayed = relay != null && previous?.relayed == true,
        unified = unified, removal = removal, pendingConfig = pendingConfig || memory?.pending == true,
        syncFailed = previous?.syncFailed == true)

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

    private fun writePairing(value: Pairing) {
        check(!storageFailed.value)
        val row = if (value.paired) value else value.withoutRosterRecords()
        val next = saved.value + (row.sshId to row)
        storePairings(next.values.toList())
        if (!row.paired) discovery.remove(row.sshId)
        saved.value = next
        live.update { it + (row.sshId to row.view(it[row.sshId]?.takeIf { row.paired })) }
    }

    private fun Pairing.withoutRosterRecords() = copy(roster = roster.map { it.copy(preview = null, latestTask = null) })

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
        if (saved.value[row.sshId]?.binding() == row.binding()) markOffline(row.sshId)
        throw e
    }

    private fun isCurrentRoute(row: Pairing): Boolean {
        val current = saved.value[row.sshId] ?: return false
        return current.paired && current.binding() == row.binding() && current.relay == row.relay && current.removal == row.removal
    }

    private fun checkPairing(row: Pairing) {
        check(!storageFailed.value && isCurrentRoute(row))
    }

    /** Started once by the process-wide owner of the actual phone chat lanes. */
    fun connectOwnerChats(turns: PhoneTurns, generation: com.henry.dalapp.session.GenerationState) {
        scope.launch(Dispatchers.IO) {
            loaded.await()
            val phone by lazy { PhoneRegistry.open(context.noBackupFilesDir).home }
            OwnerBridge(repo, turns, generation, saved, disk, { phone }, { !storageFailed.value }, ::ownerExchange).observe()
        }
    }

    private suspend fun ownerExchange(source: OwnerPeer, target: OwnerPeer, operation: HostRequest): HostReply {
        fun current() {
            check(saved.value[source.id]?.ownerPeer() == source && saved.value[target.id]?.ownerPeer() == target)
        }
        current()
        val row = saved.value.getValue(target.id)
        val lane = when {
            source == target -> when (operation.action) {
                OwnerActions.POLL -> DalappConnectionPool.Lane.OWNER_POLL
                OwnerActions.RESULT -> DalappConnectionPool.Lane.OWNER_RESULT
                else -> throw HostFailure("FORBIDDEN")
            }
            !operation.ownerChatAllowed() -> throw HostFailure("FORBIDDEN")
            operation.action == "list" -> DalappConnectionPool.Lane.DOWNLOAD
            else -> assistantRequestLane(operation.action)
        }
        val request = operation.copy(action = if (operation.action == "list") OwnerActions.ROSTER else operation.action,
            serverId = row.serverId, token = row.token)
        val result = exchange(row, request, lane, ::current)
        current()
        return result
    }

    private suspend fun exchange(row: Pairing, req: HostRequest, lane: DalappConnectionPool.Lane = DalappConnectionPool.Lane.RPC,
                                 checkRoute: () -> Unit = {}): HostReply {
        checkPairing(row)
        val config = if (row.isLan) null else currentConfig(row)
        val binding = row.binding()
        val wire = HostWire.json.encodeToJsonElement(req).jsonObject
        val readOnly = lane == DalappConnectionPool.Lane.CHAT || lane == DalappConnectionPool.Lane.DOWNLOAD ||
            lane == DalappConnectionPool.Lane.DISCOVERY || lane == DalappConnectionPool.Lane.OWNER_POLL
        var reused = false
        suspend fun send(admit: suspend (suspend () -> Unit) -> Unit): HostReply = connections.use(binding, lane,
            open = { sibling ->
                checkPairing(row)
                sibling?.openSibling() ?: PairedTransport(
                    if (row.isLan) lanRoute(row)
                    else DalappSshHost(checkNotNull(config), row.key).openRpc())
            }) { transport, checkCurrent ->
            val startChecked: suspend (suspend () -> Unit) -> Unit = { start ->
                admit {
                    checkPairing(row)
                    checkRoute()
                    checkCurrent()
                    start()
                }
            }
            reused = transport.verified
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
                if (row.isLan) { checkPairing(row); checkCurrent() }
                else repo.useHostConnection(currentConfig(row)) { checkPairing(row); checkCurrent() }
            }
            decodeDalappReply(raw).also { reply ->
                if (reply.ok) check(reply.serverId == row.serverId)
                else if (reply.error == "AUTH") throw HostFailure(reply.error)
            }
        }
        suspend fun attempt() = if (readOnly) {
            if (config == null) send { start -> start() }
            else send { start -> repo.useHostConnection(config) { start() } }
        } else {
            if (config == null) send { it() }
            else repo.useHostConnection(config) { send { it() } }
        }
        val reply = try {
            try { attempt() } catch (e: IOException) {
                if (!reused || e is SshHostChanged || e is LanIdentityChanged || !canReopenHostChannel(req.action)) throw e
                currentCoroutineContext().ensureActive()
                checkPairing(row)
                attempt()
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (isCurrentRoute(row)) {
                if (e is HostFailure && e.code == "OUTDATED") {
                    live.update { map -> map[row.sshId]?.let { map + (row.sshId to it.copy(online = false, outdated = true, rosterConfirmed = false)) } ?: map }
                } else if (e is HostFailure && e.code == "AUTH") forgetUnverifiedRosterRecords(row)
                else if (e !is HostFailure) markOffline(row.sshId)
            }
            throw e
        }
        // Only authenticated replies on the current binding provide evidence of reachability.
        if (reply.ok && isCurrentRoute(row)) live.update { map ->
            val device = map[row.sshId]
            if (device == null || device.online || !device.paired || device.serverId != row.serverId) map
            else map + (row.sshId to device.copy(online = true, connectionChecked = true, outdated = false))
        }
        return reply.checkedFor(req)
    }

    /** An explicit auth denial is not ordinary offline access to an otherwise valid pairing. */
    private suspend fun forgetUnverifiedRosterRecords(source: Pairing) = disk.withLock {
        val current = saved.value[source.sshId] ?: return@withLock
        if (!isCurrentRoute(source)) return@withLock
        val cleared = current.withoutRosterRecords()
        discovery.remove(source.sshId)
        live.update { map ->
            val device = map[source.sshId] ?: return@update map
            map + (source.sshId to device.copy(assistants = cleared.roster,
                online = false, connectionChecked = true, rosterConfirmed = false))
        }
        if (cleared != current) writePairing(cleared)
    }

    private fun markOffline(id: String) = live.update { map ->
        map[id]?.let { map + (id to it.copy(online = false, connectionChecked = true, rosterConfirmed = false)) } ?: map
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
                // This action explicitly reviews the scope, including when reinstalling a removed service.
                // Repairing the connection during cleanup must not undo the withdrawal.
                persist(row.copy(paired = true, unified = row.removal == null))
            }
        }
        progress(BackendInstallStep.SYNC)
        syncLocked(config.id)
    }

    /** Verify the pin and host ID before reserving a slot. Persist the token before the first
     * code-bearing frame; the same authenticated lane carries both the ping and that frame. */
    suspend fun enrollLan(invite: LanInvite, name: String): String {
        loaded.await()
        require(name.isNotBlank())
        val id = saved.value.values.singleOrNull { it.isLan && it.serverId == invite.serverId }?.sshId
            ?: UUID.randomUUID().toString()
        serial(id) {
            val selected = selectLanPairing(saved.value.values, invite, name, id)
            if (selected.sshId != id) throw HostAlreadyPaired(selected.name)
            val next = selected.copy(unified = true)
            pairLan(next, invite.pair(next.token)) {
                disk.withLock {
                    val current = saved.value[id]
                    if (current == null) {
                        saved.value.values.firstOrNull { it.serverId == invite.serverId }?.let { throw HostAlreadyPaired(it.name) }
                        writePairing(next)
                    } else {
                        check(current == selected)
                        if (current != next) writePairing(next)
                    }
                }
            }
            syncLocked(id)
        }
        return id
    }

    /** A lost receipt is reconciled only with the existing credential, never a replacement code. */
    suspend fun resumeLan(id: String) = serial(id) {
        val row = saved.value.getValue(id)
        require(row.isLan)
        if (!row.paired) pairLan(row, HostRequest("pair", row.serverId, row.token))
        syncLocked(id)
    }

    private suspend fun pairLan(row: Pairing, request: HostRequest, reserve: suspend () -> Unit = {}) {
        check(row.isLan && !row.paired)
        PairedTransport(row.lanHost().openRpc()).use { transport ->
            val connection = transport.verified(row.serverId) { start -> start() }
            reserve()
            decodeDalappReply(connection.rpc(HostWire.json.encodeToJsonElement(request).jsonObject)).checkedFor(request)
        }
        persist(row.copy(paired = true))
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

    suspend fun confirmUnified(sshId: String, serverId: String) = serial(sshId) {
        val row = saved.value.getValue(sshId)
        check(row.paired && row.serverId == serverId && row.removal == null)
        if (!row.unified) persist(row.copy(unified = true))
        syncLocked(sshId)
    }

    /** Reserve every tombstone before sending the first one. Discovery may finish cleanup, never the destructive action. */
    private suspend fun clearForRemoval(row: Pairing): Pairing {
        val plan = row.withdraw()
        discovery.remove(row.sshId)
        if (row != plan.row) {
            persist(plan.row)
            // Retire old subscriptions and cached relay siblings before opening the cleanup route.
            connections.invalidate { it == row.binding() }
        }
        revokePending(plan, mutableSetOf())
        revokeMemory(row.sshId)
        return saved.value.getValue(row.sshId).also { if (!it.cleared) throw HostFailure("CLEANUP_PENDING") }
    }

    suspend fun uninstall(device: HostDevice) = serial(device.sshId) {
        val id = device.sshId
        check(!device.isLan)
        // A computer relaying through this server would keep its key line here with no way left to remove it.
        check(saved.value.values.none { it.relay?.vpsId == id })
        val row = clearForRemoval(pairedRow(device))
        connections.exclusive(id) {
            markOffline(id)
            val config = currentConfig(row)
            repo.useHostConnection(config) {
                DalappSshHost(config, row.key).uninstall()
                // Reinstall resumes the original token and sequence numbers, but requires a new confirmation.
                persist(row.copy(paired = false, roster = emptyList(), removal = null))
            }
        }
    }

    suspend fun unpair(device: HostDevice) = serial(device.sshId) {
        check(device.isLan)
        val current = pairedRow(device)
        // Unpair shuts down the relay. Never entrust its final receipt to that route.
        if (current.relay != null) requireDirect(current)
        if (current.removal == HostRemoval.UNPAIR_REQUESTED) {
            // An interrupted unpair must first prove the old credential still works. Never retry a pair request.
            exchange(current, HostRequest("list", current.serverId, current.token))
        }
        val row = clearForRemoval(current).copy(removal = HostRemoval.UNPAIR_REQUESTED)
        persist(row)
        try {
            exchange(row, HostRequest(HOST_UNPAIR, row.serverId, row.token))
        } catch (e: HostFailure) {
            if (e.code == "BUSY" || e.code == "STALE") persist(row.copy(removal = HostRemoval.CLEARING))
            throw e
        }
        withContext(NonCancellable) { removeLanRecord(row) }
    }

    /** Only the owner's explicit check of the PC's pairing page can resolve a lost final receipt. */
    suspend fun confirmUnpairedOnComputer(device: HostDevice) = serial(device.sshId) {
        val row = pairedRow(device)
        check(row.isLan && row.removal == HostRemoval.UNPAIR_REQUESTED && row.cleared)
        removeLanRecord(row)
    }

    private suspend fun removeLanRecord(row: Pairing) {
        val id = row.sshId
        disk.withLock {
            checkPairing(row)
            val next = saved.value - id
            storePairings(next.values.toList())
            saved.value = next
            live.update { it - id }
            discovery.remove(id)
            connections.invalidate { it == row.binding() }
            awayFromHome.remove(id)
            relocations.remove(id)
        }
        row.relay?.let {
            tunnels.close(it.vpsId)
            revokeRelayKey(it.vpsId, row.serverId)
        }
    }

    /** Unified devices follow the current catalogue, but a legacy grant must not transfer to a new source. */
    fun checkNewSkillId(id: String) {
        if (!initialized.value || storageFailed.value) throw SkillEditException(context.getString(R.string.skill_pairing_unavailable))
        if (saved.value.values.any { it.blocksSkillReplacement(id) }) {
            throw SkillEditException(context.getString(R.string.skill_legacy_pairing, id))
        }
    }

    suspend fun saveSkill(original: SkillDocument?, skill: SkillDocument): SkillDocument {
        if (original?.id == skill.id) return catalog.save(original, skill)
        loaded.await()
        return disk.withLock {
            checkNewSkillId(skill.id)
            catalog.save(original, skill)
        }
    }

    val skillSaveTool = SkillSaveTool(catalog.read, ::saveSkill)

    /** An open sheet belongs to the reviewed home, not just to a reusable SSH configuration id. */
    suspend fun manageClient(device: HostDevice, action: String, itemId: String = "",
        clientGrant: ClientGrant? = null, vpsEndpoint: FamilyEndpoint? = null, application: String = "",
    ): ClientDirectoryView = serial(device.sshId) {
        require(action in ClientActions.management || !device.isLan && action in ClientActions.vpsManagement)
        val row = managedRow(device)
        if (action == ClientActions.INVITE) check(row.isLan && device.familyEndpoint == row.view().familyEndpoint)
        if (clientGrant != null) check(clientGrant.assistants.keys.all(device::confirmsAssistant))
        suspend fun send(request: HostRequest) = exchange(row, request).clientDirectory ?: throw HostFailure("INVALID")
        if (!row.isLan && (action in ClientActions.vpsManagement || action == ClientActions.CONFIRM)) {
            val endpoint = checkNotNull(row.vpsClientEndpoint(currentConfig(row)))
            check(endpoint == vpsEndpoint)
            val current = send(HostRequest(ClientActions.DIRECTORY, row.serverId, row.token))
            send(vpsClientMutation(endpoint, current, action, clientGrant, application).copy(token = row.token))
        } else send(HostRequest(action, row.serverId, row.token, itemId = itemId, clientGrant = clientGrant))
    }

    private fun pairedRow(device: HostDevice): Pairing = saved.value.getValue(device.sshId).also {
        check(device.paired && it.paired && device.serverId == it.serverId && device.isLan == it.isLan)
    }

    private fun managedRow(device: HostDevice): Pairing = pairedRow(device).also {
        if (it.removal != null) throw HostFailure("STALE")
    }

    /** Delegation links [device] holds toward other homes. */
    suspend fun familyLinks(device: HostDevice): List<FamilyLink> = serial(device.sshId) {
        val row = managedRow(device)
        exchange(row, HostRequest(FamilyLinkActions.LIST, row.serverId, row.token)).requireOk().familyLinks ?: throw HostFailure("INVALID")
    }

    /**
     * How [issuer] reaches [target], from what this phone has paired; null when it knows no route.
     * A VPS target is reached through its restricted client login; a Windows target directly on the
     * home network, or through its relay when the issuer is the VPS that carries that relay.
     */
    suspend fun familyLinkRoute(issuer: HostDevice, target: HostDevice): FamilyLinkRoute? {
        if (issuer.sshId == target.sshId) return null
        val from = managedRow(issuer)
        val to = managedRow(target)
        return try {
            when {
                !to.isLan -> to.vpsClientEndpoint(currentConfig(to))?.let {
                    FamilyLinkRoute(to.serverId, it.address, it.port, it.fingerprint, it.sshUser)
                }
                !from.isLan -> to.relay?.takeIf { it.vpsId == from.sshId }?.let {
                    FamilyLinkRoute(to.serverId, "127.0.0.1", it.listenPort, to.key)
                }
                else -> FamilyLinkRoute(to.serverId, checkNotNull(to.lanAddress), checkNotNull(to.lanPort), to.key)
            }
        } catch (_: IllegalArgumentException) { null }
    }

    /**
     * Sets a link up end to end over this phone's own pairings: the issuer makes the keys, the target
     * grants exactly those keys to [assistants] for delegation only, then the issuer saves the route.
     * If saving fails after the grant, the grant is revoked again before the failure is reported.
     * The target lists the grant under [issuerName]; the issuer's assistants see [targetName].
     */
    suspend fun createFamilyLink(issuer: HostDevice, target: HostDevice, issuerName: String, targetName: String,
        assistants: Set<String>): List<FamilyLink> {
        require(assistants.isNotEmpty() && validClientName(issuerName) && validClientName(targetName))
        check(assistants.all(target::confirmsAssistant))
        val route = familyLinkRoute(issuer, target) ?: throw HostFailure("NO_ROUTE")
        val offer = serial(issuer.sshId) {
            val row = managedRow(issuer)
            exchange(row, HostRequest(FamilyLinkActions.PREPARE, row.serverId, row.token)).requireOk().familyLinkOffer
                ?: throw HostFailure("INVALID")
        }
        val grant = ClientGrant(offer.id, issuerName, offer.fingerprint(route), assistants.associateWith { ClientRights() }, delegation = true)
        serial(target.sshId) {
            val row = managedRow(target)
            exchange(row, HostRequest(FamilyLinkActions.GRANT, row.serverId, row.token, text = offer.publicKey,
                clientGrant = grant, clientLogin = offer.login(route))).requireOk()
        }
        return try {
            serial(issuer.sshId) {
                val row = managedRow(issuer)
                exchange(row, HostRequest(FamilyLinkActions.INSTALL, row.serverId, row.token,
                    familyLink = FamilyLink(offer.id, targetName, route, grant.fingerprint))).requireOk().familyLinks
                    ?: throw HostFailure("INVALID")
            }
        } catch (failure: Exception) {
            try { revokeFamilyGrant(target, offer.id) } catch (e: Exception) { failure.addSuppressed(e) }
            throw failure
        }
    }

    /**
     * The target's revocation is what stops the link, so it goes first. With [revokeTarget] false
     * (the target cannot be reached) only the issuer forgets the link; the grant stays listed on
     * the target, where the owner can remove it from its login list.
     */
    suspend fun removeFamilyLink(issuer: HostDevice, link: FamilyLink, revokeTarget: Boolean): List<FamilyLink> {
        managedRow(issuer)
        if (revokeTarget) {
            val target = live.value.values.singleOrNull { it.paired && it.serverId == link.route.serverId }
                ?: throw HostFailure("NOT_PAIRED")
            revokeFamilyGrant(target, link.id)
        }
        return serial(issuer.sshId) {
            val row = managedRow(issuer)
            exchange(row, HostRequest(FamilyLinkActions.REMOVE, row.serverId, row.token, itemId = link.id)).requireOk().familyLinks
                ?: throw HostFailure("INVALID")
        }
    }

    private suspend fun revokeFamilyGrant(target: HostDevice, id: String) = serial(target.sshId) {
        val row = managedRow(target)
        val reply = exchange(row, HostRequest(ClientActions.REVOKE, row.serverId, row.token, itemId = id))
        if (!reply.ok && reply.error != "NOT_FOUND") throw HostFailure(reply.error)
    }

    /** Project workspaces registered on a paired home. [project] is null only for listing. */
    suspend fun manageProjects(device: HostDevice, action: String, project: HostProject? = null): List<HostProject> = serial(device.sshId) {
        require(action in HostProjectActions.all && (action == HostProjectActions.LIST) == (project == null))
        val row = managedRow(device)
        if (project != null && action == HostProjectActions.SAVE) {
            check(project.assistants.all(device::confirmsAssistant))
            check(project.phoneAssistants.all(repo.phoneResidents()::containsKey))
        }
        val projects = exchange(row, HostRequest(action, row.serverId, row.token, project = project)).projects ?: throw HostFailure("INVALID")
        live.update { hosts -> hosts[row.sshId]?.let { hosts + (row.sshId to it.copy(projects = projects)) } ?: hosts }
        projects
    }

    private val relocations = ConcurrentHashMap<String, Long>()

    /**
     * Home-network upkeep for a paired LAN host that is offline or only reached through the relay.
     * First the saved address: if it answers with the pinned certificate, new connections go direct
     * again. Otherwise the host may have a new address; only the address changes, the new one must
     * present the pinned certificate, and the next check still verifies the device. Operations
     * already sent are reconciled as before, never replayed.
     */
    private suspend fun relocateLan(id: String) {
        val row = saved.value[id]?.takeIf { it.paired && it.isLan } ?: return
        val device = live.value[id] ?: return
        val relayed = device.online && device.relayed
        if (!relayed && (device.online || !device.connectionChecked)) return
        val now = System.nanoTime()
        if (relocations[id]?.let { now - it < 30_000_000_000L } == true) return
        relocations[id] = now
        val port = checkNotNull(row.lanPort)
        val current = checkNotNull(row.lanAddress)
        if (relayed && DalappLanHost(current, port, row.key).presentsPin()) {
            awayFromHome.remove(id)
            return
        }
        val address = confirmLanAddress(findLanDevice(row.serverId, port), current, port, row.key) ?: return
        serial(id) {
            if (saved.value[id] !== row) return@serial
            persist(row.copy(endpoint = address))
            connections.invalidate { it == row.binding() }
            awayFromHome.remove(id)
            relocations.remove(id)
        }
    }

    private fun lanRoute(row: Pairing): DalappRpcConnection = RoutedLanConnection(
        direct = row.lanHost()::openRpc,
        relay = row.relay?.takeIf { row.removal == null }?.let { relay -> suspend { relayConnection(row, relay) } },
        preferRelay = { row.sshId in awayFromHome },
        chosen = { relayed ->
            if (relayed) awayFromHome.add(row.sshId) else awayFromHome.remove(row.sshId)
            live.update { hosts -> hosts[row.sshId]?.let { hosts + (row.sshId to it.copy(relayed = relayed)) } ?: hosts }
        })

    /** Only through a VPS that is still paired with the same login and host key. */
    private suspend fun relayConnection(row: Pairing, relay: PairingRelay): DalappRpcConnection {
        val vps = saved.value[relay.vpsId]?.takeIf { it.paired && !it.isLan } ?: throw IOException("Relay VPS is not paired")
        val config = servers.value.singleOrNull { it.id == vps.sshId }
            ?.takeIf { it.dalappBinding() == vps.endpoint && it.assistantHostKey == vps.key }
            ?: throw IOException("Relay VPS login changed")
        return tunnels.connect(config, relay.listenPort, row.key)
    }

    /**
     * The owner manages both devices, so this phone sets the relay up end to end: the Windows host
     * shows its relay key, the VPS lets only that key listen on one loopback port, then the host
     * starts publishing. [vpsId] null turns the relay off and removes the key from the VPS.
     */
    suspend fun setRelay(id: String, vpsId: String?) = serial(id) {
        val row = saved.value.getValue(id)
        check(row.paired && row.isLan && row.removal == null)
        requireDirect(row)
        val previous = row.relay
        if (vpsId == null) {
            exchange(row, HostRequest(HostRelayActions.CLEAR, row.serverId, row.token)).requireOk()
            persist(row.copy(relay = null))
            connections.invalidate { it == row.binding() }
            tunnels.close(previous?.vpsId)
            awayFromHome.remove(id)
            previous?.let { revokeRelayKey(it.vpsId, row.serverId) }
            return@serial
        }
        // Always acquire the LAN lane before the VPS lane. Never race a new relay against VPS removal.
        check(!saved.value.getValue(vpsId).isLan)
        installRelay(row, vpsId)
    }

    private suspend fun installRelay(row: Pairing, vpsId: String) = serial(vpsId) {
        val previous = row.relay
        val vps = saved.value.getValue(vpsId)
        check(vps.paired && !vps.isLan && vps.removal == null)
        val config = currentConfig(vps)
        val status = checkNotNull(exchange(row, HostRequest(HostRelayActions.STATUS, row.serverId, row.token)).requireOk().relay)
        val port = RelayRoute.portFor(row.serverId)
        DalappSshHost(config, vps.key).authorizeRelay(row.serverId, status.publicKey, port)
        val route = RelayRoute(config.host.trim(), config.port, config.username.trim(), checkNotNull(config.assistantHostKey), port)
        try {
            exchange(row, HostRequest(HostRelayActions.SET, row.serverId, row.token, relay = route)).requireOk()
        } catch (e: HostFailure) {
            // Definitely refused: a newly added server keeps no line for it. An unknown outcome keeps the line,
            // since the host may already publish there; the dialog then shows the host's own route.
            if (previous?.vpsId != vpsId) withContext(NonCancellable) { revokeRelayKey(vpsId, row.serverId) }
            throw e
        }
        persist(row.copy(relay = PairingRelay(vpsId, port)))
        connections.invalidate { it == row.binding() }
        if (previous != null && previous.vpsId != vpsId) {
            tunnels.close(previous.vpsId)
            revokeRelayKey(previous.vpsId, row.serverId)
        }
    }

    /**
     * Changing the relay restarts the host's publisher, which would cut a relayed request before its
     * reply and leave both sides half changed. The owner changes it on the home network only.
     */
    private suspend fun requireDirect(row: Pairing) {
        if (row.sshId in awayFromHome || !DalappLanHost(checkNotNull(row.lanAddress), checkNotNull(row.lanPort), row.key).presentsPin())
            throw HostFailure("RELAYED")
        connections.invalidate { it == row.binding() }
    }

    /**
     * Best effort. The host deletes its relay key when the relay is turned off, so a line left on an
     * unreachable server matches no key; switching servers keeps the key, but the host no longer publishes there.
     */
    private suspend fun revokeRelayKey(vpsId: String, serverId: String) {
        val vps = saved.value[vpsId]?.takeIf { it.paired && !it.isLan } ?: return
        try { DalappSshHost(currentConfig(vps), vps.key).revokeRelay(serverId) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) {}
    }

    /** The host's own view of its relay: whether it is currently published on the VPS. */
    suspend fun relayStatus(id: String): HostRelayStatus? {
        val row = saved.value.getValue(id)
        if (!row.paired || !row.isLan) return null
        return exchange(row, HostRequest(HostRelayActions.STATUS, row.serverId, row.token)).requireOk().relay
    }

    private fun HostReply.requireOk() = also { if (!ok) throw HostFailure(error) }

    private val projectLocks = ConcurrentHashMap<String, Mutex>()

    /**
     * Host projects granted to [assistantId] on this phone, as last reported. Lazy: nothing connects
     * until a tool uses one, and the host checks the grant on every call.
     */
    fun projectTargets(assistantId: String): List<RemoteTarget> = live.value.values
        .filter { it.paired && it.removal == null }
        .flatMap { device -> device.projects.filter { assistantId in it.phoneAssistants }.map { device to it } }
        .map { (device, project) ->
            val name = "${device.name} · ${project.name}"
            fun granted() = live.value[device.sshId]?.let { now ->
                now.paired && now.removal == null && now.serverId == device.serverId &&
                    now.projects.any { it.id == project.id && it.path == project.path && assistantId in it.phoneAssistants }
            } == true
            RemoteTarget(project.id, name, "项目 · ${device.name} · ${project.path}", EnvironmentKind.PROJECT_WORKSPACE,
                current = { granted() }) {
                if (!granted()) return@RemoteTarget null
                val status = EnvironmentStatus(project.id, name, EnvironmentKind.PROJECT_WORKSPACE, project.path, ready = true,
                    detail = device.name)
                val workspace = RemoteProjectWorkspace(status, { call -> projectCall(device.sshId, device.serverId, assistantId, call) },
                    projectLocks.computeIfAbsent("${device.serverId}/${project.id}") { Mutex() })
                WorkspaceEndpoint(workspace, workspace)
            }
        }

    /** Not serialized with device management: a command poll must not hold up other requests. */
    private suspend fun projectCall(sshId: String, serverId: String, assistantId: String, call: ProjectCall): ProjectResult =
        withContext(Dispatchers.IO) {
            loaded.await()
            check(!storageFailed.value)
            val row = saved.value[sshId]?.takeIf { it.paired && it.removal == null && it.serverId == serverId } ?: throw ProjectRejected("NOT_FOUND")
            val request = HostRequest(HostProjectActions.CALL, row.serverId, row.token, assistantId = assistantId, projectCall = call)
            val reply = try { exchange(row, request, DalappConnectionPool.Lane.PROJECT) }
                catch (refused: HostFailure) { throw ProjectRejected(refused.code) }
            reply.projectResult ?: throw IOException("Invalid Dalapp server reply")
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
        saved.value.values.filter { it.paired && it.removal == null && (target == null || it.serverId == target.server) }.map { row ->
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
        val current = saved.value[row.sshId]?.takeIf { it.paired && it.removal == null && it.binding() == row.binding() } ?: return emptyList()
        return current.view(devices.value[row.sshId]?.takeIf { it.serverId == row.serverId })
            .projectDelegationTargets(target, providerProfiles, fresh, failure)
    }

    /** The model grant must still be shared. The receiving server checks mode, model and activity on send. */
    suspend fun delegationGrantCurrent(target: ConversationSummary): Boolean {
        val key = HostedId.parse(target.id) ?: return false
        val grant = target.hostModelGrant ?: return false
        val providerProfiles = repo.getProviderProfiles()
        val row = saved.value[target.hostSshId ?: return false] ?: return false
        return !storageFailed.value && row.paired && row.removal == null && row.serverId == key.server &&
            row.view().models(providerProfiles).any { it.id == target.presetId && it.grant == grant }
    }

    suspend fun dispatch(item: Delegation, target: ConversationSummary, issuer: String, instruction: String) {
        val key = requireNotNull(HostedId.parse(item.targetId))
        val row = devices.value.getValue(checkNotNull(target.hostSshId))
        require(row.serverId == key.server && target.id == item.targetId)
        try {
            val reply = request(row.sshId, HostRequest("send", key.server, assistantId = key.assistant,
                runId = item.id, handoff = repo.delegations.dispatchReceipt(item),
                delegationSource = item.phoneSource(issuer), delegationTitle = item.title,
                text = com.henry.dalapp.agent.delegationText(item.title, instruction), mode = target.approvalMode,
                modelId = requireNotNull(target.presetId),
                modelGrant = checkNotNull(target.hostModelGrant)))
            val run = checkNotNull(reply.run)
            // A terminal reply to a duplicate send has no delivery scope. Recover it through the original receipt.
            if (DelegationStatus.valueOf(run.status).active) repo.delegations.reconcile(item, run)
        } catch (error: HostFailure) {
            if (error.code !in setOf("BUSY", "MODEL_UNAVAILABLE", "NOT_FOUND", "INVALID", "STALE", "COMPACTION_STALE")) throw error
            repo.delegations.finish(item.id, DelegationStatus.FAILED, "${item.targetName} 正在回复、配置已变化或不可用，未接手任务。")
        }
    }

    private suspend fun checkHandoffs(row: Pairing, roster: List<HostAssistant>) {
        for (item in repo.delegations.outstanding()) {
            val target = HostedId.parse(item.targetId) ?: continue
            if (target.server != row.serverId || item.id in dispatching) continue
            val active = roster.singleOrNull { it.id == target.assistant }?.active
            if (active?.id == item.id && active.status == item.status.name) continue
            val reply = try {
                exchange(row, HostRequest("handoff", row.serverId, row.token, assistantId = target.assistant,
                    runId = item.id, handoff = item.phoneReceipt()), DalappConnectionPool.Lane.DOWNLOAD)
            } catch (e: HostFailure) {
                when (e.code) {
                    "NOT_FOUND" -> repo.delegations.finish(item.id, DelegationStatus.INTERRUPTED, "未查到原运行记录，请核实，不会自动重发。")
                    "AUTH", "OUTDATED", "UNAVAILABLE" -> return
                }
                continue // Other rejections remain outstanding; never resend the task.
            } catch (e: IOException) {
                // exchange has already published the connection failure. Keep every remaining run outstanding.
                return
            }
            repo.delegations.reconcile(item, reply.run ?: continue, reply.handoffImages)
        }
    }

    /** Exactly one observer per paired device, independent of other devices' work and failures. */
    suspend fun observeForeground() = coroutineScope {
        visible.value = true
        try {
            val jobs = mutableMapOf<String, Job>()
            saved.map { rows -> rows.filterValues { it.paired || it.isLan }.keys }.distinctUntilChanged().collect { ids ->
                for (removed in jobs.keys - ids) jobs.remove(removed)?.cancel()
                for (id in ids) jobs.getOrPut(id) {
                    launch(Dispatchers.IO) {
                        var resumed = true
                        while (isActive) {
                            try {
                                val previous = discovery[id]
                                if (previous == null) serial(id) {
                                    val row = saved.value.getValue(id)
                                    if (row.isLan && !row.paired) {
                                        pairLan(row, HostRequest("pair", row.serverId, row.token))
                                        syncLocked(id)
                                    } else if (discovery[id] == null) syncLocked(id)
                                } else {
                                    val recovered = resumed || devices.value[id]?.online == false
                                    if (!previous.justChecked() || recovered && previous.retry.due(true)) {
                                        discover(id, previous, recovered)
                                    }
                                }
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { /* Failed checks leave the affected work pending. */ }
                            try { relocateLan(id) } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { /* The saved address stays; the next round tries again. */ }
                            if (devices.value[id] == null) break
                            resumed = devices.awaitDiscovery(id)
                        }
                    }
                }
            }
        } finally { visible.value = false }
    }

    /** A stale connection hint never rejects an explicit action. Share the first successful check. */
    suspend fun ensureAvailable(sshId: String, refreshRoster: Boolean = false): HostDevice = serial(sshId) {
        val row = saved.value.getValue(sshId)
        checkPairing(row)
        if (refreshRoster || live.value[sshId]?.hasCurrentRoster != true) {
            val previous = discovery[sshId]
            val token = previous?.token.orEmpty()
            val reply = exchange(row, HostRequest("list", row.serverId, row.token, changeToken = token))
            val list = reply.copy(assistants = reply.resolveRoster(token, previous?.roster.orEmpty()))
            publishRoster(row, list)
            if (previous != null) discovery[sshId] = previous.withRoster(list)
            if (refreshRoster) checkHandoffs(row, list.assistants)
        }
        live.value.getValue(sshId)
    }

    private suspend fun discover(id: String, previous: HostDiscovery, recovered: Boolean) {
        val row = saved.value.getValue(id)
        val request = HostRequest("list", row.serverId, row.token, changeToken = previous.token)
        val response = exchange(row, request, DalappConnectionPool.Lane.DISCOVERY)
        serial(id) {
            if (discovery[id] !== previous || saved.value[id] !== row) return@serial
            val list = response.copy(assistants = response.resolveRoster(request.changeToken, previous.roster))
            acceptList(row, list, previous, recovered)
        }
    }

    private suspend fun refreshDevices(filter: (Pairing) -> Boolean) = supervisorScope {
        loaded.await()
        for (row in saved.value.values.filter { it.paired && filter(it) }) launch {
            try { refresh(row.sshId) } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* syncLocked publishes failures while holding the current device's write lane. */ }
        }
    }

    suspend fun refresh(id: String) = serial(id) { syncLocked(id) }

    private suspend fun reconcileMemory(row: Pairing) {
        val grant = row.memory ?: return
        val library = repo.sharedMemory
        fun failed(value: Boolean) = live.update { hosts ->
            hosts[row.sshId]?.let { hosts + (row.sshId to it.copy(memorySyncFailed = value)) } ?: hosts
        }
        try {
            synchronizeMemory(grant, library::sharedSnapshot, library::mergeShared) { req ->
                exchange(row, req.copy(serverId = row.serverId, token = row.token))
            }
            if (grant.pending) persist(row.copy(memory = grant.confirmed(grant.revision)))
            failed(false)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            failed(true)
            if (storageFailed.value || e is HostFailure && e.code == "AUTH") throw e
        }
    }

    private suspend fun prepareConfig(id: String): HostConfigPlan {
        val row = saved.value.getValue(id)
        check(row.paired)
        val plan = if (row.removal != null) row.withdraw() else configuration.first().plan(row)
        if (plan.row != row) persist(plan.row)
        return plan
    }

    private suspend fun revokePending(plan: HostConfigPlan, rejected: MutableSet<HostServiceKind>) {
        val id = plan.row.sshId
        syncServices(id, emptyMap(), sharing = false, rejectedServices = rejected)
        plan.deliver(saved.value.getValue(id), null, { exchange(plan.row, it) }, ::persist)
    }

    private suspend fun revokeMemory(id: String) {
        val current = saved.value.getValue(id)
        if (current.memory?.let { !it.shared && it.pending } == true) {
            reconcileMemory(current)
            if (live.value[id]?.online != true) throw IOException("Memory revocation transport is unavailable")
        }
    }

    private fun syncFailed(id: String, failed: Boolean) = live.update { hosts ->
        hosts[id]?.let { hosts + (id to it.copy(syncFailed = failed)) } ?: hosts
    }

    /** Journal edits before touching the network, including on a device that is already offline. */
    private suspend fun syncLocked(id: String) {
        discovery.remove(id)
        try {
            val plan = prepareConfig(id)
            val row = plan.row
            val rejected = mutableSetOf<HostServiceKind>()
            val list = listAfterRevocations(
                revokeServices = { revokePending(plan, rejected) }, revokeMemory = { revokeMemory(id) },
                readList = { exchange(row, HostRequest("list", row.serverId, row.token)) },
            )
            acceptList(saved.value.getValue(id), list, previous = null, recovered = false, prepared = plan)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { syncFailed(id, true); throw e }
    }

    /** Called under the device lock. Publishing may persist a new roster, so each subsequent
     * writer must start from the latest pairing, not the snapshot used for the list request. */
    private suspend fun acceptList(
        source: Pairing, list: HostReply, previous: HostDiscovery?, recovered: Boolean,
        prepared: HostConfigPlan? = null,
    ) {
        val id = source.sshId
        val current = live.value.getValue(id)
        if (!current.rosterConfirmed || current.assistants != list.assistants) publishRoster(source, list)
        else if (current.projects != list.projects.orEmpty()) live.update { hosts ->
            hosts[id]?.let { hosts + (id to it.copy(projects = list.projects.orEmpty())) } ?: hosts
        }
        val retry = previous?.retry ?: ConfigRetry()
        if (previous != null) {
            revokeMemory(id)
            if (live.value[id]?.online != true) return // Keep the previous cursor for recovery.
        }
        var configError: Exception? = null
        if (previous == null || retry.due(recovered)) {
            try {
                val plan = prepared ?: prepareConfig(id).also { revokePending(it, mutableSetOf()) }
                val unsupported = plan.deliver(saved.value.getValue(id), list.protocols, { exchange(plan.row, it) }, ::persist)
                live.update { hosts -> hosts + (id to hosts.getValue(id).copy(unsupported = unsupported)) }
                syncServices(id, plan.services, sharing = true, rejectedServices = mutableSetOf())
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (storageFailed.value) throw e
                configError = e
            }
            val incomplete = configError != null || saved.value.getValue(id).pendingConfig
            syncFailed(id, incomplete)
            retry.record(incomplete)
        }
        val memory = saved.value.getValue(id).memory
        val syncMemory = memory?.shared == true && (memory.pending || current.memorySyncFailed ||
            previous == null || recovered || previous.memoryChanged(memory, list))
        // A broken transport is not a reason to open another channel for every remaining job.
        if (configError != null && live.value[id]?.online != true) {
            if (syncMemory) live.update { hosts -> hosts + (id to hosts.getValue(id).copy(memorySyncFailed = true)) }
            discovery[id] = HostDiscovery(list, retry)
            throw configError
        }
        if (syncMemory) reconcileMemory(saved.value.getValue(id))
        discovery[id] = HostDiscovery(list, retry)
        if (live.value[id]?.online == true) checkHandoffs(source, list.assistants)
        configError?.let { throw it }
    }

    private suspend fun syncServices(
        id: String, payloads: Map<HostServiceKind, String>, sharing: Boolean, rejectedServices: MutableSet<HostServiceKind>,
    ) {
        var row = saved.value.getValue(id)
        val base = HostRequest("service", row.serverId, row.token)
        syncPendingHostServices(row.services, payloads, sharing, rejectedServices,
            exchange = { kind, payload, revision ->
                exchange(row, base.copy(itemId = kind.wireId, text = payload, revision = revision)).revision
            }, confirmed = { kind, grant ->
                row = row.copy(services = row.services + (kind to grant))
                persist(row)
            }, reject = { kind, failure ->
                live.update { hosts ->
                    val device = hosts[id] ?: return@update hosts
                    hosts + (id to device.copy(serviceFailures = device.serviceFailures + (kind to failure)))
                }
            })
    }

    private suspend fun <T> withCurrentConnection(row: Pairing, block: suspend () -> T): T =
        if (row.isLan) block() else repo.useHostConnection(currentConfig(row), block)

    private suspend fun publishRoster(source: Pairing, list: HostReply) {
        var row = source
        val id = source.sshId
        withCurrentConnection(row) {
            checkPairing(row)
            val roster = list.assistants.map(HostAssistant::forOfflineRoster)
            val ids = roster.mapTo(hashSetOf()) { it.id }
            val prior = live.value[id]
            if (prior?.hasCurrentRoster != true || row.roster.any { it.id !in ids }) {
                val verified = row.view(prior).copy(assistants = list.assistants, rosterConfirmed = true)
                repo.delegations.discardRetiredImages(verified, repo.attachmentStore)
            }
            if (roster != row.roster) { row = row.copy(roster = roster); persist(row) }
            live.update { hosts ->
                hosts + (id to row.view(hosts[id]).copy(assistants = list.assistants, rosterConfirmed = true,
                    projects = list.projects.orEmpty()))
            }
        }
    }

    /** A cached roster can prove presence, never absence. A pending re-pair is not an uninstall. */
    suspend fun discardRetiredDrafts() {
        loaded.await()
        if (storageFailed.value) return
        HostedDraftStore.discardRetired(context) { owner ->
            !storageFailed.value && devices.value.values.confirmsRemoval(owner)
        }
    }

    suspend fun evictHostedMedia(owner: com.henry.dalapp.host.HostedId) = mediaCache.evict(owner)

    suspend fun phoneHandoffFile(item: Delegation, image: com.henry.dalapp.agent.MessageAttachment): File = withContext(Dispatchers.IO) {
        loaded.await()
        val target = requireNotNull(HostedId.parse(item.targetId))
        val row by lazy { saved.value.values.single { it.paired && it.serverId == target.server } }
        repo.delegations.receiveImage(item, image, repo.attachmentStore) { file ->
            val response = exchange(row, HostRequest("download", row.serverId, row.token, target.assistant,
                download = file), DalappConnectionPool.Lane.DOWNLOAD)
            checkNotNull(response.file)
        }
    }

    suspend fun mediaFile(id: String, serverId: String, assistantId: String,
        attachment: com.henry.dalapp.agent.MessageAttachment, handoff: HostHandoffRef? = null,
    ): File = withContext(Dispatchers.IO) {
        loaded.await()
        val row = saved.value.getValue(id)
        check(row.serverId == serverId)
        checkPairing(row)
        val binding = row.binding()
        val route = listOfNotNull(id, serverId, assistantId, binding.endpoint, binding.key, binding.token, handoff?.digest).joinToString("\u0000")
        require(handoff == null || handoff.phoneOwnerId == null && attachment.isHandoffImage())
        suspend fun verifyPairing() = if (row.isLan) checkPairing(row)
            else repo.useHostConnection(currentConfig(row)) { checkPairing(row) }
        verifyPairing()
        suspend fun verifyLease() {
            verifyPairing()
            if (handoff != null) {
                val reply = exchange(row, HostRequest("handoff", serverId, row.token, assistantId, handoff.runId,
                    handoff = handoff), DalappConnectionPool.Lane.DOWNLOAD)
                check(reply.run?.id == handoff.runId && attachment in reply.handoffImages)
            }
        }
        mediaCache.file(HostedId(serverId, assistantId), route, attachment, ::verifyLease) { file ->
            checkPairing(row)
            val response = exchange(row, HostRequest("download", serverId = serverId, assistantId = assistantId, token = row.token,
                download = file.copy(handoff = handoff)), DalappConnectionPool.Lane.DOWNLOAD)
            checkNotNull(response.file)
        }
    }

    /** Only proposals owned by this phone need to be ordered with device sync. Ordinary approvals
     * keep the control lane, independent of roster refreshes and group reads. */
    suspend fun approve(id: String, decision: HostRequest, run: HostRun): HostReply {
        require(decision.action == "approve" && decision.runId == run.id && decision.groupId == run.groupId &&
            decision.approvalId.isNotEmpty() && decision.approvalId == run.approvalId)
        val proposal = if (decision.approved) run.phoneProposal() else null
        if (proposal == null) return request(id, decision)
        return serial(id) {
            val row = saved.value.getValue(id)
            require(row.paired && row.serverId == decision.serverId)
            row.requireAssistantRequest(decision)
            val target = decision.copy(token = row.token)
            val current = exchange(row, HostRequest(if (run.groupId.isEmpty()) "run" else "groupRun",
                row.serverId, row.token, decision.assistantId, run.id, groupId = run.groupId)).run
            if (current?.approvalId != run.approvalId || current.approvalCall != run.approvalCall || current.preview != run.preview) {
                throw HostFailure("STALE")
            }
            val edit = try {
                saveProposal(row, proposal)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { PhoneSave(HostPhoneEdit(false)) }
            // Reserve this revision before sending it. A lost reply leaves an ordinary pending
            // sync, not an approval to replay or a revision that another edit could reuse.
            val pending = edit.applyTo(row)
            if (pending != row) {
                persist(pending)
                // The catalog observer may already see the new digest. A lost reply must still
                // cause the next discovery to reconcile this grant, even with an unchanged roster.
                discovery.remove(id)
            }
            val reply = exchange(pending, target.copy(phoneEdit = edit.receipt), DalappConnectionPool.Lane.CONTROL)
            if (pending != row) {
                check(reply.revision == edit.receipt.revision)
                persist(edit.applyTo(pending, reply.revision))
            }
            reply
        }
    }

    private class PhoneSave(val receipt: HostPhoneEdit, val grant: ServiceGrant? = null) {
        fun applyTo(row: Pairing, confirmed: Long = 0): Pairing {
            val next = grant?.confirmed(confirmed) ?: return row
            val skill = receipt.skill ?: return row.copy(user = next)
            return row.copy(extensions = row.extensions + (hostSkillKey(skill.id) to next))
        }
    }

    private suspend fun saveProposal(row: Pairing, proposal: PhoneProposal): PhoneSave = when (proposal) {
        is PhoneProposal.User -> {
            val grant = requireNotNull(row.user).also { require(it.shared && !it.pending) }
            check(repo.replaceMyProfile(proposal.before, proposal.text))
            val next = grant.change(contentDigest(proposal.text))
            PhoneSave(HostPhoneEdit(true, next.revision), next)
        }
        is PhoneProposal.Skill -> {
            val skill = proposal.proposal
            val grant = row.extensions[hostSkillKey(skill.id)]
            if (skill.updating) require(grant != null && grant.shared && !grant.pending)
            val original = catalog.read(skill.id)
            check(skill.matches(original))
            val saved = saveSkill(original, skill.document)
            if (!skill.updating) PhoneSave(HostPhoneEdit(true)) else {
                val next = checkNotNull(grant).change(hostSkillDigest(saved))
                PhoneSave(HostPhoneEdit(true, next.revision, saved), next)
            }
        }
    }

    /** A multi-frame profile operation must never look up a fresh route between chunks. */
    internal suspend fun <T> withHostedPersonaRoute(
        owner: HostedId, edit: Boolean = false, block: suspend (suspend (HostRequest) -> HostReply) -> T,
    ): T {
        loaded.await()
        val route = saved.value.values.single { it.paired && it.serverId == owner.server }
        suspend fun transfer(): T {
            checkPairing(route)
            return block { request ->
                route.requireAssistantRequest(request)
                exchange(route, request.copy(serverId = owner.server, token = route.token, assistantId = owner.assistant),
                    assistantRequestLane(request.action))
            }
        }
        return if (edit) serial(route.sshId) { transfer() } else withContext(Dispatchers.IO) {
            val result = transfer()
            if (route.isLan) checkPairing(route)
            else repo.useHostConnection(currentConfig(route)) { checkPairing(route) }
            result
        }
    }

    suspend fun request(id: String, request: HostRequest): HostReply {
        val lane = assistantRequestLane(request.action)
        suspend fun send(): HostReply {
            val row = saved.value.getValue(id)
            require(row.paired && request.serverId == row.serverId)
            row.requireAssistantRequest(request)
            val policy = when (request.action) {
                "send", "groupSend", HostHistoryActions.REGENERATE, HostHistoryActions.RESUBMIT, HostHistoryActions.CONTINUE,
                HOST_COMPACT_ACTION, HOST_GROUP_COMPACT -> {
                    val profiles = repo.getProviderProfiles()
                    val current = repo.preferences.settings.first().compactionPolicy.forDevice(profiles, row.grants)
                    if (request.action == HOST_COMPACT_ACTION || request.action == HOST_GROUP_COMPACT) {
                        if (!row.view().confirmsCompaction(request, current, profiles)) throw HostFailure("COMPACTION_STALE")
                    }
                    current
                }
                else -> null
            }
            val grant = if (policy != null || request.action == HOST_CONTEXT_ACTION || request.action == HOST_GROUP_CONTEXT)
                row.user?.takeIf { it.shared && !it.pending }?.applied else null
            return exchange(row, request.copy(token = row.token, userGrant = grant, compaction = policy), lane)
        }
        if (lane == DalappConnectionPool.Lane.RPC) return serial(id) { send() }
        // Approval keeps its write lease, but is ordered by the assistant rather than all device traffic.
        require(request.waitMillis in 0..HostWire.MAX_WAIT_MILLIS)
        return withContext(Dispatchers.IO) {
            loaded.await()
            check(!storageFailed.value)
            send()
        }
    }
}
