package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.host.HostAttachmentRef
import com.henry.dalapp.host.HostFileChunk
import com.henry.dalapp.host.HostFileRequest
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import com.henry.dalapp.agent.GroupWork
import com.henry.dalapp.agent.GroupProgress
import com.henry.dalapp.agent.groupProgress
import com.henry.dalapp.agent.groupMedia
import com.henry.dalapp.agent.isGroupFileSnapshot
import com.henry.dalapp.agent.releaseMedia
import com.henry.dalapp.agent.validExpression
import com.henry.dalapp.host.validGroupMedia
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReplyContinuation
import com.henry.dalapp.host.HostHistoryActions
import com.henry.dalapp.agent.delegationResultId
import com.henry.dalapp.agent.delegationResultMessage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostProject
import com.henry.dalapp.host.HOST_COMPACTION_POLICY
import com.henry.dalapp.host.HOST_DEFAULT_MODEL
import com.henry.dalapp.host.HostDefaultModel
import com.henry.dalapp.host.HostCompaction
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostService
import com.henry.dalapp.host.HostTask
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.server.ServerEngine.Companion.SUCCEEDED
import com.henry.dalapp.host.hostedMediaExtension
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.util.UUID

private const val PAGE_BYTES = 3 * 1024 * 1024
private const val PRE_VAULT_SCHEMA = 5
private const val MODEL_VAULT_SCHEMA = 6
private const val EXTENDED_VAULT_SCHEMA = 7
private const val GENERATED_MEDIA_SCHEMA = 8
private const val GROUP_REPLICA_SCHEMA = 9
private const val PORTRAIT_SCHEMA = 10
private const val CLIENT_SCHEMA = 11
private const val CLIENT_LOGIN_SCHEMA = 12
private const val SCHEMA = 13
private const val GROUP_COMPACTION_ANCHOR = "group-compaction-anchor:"
internal const val GLOBAL_POLICY = "global"
private fun isVaultRecord(kind: String) = kind == "sync" || kind == "mcp" || kind == "service" ||
    kind == HOST_COMPACTION_POLICY || kind == HOST_DEFAULT_MODEL

private const val VAULT_CHECK = "provider vault ready"
private const val APPLICATION_ID = 0x44414c50 // DALP

internal data class Revision<T>(val revision: Long, val item: T?)
internal data class ServerConfig(
    val serverId: String,
    val token: String,
    val user: String,
    val userRevision: Long,
    val providers: Map<String, Revision<ProviderProfile>>,
    val skills: Map<String, Revision<SkillDocument>>,
    val mcps: Map<String, Revision<McpServerConfig>>,
    val services: Map<String, Revision<HostService>>,
    val policy: Revision<HostCompaction>,
    val defaultModel: Revision<HostDefaultModel>,
) {
    override fun toString() = "ServerConfig($serverId)"

    val compaction get() = policy.item ?: HostCompaction()

    /** An upgrade may start a scheduled turn before the first phone sync. Never buy an implicit summary. */
    fun summaryPreset(main: ModelPreset): ModelPreset? {
        val choice = policy.item ?: return null
        val id = choice.modelId ?: return main
        if (choice.grant == null || grant(id) != choice.grant) return null
        return preset(id)
    }

    fun preset(id: String) = providers.values.mapNotNull { row ->
        row.item?.let { profile -> profile.models.singleOrNull { it.id == id }?.let(profile::toPreset) }
    }.singleOrNull()

    fun grant(modelId: String): com.henry.dalapp.host.HostModelGrant? {
        val service = preset(modelId)?.providerProfileId ?: return null
        return com.henry.dalapp.host.HostModelGrant(service, providers.getValue(service).revision)
    }
}

internal data class StoredRun(val state: HostRun, val question: AgentMessage)
internal data class GroupRunKey(val groupId: String?, val digest: String?)
internal data class MessagePage(
    val rows: List<AgentMessage>, val first: Long, val last: Long, val earlier: Boolean, val later: Boolean,
)

/** A process lock is never used to store content. Check it before opening it for writing. */
internal fun serverLock(root: Path): Path = root.resolve("server.lock").also { file ->
    check(Files.notExists(file, NOFOLLOW_LINKS) || (Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) == 0L))
}

/** A single writer under the daemon's process lock. No SQL transaction spans a model, SSH or approval wait. */
internal class ServerStore(val root: Path) : AutoCloseable {
    val files = AssistantFiles(root)
    val uploads = ServerUploads(root.resolve("incoming-upload"))
    private val file = privateDirectory(root).resolve("server.sqlite")
    private val url = "jdbc:sqlite:${file.toUri().toASCIIString()}"
    private val db: Connection
    private val vault: ProviderVault
    private val serverId: String

    init {
        val fresh = Files.notExists(file, NOFOLLOW_LINKS)
        if (fresh) {
            val lock = serverLock(root)
            Files.newDirectoryStream(root).use { entries ->
                // The socket is bound only after opening SQLite. Even a stale one rules out a first boot.
                check(entries.all { it == lock }) { "Unsupported server storage" }
            }
        } else {
            check(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) > 0 &&
                Files.notExists(root.resolve("config.json"), NOFOLLOW_LINKS)) { "Unsupported server storage" }
            serverPlatform.storage.checkDatabaseFile(file)
        }
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            val sidecar = root.resolve("${file.fileName}$suffix")
            if (!Files.notExists(sidecar, NOFOLLOW_LINKS)) {
                check(Files.isRegularFile(sidecar, NOFOLLOW_LINKS))
                serverPlatform.storage.checkDatabaseFile(sidecar)
            }
        }
        db = DriverManager.getConnection(url)
        try {
            val existingSchema = if (fresh) null else {
                check(db.query("PRAGMA application_id") { it.getInt(1) }.single() == APPLICATION_ID) { "Unsupported server storage" }
                db.query("PRAGMA user_version") { it.getInt(1) }.single().also {
                    check(it in 3..SCHEMA) { "Unsupported server storage" }
                }
            }
            serverPlatform.storage.restrictFile(file)
            check(db.query("PRAGMA journal_mode=WAL") { it.getString(1) }.single().equals("wal", ignoreCase = true))
            db.createStatement().use {
                it.execute("PRAGMA foreign_keys=ON")
                it.execute("PRAGMA synchronous=FULL")
                it.execute("PRAGMA secure_delete=ON")
            }
            if (fresh) initialize()
            val schema = existingSchema ?: PRE_VAULT_SCHEMA
            serverId = db.query("SELECT id FROM device WHERE singleton=1") { it.getString(1) }.single().also { check(validUuid(it)) }
            vault = ProviderVault.load(root, allowCreate = schema < MODEL_VAULT_SCHEMA)
            if (schema < MODEL_VAULT_SCHEMA) migrateProviderVault(schema)
            val verifier = db.query("SELECT verifier FROM provider_vault WHERE singleton=1") { it.getString(1) }.singleOrNull()
                ?: throw ProviderStorageKeyUnavailable()
            if (vault.open(providerVaultAad("check", serverId), verifier) != VAULT_CHECK) throw ProviderStorageKeyUnavailable()
            if (schema < EXTENDED_VAULT_SCHEMA) migrateAdditionalSecrets()
            if (schema < GENERATED_MEDIA_SCHEMA) migrateGeneratedMedia()
            if (schema < GROUP_REPLICA_SCHEMA) migrateGroupReplica()
            if (schema < PORTRAIT_SCHEMA) migratePortraits()
            if (schema < CLIENT_SCHEMA) installClientRegistry()
            if (schema < CLIENT_LOGIN_SCHEMA) reserveClientLogins()
            if (schema < SCHEMA) installProjects()
            transaction { installHistoryStorage() }
            // Make the pre-upgrade WAL inaccessible even if the prior process died after the migration commit.
            check(db.query("PRAGMA wal_checkpoint(TRUNCATE)") { it.getInt(1) }.single() == 0) { "Server checkpoint unavailable" }
            check(db.query("PRAGMA foreign_key_check") { true }.isEmpty()) { "Broken server storage" }
        } catch (e: Throwable) {
            db.close()
            throw e
        }
    }

    private fun initialize() = transaction {
        createStatement().use { sql ->
            sql.execute("PRAGMA application_id=$APPLICATION_ID")
            sql.execute("""CREATE TABLE device(singleton INTEGER PRIMARY KEY CHECK(singleton=1), id TEXT NOT NULL,
                token TEXT NOT NULL, user TEXT NOT NULL, user_revision INTEGER NOT NULL)""")
            sql.execute("""CREATE TABLE sharing(kind TEXT NOT NULL, id TEXT NOT NULL, revision INTEGER NOT NULL,
                payload TEXT, PRIMARY KEY(kind,id)) WITHOUT ROWID""")
            // Null profile = deleted identity. Old create/send retries must never recreate its home.
            sql.execute("CREATE TABLE assistants(id TEXT PRIMARY KEY NOT NULL, profile TEXT)")
            sql.execute("""CREATE TABLE messages(owner TEXT NOT NULL REFERENCES assistants(id), journal TEXT NOT NULL,
                seq INTEGER NOT NULL, id TEXT NOT NULL, body TEXT NOT NULL, handoff TEXT, returned TEXT,
                PRIMARY KEY(owner,journal,seq), UNIQUE(owner,id)) WITHOUT ROWID""")
            sql.execute("CREATE UNIQUE INDEX handoff_receipt ON messages(owner,handoff) WHERE handoff IS NOT NULL")
            sql.execute("""CREATE TABLE tasks(owner TEXT NOT NULL REFERENCES assistants(id), id TEXT NOT NULL,
                spec TEXT, next_at INTEGER GENERATED ALWAYS AS (json_extract(spec, '$.nextAt')) STORED,
                PRIMARY KEY(owner,id)) WITHOUT ROWID""")
            sql.execute("CREATE INDEX due_tasks ON tasks(next_at) WHERE next_at IS NOT NULL")
            sql.execute("""CREATE TABLE runs(owner TEXT NOT NULL, id TEXT NOT NULL, question TEXT NOT NULL,
                state TEXT NOT NULL, active INTEGER NOT NULL CHECK(active IN (0,1)), sender TEXT,
                PRIMARY KEY(owner,id),
                FOREIGN KEY(owner,question) REFERENCES messages(owner,id) ON DELETE CASCADE) WITHOUT ROWID""")
            sql.execute("CREATE UNIQUE INDEX active_run ON runs(owner) WHERE active=1")
            sql.execute("CREATE INDEX task_runs ON runs(owner,json_extract(state,'$.startedAt') DESC) WHERE json_extract(state,'$.taskId')<>''")
        }
        createGroupWork()
        change("INSERT INTO device VALUES (1,?,'','',0)", UUID.randomUUID().toString())
        createStatement().use { it.execute("PRAGMA user_version=$PRE_VAULT_SCHEMA") }
    }

    /** A run is ordered by local admission, not by device clocks. A deleted row retains only its routing key. */
    private fun Connection.createGroupWork() = createStatement().use { sql ->
        sql.execute("""CREATE TABLE group_work(owner TEXT NOT NULL REFERENCES assistants(id), id TEXT NOT NULL,
            group_id TEXT, anchor TEXT, digest TEXT, PRIMARY KEY(owner,id),
            CHECK((group_id IS NULL AND anchor IS NULL AND digest IS NULL) OR
                (group_id IS NOT NULL AND anchor IS NOT NULL AND digest IS NOT NULL)))""")
        sql.execute("CREATE INDEX group_work_route ON group_work(owner,group_id)")
    }

    /** Upgrade from schemas 3 and 4 only: per-assistant command grants were folded into the approval mode. */
    private fun Connection.dropCommandGrants() = createStatement().use { sql ->
        sql.execute("UPDATE assistants SET profile=json_remove(profile,'$.commands') WHERE profile IS NOT NULL")
        sql.execute("UPDATE tasks SET spec=json_remove(spec,'$.commands') WHERE spec IS NOT NULL")
    }

    /** Upgrade once, under the process lock. A crash leaves either all legacy rows or all sealed rows. */
    private fun migrateProviderVault(schema: Int) = transaction {
        if (schema == 3) createGroupWork()
        if (schema <= 4) dropCommandGrants()
        sealExisting("sync")
        createStatement().use { it.execute("CREATE TABLE provider_vault(singleton INTEGER PRIMARY KEY CHECK(singleton=1), verifier TEXT NOT NULL)") }
        change("INSERT INTO provider_vault VALUES (1,?)", vault.seal(providerVaultAad("check", serverId), VAULT_CHECK))
        createStatement().use { it.execute("PRAGMA user_version=$MODEL_VAULT_SCHEMA") }
    }

    // Schema 6 already has a vault. Authenticate it before using it for any other credential.
    private fun migrateAdditionalSecrets() = transaction {
        sealExisting("mcp")
        val token = query("SELECT token FROM device WHERE singleton=1") { it.getString(1) }.single()
        if (token.isNotEmpty()) {
            check(validUuid(token))
            change("UPDATE device SET token=? WHERE singleton=1", vault.seal(providerVaultAad("pair", serverId), token))
        }
        createStatement().use { it.execute("PRAGMA user_version=$EXTENDED_VAULT_SCHEMA") }
    }

    private fun migrateGeneratedMedia() = transaction {
        createGeneratedMediaTables()
        createStatement().use { it.execute("PRAGMA user_version=$GENERATED_MEDIA_SCHEMA") }
    }

    private fun migrateGroupReplica() = transaction {
        ServerGroupReplica.install(this)
        createStatement().use { it.execute("PRAGMA user_version=$GROUP_REPLICA_SCHEMA") }
    }

    private fun migratePortraits() = transaction {
        installPortraitStorage()
        createStatement().use { it.execute("PRAGMA user_version=$PORTRAIT_SCHEMA") }
    }

    // The existing sealed device credential stays the sole management identity. Adding an
    // independent client must never reset or duplicate that credential, including on upgrade.
    private fun installClientRegistry() = transaction {
        createStatement().use { sql ->
            sql.execute("""CREATE TABLE client_grants(id TEXT PRIMARY KEY NOT NULL, key_hash TEXT NOT NULL UNIQUE,
                record TEXT) WITHOUT ROWID""")
            // Verify the original pairing before advancing its storage version. No claim or
            // outstanding challenge survives this process. Runs keep only their originating id.
            val token = query("SELECT token FROM device WHERE singleton=1") { it.getString(1) }.single()
            if (token.isNotEmpty()) check(validUuid(vault.open(providerVaultAad("pair", serverId), token)))
            sql.execute("""CREATE TABLE client_runs(owner TEXT NOT NULL, id TEXT NOT NULL,
                client TEXT NOT NULL REFERENCES client_grants(id), PRIMARY KEY(owner,id),
                FOREIGN KEY(owner,id) REFERENCES runs(owner,id) ON DELETE CASCADE) WITHOUT ROWID""")
            sql.execute("PRAGMA user_version=$CLIENT_SCHEMA")
        }
    }

    // Keep each revoked SSH login retired even if a later application uses a new signing key.
    // Schema 11 LAN grants have no login. Do not rewrite their ciphertext or the management row.
    private fun reserveClientLogins() = transaction {
        createStatement().use { sql ->
            sql.execute("ALTER TABLE client_grants ADD COLUMN login_hash TEXT")
            sql.execute("CREATE UNIQUE INDEX client_login_key ON client_grants(login_hash) WHERE login_hash IS NOT NULL")
        }
        val records = query("SELECT id,record FROM client_grants WHERE record IS NOT NULL") { it.getString(1) to it.getString(2) }
        for ((id, sealed) in records) {
            val body = vault.open(providerVaultAad("client", serverId, id), sealed)
            val record = HostWire.json.decodeFromString<com.henry.dalapp.host.RegisteredClient>(body)
            check(record.grant.id == id)
            val login = record.login ?: continue
            change("UPDATE client_grants SET login_hash=? WHERE id=?", com.henry.dalapp.host.contentDigest(login.publicKey), id)
        }
        createStatement().use { it.execute("PRAGMA user_version=$CLIENT_LOGIN_SCHEMA") }
    }

    /**
     * Folders stay where they are. A record names one, and each grant names one live assistant.
     * tool_dirs: the record's ordered tool folders as a JSON string array, owned by the project row
     * and deleted with it; the folders themselves are never touched. Commands read it when they start.
     */
    private fun installProjects() = transaction {
        createStatement().use { sql ->
            sql.execute("""CREATE TABLE projects(id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL,
                path TEXT NOT NULL UNIQUE, revision INTEGER NOT NULL CHECK(revision>0),
                tool_dirs TEXT NOT NULL) WITHOUT ROWID""")
            sql.execute("""CREATE TABLE project_grants(project TEXT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                owner TEXT NOT NULL REFERENCES assistants(id), PRIMARY KEY(project,owner)) WITHOUT ROWID""")
            sql.execute("CREATE INDEX project_grant_owner ON project_grants(owner)")
            // Phone assistants are not rows here; the pairing authenticates them. Re-pairing is a reinstall.
            sql.execute("""CREATE TABLE project_phone_grants(project TEXT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                assistant TEXT NOT NULL, PRIMARY KEY(project,assistant)) WITHOUT ROWID""")
            installFamilyLinks(sql)
            sql.execute("PRAGMA user_version=$SCHEMA")
        }
    }

    /**
     * Family delegation links, in the same unshipped schema step as projects.
     * family_links: issuer side, one sealed key record per link; removed with the link.
     * remote_handoffs: issuer side, a dispatched handoff whose result is still outstanding; the row
     * is deleted in the transaction that records the result on the receipt, or with its link/owner.
     * link_runs: target side, the link that admitted a run; the idempotency key is (client, id).
     */
    private fun installFamilyLinks(sql: java.sql.Statement) {
        sql.execute("CREATE TABLE family_links(id TEXT PRIMARY KEY NOT NULL, record TEXT NOT NULL) WITHOUT ROWID")
        sql.execute("""CREATE TABLE remote_handoffs(owner TEXT NOT NULL, id TEXT NOT NULL,
            link TEXT NOT NULL REFERENCES family_links(id), target TEXT NOT NULL, state TEXT NOT NULL,
            PRIMARY KEY(owner,id)) WITHOUT ROWID""")
        sql.execute("CREATE INDEX remote_handoff_link ON remote_handoffs(link)")
        sql.execute("""CREATE TABLE link_runs(owner TEXT NOT NULL, id TEXT NOT NULL,
            client TEXT NOT NULL REFERENCES client_grants(id), PRIMARY KEY(owner,id), UNIQUE(client,id),
            FOREIGN KEY(owner,id) REFERENCES runs(owner,id) ON DELETE CASCADE) WITHOUT ROWID""")
    }

    @Synchronized fun projects(): List<HostProject> {
        val grants = db.query("SELECT project,owner FROM project_grants ORDER BY owner") { it.getString(1) to it.getString(2) }
            .groupBy({ it.first }, { it.second })
        val phone = db.query("SELECT project,assistant FROM project_phone_grants ORDER BY assistant") { it.getString(1) to it.getString(2) }
            .groupBy({ it.first }, { it.second })
        return db.query("SELECT id,name,path,revision,tool_dirs FROM projects ORDER BY name,id") { row ->
            val id = row.getString(1)
            HostProject(id, row.getString(2), row.getString(3), grants[id].orEmpty(), phone[id].orEmpty(), row.getLong(4),
                HostWire.json.decodeFromString<List<String>>(row.getString(5)))
        }
    }

    @Synchronized fun project(id: String): HostProject? = projects().singleOrNull { it.id == id }

    /** Returns false if the record changed or disappeared since [expected] was read. */
    fun saveProject(expected: HostProject?, next: HostProject): Boolean = writeHistory {
        val live = query("SELECT id FROM assistants WHERE profile IS NOT NULL") { it.getString(1) }.toSet()
        require(next.assistants.all { it in live })
        val tools = HostWire.json.encodeToString<List<String>>(next.toolDirs)
        if (expected == null) {
            require(next.revision == 1L)
            change("INSERT INTO projects VALUES (?,?,?,1,?)", next.id, next.name, next.path, tools)
        } else {
            require(next.id == expected.id && next.path == expected.path && next.revision == expected.revision + 1)
            if (update("UPDATE projects SET name=?,revision=?,tool_dirs=? WHERE id=? AND revision=?",
                    next.name, next.revision, tools, next.id, expected.revision) != 1) return@writeHistory false
            update("DELETE FROM project_grants WHERE project=?", next.id)
            update("DELETE FROM project_phone_grants WHERE project=?", next.id)
        }
        for (owner in next.assistants) change("INSERT INTO project_grants VALUES (?,?)", next.id, owner)
        for (assistant in next.phoneAssistants) change("INSERT INTO project_phone_grants VALUES (?,?)", next.id, assistant)
        true
    }

    fun removeProject(id: String, revision: Long): Boolean = writeHistory {
        update("DELETE FROM projects WHERE id=? AND revision=?", id, revision) == 1
    }

    @Synchronized fun projectGranted(id: String, owner: String, path: String): Boolean = db.query(
        "SELECT 1 FROM projects JOIN project_grants ON project=id WHERE id=? AND owner=? AND path=?", id, owner, path,
    ) { true }.isNotEmpty()

    /** The registered folder, only while [assistant] on the paired phone is granted it. */
    @Synchronized fun phoneProjectPath(id: String, assistant: String): String? = db.query(
        "SELECT path FROM projects JOIN project_phone_grants ON project=id WHERE id=? AND assistant=?", id, assistant,
    ) { it.getString(1) }.singleOrNull()

    fun clientRegistry() = ServerClientRegistry(this, vault, serverId)
    fun familyLinkStore() = ServerFamilyLinkStore(this, vault, serverId)

    private fun Connection.sealExisting(kind: String) {
        val rows = query("SELECT id,revision,payload FROM sharing WHERE kind=?", kind) {
            Triple(it.getString(1), it.getLong(2), it.getString(3))
        }
        for ((id, revision, payload) in rows) {
            change("UPDATE sharing SET payload=? WHERE kind=? AND id=? AND revision=?",
                vault.seal(providerVaultAad(kind, serverId, id, revision), payload.orEmpty()), kind, id, revision)
        }
    }

    @Synchronized fun config(): ServerConfig = db.query("SELECT * FROM device WHERE singleton=1") { row ->
        val token = row.getString("token").let { if (it.isEmpty()) "" else vault.open(providerVaultAad("pair", serverId), it) }
        ServerConfig(row.getString("id"), token, row.getString("user"), row.getLong("user_revision"),
            revisions("sync"), revisions("skill"), revisions("mcp"), revisions("service"),
            revisions<HostCompaction>(HOST_COMPACTION_POLICY)[GLOBAL_POLICY] ?: Revision(0, null),
            revisions<HostDefaultModel>(HOST_DEFAULT_MODEL)[GLOBAL_POLICY] ?: Revision(0, null))
    }.single().also { check(validUuid(it.serverId) && (it.token.isEmpty() || validUuid(it.token))) }

    private inline fun <reified T : Any> revisions(kind: String) = db.query(
        "SELECT id,revision,payload FROM sharing WHERE kind=? ORDER BY id", kind,
    ) { row ->
        val id = row.getString(1)
        val revision = row.getLong(2)
        val payload = row.getString(3)
        val plaintext = if (isVaultRecord(kind)) {
            vault.open(providerVaultAad(kind, serverId, id, revision), payload ?: throw ProviderStorageKeyUnavailable())
                .takeIf { it.isNotEmpty() } // Authenticated revocations have an empty body.
        } else payload
        val item = plaintext?.let { HostWire.json.decodeFromString<T>(it) }
        id to Revision(revision, item)
    }.toMap()

    @Synchronized fun replica() = revisions<ReplicaState>("memory")["shared"] ?: Revision<ReplicaState>(0, null)

    @Synchronized fun pair(token: String) {
        vault.checkKeyFile()
        db.change("UPDATE device SET token=? WHERE singleton=1 AND token=''", vault.seal(providerVaultAad("pair", serverId), token))
    }
    /** Preserve the computer's assistants, conversations and local project permissions. A new
     * pairing starts its own revision space and cannot inherit a phone assistant's file access. */
    fun unpair() = transaction {
        update("DELETE FROM sharing")
        update("UPDATE projects SET revision=revision+1 WHERE id IN (SELECT project FROM project_phone_grants)")
        update("DELETE FROM project_phone_grants")
        change("UPDATE device SET token='',user='',user_revision=0 WHERE singleton=1 AND token<>''")
    }

    @Synchronized fun user(text: String, revision: Long) = db.change(
        "UPDATE device SET user=?,user_revision=? WHERE singleton=1 AND user_revision<?", text, revision, revision)

    fun share(kind: String, id: String, revision: Long, payload: String?, changedModels: Set<String>) = transaction {
        val stored = if (isVaultRecord(kind)) {
            vault.checkKeyFile()
            vault.seal(providerVaultAad(kind, serverId, id, revision), payload.orEmpty())
        } else payload
        change("""INSERT INTO sharing VALUES (?,?,?,?) ON CONFLICT(kind,id) DO UPDATE SET
            revision=excluded.revision,payload=excluded.payload WHERE sharing.revision<excluded.revision""", kind, id, revision, stored)
        if (changedModels.isNotEmpty()) for (assistant in assistants()) {
            if (assistant.modelId in changedModels) for (task in tasks(assistant.id)) {
                if (task.dueAt != null) replaceTask(assistant.id, task, task.pause())
            }
        }
    }

    @Synchronized fun assistants() = db.query("SELECT id,profile FROM assistants WHERE profile IS NOT NULL ORDER BY id") { row ->
        HostWire.json.decodeFromString<HostAssistant>(row.getString(2)).also { profile ->
            check(validUuid(profile.id) && profile.id == row.getString(1) && profile.active == null)
        }
    }

    @Synchronized fun retired() = db.query("SELECT id FROM assistants WHERE profile IS NULL") { it.getString(1) }
    @Synchronized fun create(profile: HostAssistant): Boolean {
        require(profile.expression.valid() && profile.expression.portraits.isEmpty())
        return db.update("INSERT INTO assistants VALUES (?,?) ON CONFLICT(id) DO NOTHING",
            profile.id, HostWire.json.encodeToString(profile)) == 1
    }

    private fun Connection.assistantProfile(owner: String): HostAssistant? =
        query("SELECT profile FROM assistants WHERE id=? AND profile IS NOT NULL", owner) {
            HostWire.json.decodeFromString<HostAssistant>(it.getString(1))
        }.singleOrNull()

    @Synchronized fun currentProfile(owner: String): HostAssistant? = db.assistantProfile(owner)

    /** No workspace, history or global-by-digest fallback: only current owner references are readable. */
    @Synchronized fun readPortrait(owner: String, ref: PortraitRef): ByteArray {
        if (!ref.valid() || db.assistantProfile(owner)?.expression?.portraits?.contains(ref) != true) {
            throw IOException("Friend portrait unavailable")
        }
        return db.portraitBytes(owner, ref)
    }

    fun edit(profile: HostAssistant, portraits: Map<PortraitRef, ByteArray>? = null) = transaction {
        require(profile.expression.valid())
        val previous = checkNotNull(assistantProfile(profile.id))
        val retained = previous.expression.portraits
        if (portraits == null) check(profile.expression.portraits == retained)
        else replacePortraits(profile.id, retained, profile.expression.portraits, portraits)
        change("UPDATE assistants SET profile=? WHERE id=? AND profile IS NOT NULL", HostWire.json.encodeToString(profile), profile.id)
        if (previous.modelId != profile.modelId || previous.mode != profile.mode) {
            for (task in tasks(profile.id)) replaceTask(profile.id, task, task.pause().copy(mode = task.confirmedFor(profile).mode))
        }
    }

    @Synchronized fun delegatedWorkActive(owner: String) = db.query(
        "SELECT 1 FROM runs WHERE sender=? AND active=1 LIMIT 1", owner,
    ) { true }.isNotEmpty()

    fun retire(id: String) = transaction {
        change("""UPDATE assistants SET profile=NULL WHERE id=? AND profile IS NOT NULL
            AND NOT EXISTS(SELECT 1 FROM runs WHERE owner=? AND active=1)""", id, id)
        update("DELETE FROM friend_portrait WHERE owner=?", id)
        update("DELETE FROM tasks WHERE owner=?", id)
        update("DELETE FROM remote_handoffs WHERE owner=?", id)
        update("DELETE FROM messages WHERE owner=?", id)
        ServerGroupReplica.revokeAll(this, com.henry.dalapp.host.HostedId(serverId, id))
        update("DELETE FROM group_work WHERE owner=?", id)
        update("DELETE FROM chat_history_operation WHERE owner=?", id)
        update("DELETE FROM chat_history_epoch WHERE owner=?", id)
        update("UPDATE projects SET revision=revision+1 WHERE id IN (SELECT project FROM project_grants WHERE owner=?)", id)
        update("DELETE FROM project_grants WHERE owner=?", id)
    }

    @Synchronized fun activeRuns() = db.query("SELECT owner,state FROM runs WHERE active=1") {
        it.getString(1) to HostWire.json.decodeFromString<HostRun>(it.getString(2))
    }

    @Synchronized fun runState(owner: String, id: String) = db.query(
        "SELECT state FROM runs WHERE owner=? AND id=?", owner, id,
    ) { HostWire.json.decodeFromString<HostRun>(it.getString(1)) }.singleOrNull()

    @Synchronized fun hasHistoryOperation(owner: String, id: String) = db.historyOperation(owner, id) != null

    // Only send retries need the original question for idempotency checks.
    @Synchronized fun run(owner: String, id: String) = db.query("""SELECT r.state,m.body FROM runs r JOIN messages m
        ON m.owner=r.owner AND m.id=r.question WHERE r.owner=? AND r.id=?""", owner, id) {
        StoredRun(HostWire.json.decodeFromString(it.getString(1)), HostWire.json.decodeFromString(it.getString(2)))
    }.singleOrNull()

    @Synchronized fun message(owner: String, id: String, journal: String) = db.query(
        "SELECT body FROM messages WHERE owner=? AND id=? AND journal=?", owner, id, journal,
    ) { HostWire.json.decodeFromString<AgentMessage>(it.getString(1)) }.singleOrNull()

    @Synchronized fun runClient(owner: String, id: String): String? = db.query(
        "SELECT client FROM client_runs WHERE owner=? AND id=?", owner, id,
    ) { it.getString(1) }.singleOrNull()

    /** Target side: the delegation link that admitted this run, if any. */
    @Synchronized fun linkRunClient(owner: String, id: String): String? = db.query(
        "SELECT client FROM link_runs WHERE owner=? AND id=?", owner, id,
    ) { it.getString(1) }.singleOrNull()

    /** Target side: a link's run id names one assistant's run on this host, never two. */
    @Synchronized fun linkRunOwner(client: String, id: String): String? = db.query(
        "SELECT owner FROM link_runs WHERE client=? AND id=?", client, id,
    ) { it.getString(1) }.singleOrNull()

    fun begin(owner: String, question: AgentMessage, run: HostRun, task: HostTask? = null, sender: String? = null,
              incoming: List<HostAttachmentRef> = emptyList(), history: HistoryOperation? = null,
              continuation: ReplyContinuation? = null, client: String? = null, linkClient: String? = null) = transaction {
        check(run.groupId.isEmpty() && (task?.id ?: "") == run.taskId)
        val source = question.delegationSource
        check(run.issuer == source?.assistantName.orEmpty())
        check(source == null || (task == null && source.delegationId == run.id))
        // Only a reserved peer has a return channel. Never create one from incoming metadata.
        check(sender == source?.takeIf { it.device == com.henry.dalapp.agent.DelegationDevice.SERVER }?.assistantId)
        // Only an authenticated delegation link admits a HOST source, and it never carries files.
        check((linkClient != null) == (source?.device == com.henry.dalapp.agent.DelegationDevice.HOST))
        check(linkClient == null || client == null && incoming.isEmpty())
        if (task != null) {
            val due = checkNotNull(task.dueAt)
            check(run.startedAt >= due)
            val next = task.nextAt?.let { if (it <= run.startedAt) task.timing.nextAfter(run.startedAt) else it }
            replaceTask(owner, task, task.copy(nextAt = next, manualAt = null, revision = task.revision + 1))
        }
        // History actions keep their original question anchor; only an ordinary admission appends input.
        if (history != null) {
            check(run.journal.isEmpty() && incoming.isEmpty() && task == null && sender == null && source == null)
            check(question.id == history.target && historyEpoch(owner) == history.epoch && historyTail(owner) == history.tail)
            when (history.action) {
                HostHistoryActions.REGENERATE, HostHistoryActions.RESUBMIT -> {
                    check(continuation == null)
                    val original = checkNotNull(message(owner, question.id, ""))
                    check(original.role == MessageRole.USER && original.delegationSource == null)
                    beginRegeneration(owner, run.id, history)
                    if (history.action == HostHistoryActions.RESUBMIT && original.content != question.content) {
                        stageEditedQuestion(owner, run.id, question)
                    }
                    preQuestionSummary(owner, question.id)?.let { append(owner, it, versionJournal(run.id)) }
                }
                HostHistoryActions.CONTINUE -> consumeContinuation(owner, run.id, history, checkNotNull(continuation))
                else -> error("Not a history run")
            }
            recordHistoryOperation(owner, run.id, history)
        } else {
            check(continuation == null)
            if (run.journal.isEmpty()) {
                for (result in undeliveredHandoffs(owner)) append(owner, delegationResultMessage(result), "")
            }
            append(owner, question, run.journal)
        }
        change("INSERT INTO runs VALUES (?,?,?,?,1,?)", owner, run.id, question.id, HostWire.json.encodeToString(run), sender)
        if (client != null) {
            check(history == null && run.isOrdinaryPrivateReply)
            change("""INSERT INTO client_runs SELECT ?,?,id FROM client_grants
                WHERE id=? AND record IS NOT NULL""", owner, run.id, client)
        }
        if (linkClient != null) {
            change("""INSERT INTO link_runs SELECT ?,?,id FROM client_grants
                WHERE id=? AND record IS NOT NULL""", owner, run.id, linkClient)
        }
        if (history == null) commitIncoming(owner, run.id, question, incoming, client)
    }

    /** A maintenance run uses an existing history row for the FK; it adds no fake question. */
    fun beginCompaction(owner: String, anchor: String, run: HostRun) = transaction {
        check(run.compacting && run.journal.isEmpty() && run.issuer.isEmpty())
        change("INSERT INTO runs VALUES (?,?,?,?,1,NULL)", owner, run.id, anchor, HostWire.json.encodeToString(run))
    }

    private var nextGroupReplicaSweep = 0L

    @Synchronized fun sweepGroupReplica(now: Long) {
        if (now < nextGroupReplicaSweep) return
        ServerGroupReplica.sweep(db, now)
        nextGroupReplicaSweep = now + 60 * 60 * 1000
    }

    fun syncGroupReplica(owner: String, req: com.henry.dalapp.host.HostRequest, now: Long = System.currentTimeMillis()): com.henry.dalapp.host.HostReply {
        var result: com.henry.dalapp.host.HostGroupReplicaCursor? = null
        return try {
            transaction { result = ServerGroupReplica.request(this, com.henry.dalapp.host.HostedId(serverId, owner), req, now) }
            com.henry.dalapp.host.HostReply(true, groupReplicaCursor = checkNotNull(result))
        } catch (e: GroupReplicaRejected) {
            ServerEngine.error(e.reason)
        }
    }

    @Synchronized fun authorizedGroup(owner: String, ref: com.henry.dalapp.host.HostGroupRef, now: Long = System.currentTimeMillis()): com.henry.dalapp.agent.GroupThread? =
        ServerGroupReplica.read(db, com.henry.dalapp.host.HostedId(serverId, owner), ref, now)

    @Synchronized fun groupGuestsCurrent(owner: String, ref: com.henry.dalapp.host.HostGroupRef,
                                        guests: List<com.henry.dalapp.agent.GroupMember>): Boolean =
        ServerGroupReplica.canUseGuests(db, com.henry.dalapp.host.HostedId(serverId, owner), ref, guests, System.currentTimeMillis())

    fun authorizedGroups(owner: String): List<com.henry.dalapp.agent.GroupThread> = authorizedGroups(owner, System.currentTimeMillis())

    @Synchronized fun authorizedGroups(owner: String, now: Long): List<com.henry.dalapp.agent.GroupThread> =
        ServerGroupReplica.groups(db, com.henry.dalapp.host.HostedId(serverId, owner), now)

    @Synchronized fun groupReplicaConfirmedAt(owner: String, group: String, now: Long = System.currentTimeMillis()): Long? =
        ServerGroupReplica.confirmedAt(db, com.henry.dalapp.host.HostedId(serverId, owner), group, now)

    fun beginGroupCompaction(owner: String, ref: com.henry.dalapp.host.HostGroupRef, run: HostRun, anchor: String, digest: String): Unit = transaction {
        val thread = ServerGroupReplica.read(this, com.henry.dalapp.host.HostedId(serverId, owner), ref, System.currentTimeMillis())
        check(run.isGroup && run.compacting && run.groupId == ref.groupId)
        if (thread?.events?.lastOrNull()?.id != anchor || !ServerGroupReplica.isCurrent(this, ref))
            throw GroupReplicaRejected("STALE_GROUP_HISTORY")
        // runs uses a cascading question foreign key; this anchor is not replayed as a user message.
        val row = AgentMessage(id = GROUP_COMPACTION_ANCHOR + run.id, role = MessageRole.USER, content = "")
        append(owner, row, run.journal)
        change("INSERT INTO runs VALUES (?,?,?,?,1,NULL)", owner, run.id, row.id, HostWire.json.encodeToString(run))
        change("INSERT INTO group_work(owner,id,group_id,anchor,digest) VALUES (?,?,?,?,?)", owner, run.id, ref.groupId, anchor, digest)
    }

    fun beginGroup(owner: String, question: AgentMessage, run: HostRun, anchor: String, digest: String,
                   incoming: List<HostAttachmentRef> = emptyList(), ref: com.henry.dalapp.host.HostGroupRef? = null,
                   prelude: List<AgentMessage> = emptyList()) = transaction {
        if (ref != null && (run.groupId != ref.groupId || !ServerGroupReplica.canRead(this,
                com.henry.dalapp.host.HostedId(serverId, owner), ref, System.currentTimeMillis()))) {
            throw GroupReplicaRejected("STALE_GROUP_HISTORY")
        }
        check(run.isGroup && run.taskId.isEmpty() && run.issuer.isEmpty() && run.groupOutput == null)
        check(question.role == MessageRole.USER && question.attachments == incoming.map { it.attachment() })
        append(owner, question, run.journal)
        prelude.forEach { append(owner, it, run.journal) }
        change("INSERT INTO runs VALUES (?,?,?,?,1,NULL)", owner, run.id, question.id, HostWire.json.encodeToString(run))
        change("INSERT INTO group_work(owner,id,group_id,anchor,digest) VALUES (?,?,?,?,?)", owner, run.id, run.groupId, anchor, digest)
        commitIncoming(owner, run.id, question, incoming)
    }

    private fun Connection.commitIncoming(owner: String, run: String, message: AgentMessage, refs: List<HostAttachmentRef>, client: String? = null) {
        if (refs.isEmpty()) return
        require(message.attachments == refs.map { it.attachment() })
        checkNotNull(uploads.withCompleted(owner, run, refs, client) { staged ->
            for ((file, ref) in staged.zip(refs)) {
                change("INSERT INTO generated_media(owner,id,run_id,receipt,descriptor,size,digest) VALUES(?,?,?,?,?,?,?)",
                    owner, ref.id, run, message.id, ref.attachment().mediaDescriptor, ref.size, ref.sha256)
                val digest = MessageDigest.getInstance("SHA-256")
                Files.newInputStream(Path.of(file.localPath), NOFOLLOW_LINKS).use { input ->
                    var offset = 0L
                    while (offset < ref.size) {
                        val count = minOf(HostFileChunk.BYTES.toLong(), ref.size - offset).toInt()
                        val data = input.readNBytes(count)
                        check(data.size == count)
                        digest.update(data)
                        change("INSERT INTO generated_media_block VALUES(?,?,?,?)", owner, ref.id, offset, data)
                        offset += count
                    }
                    check(input.read() == -1)
                }
                check(Base64.getEncoder().encodeToString(digest.digest()) == ref.sha256)
            }
        }) { "Upload unavailable" }
    }

    @Synchronized fun matchesIncoming(owner: String, run: String, message: AgentMessage, refs: List<HostAttachmentRef>): Boolean =
        refs.size <= com.henry.dalapp.host.HostUpload.MAX_FILES && message.attachments == refs.map { it.attachment() } && refs.all { ref ->
            db.query("SELECT digest FROM generated_media WHERE owner=? AND id=? AND run_id=? AND receipt=?",
                owner, ref.id, run, message.id) { it.getString(1) }.singleOrNull() == ref.sha256
        }

    /** Fence a possibly in-flight group send without keeping a transcript or inventing a turn. */
    fun fenceGroupSend(owner: String, id: String) = transaction {
        update("INSERT OR IGNORE INTO group_work(owner,id,group_id,anchor,digest) VALUES (?,?,NULL,NULL,NULL)", owner, id)
        check(query("SELECT group_id IS NULL FROM group_work WHERE owner=? AND id=?", owner, id) {
            it.getBoolean(1)
        }.single())
    }

    @Synchronized fun groupKey(owner: String, id: String) = db.query(
        "SELECT group_id,digest FROM group_work WHERE owner=? AND id=?", owner, id,
    ) { GroupRunKey(it.getString(1), it.getString(2)) }.singleOrNull()

    @Synchronized fun groupQuestionUsed(owner: String, question: String) = db.query(
        "SELECT 1 FROM messages WHERE owner=? AND id=?", owner, question,
    ) { true }.isNotEmpty()

    internal data class ProgressPage(val progress: GroupProgress?, val through: Long, val hasLater: Boolean)

    @Synchronized fun groupProgressPage(owner: String, run: HostRun, after: Long, tail: Long): ProgressPage {
        require(run.isGroup && run.sharesGroupProgress)
        var first: GroupProgress? = null
        var firstSequence = 0L
        db.prepareStatement("""SELECT seq,body FROM messages WHERE owner=? AND journal=? AND seq>? AND seq<=?
            AND json_extract(body,'$.role')=? ORDER BY seq""").use { statement ->
            statement.setString(1, owner)
            statement.setString(2, run.journal)
            statement.setLong(3, after)
            statement.setLong(4, tail)
            statement.setString(5, MessageRole.ASSISTANT.name)
            statement.executeQuery().use { rows ->
                while (rows.next()) {
                    val message = HostWire.json.decodeFromString<AgentMessage>(rows.getString(2))
                    val progress = message.groupProgress() ?: continue
                    if (first != null) return ProgressPage(first, firstSequence, hasLater = true)
                    first = progress
                    firstSequence = rows.getLong(1)
                }
            }
        }
        return ProgressPage(first, tail, hasLater = false)
    }

    @Synchronized fun groupAnchors(owner: String, group: String) = db.query(
        "SELECT anchor FROM group_work WHERE owner=? AND group_id=? ORDER BY rowid", owner, group,
    ) { it.getString(1) }

    fun groupWork(owner: String, group: String, excluding: String): List<GroupWork> = DriverManager.getConnection(url).use { read ->
        read.query("""SELECT w.id,w.anchor,m.body FROM group_work w JOIN messages m
            ON m.owner=w.owner AND m.journal=? || w.id
            WHERE w.owner=? AND w.group_id=? AND w.id<>? AND m.id NOT LIKE ? ORDER BY w.rowid,m.seq""",
            GROUP_JOURNAL_PREFIX, owner, group, excluding, "$GROUP_COMPACTION_ANCHOR%",
        ) { Triple(it.getString(1), it.getString(2), HostWire.json.decodeFromString<AgentMessage>(it.getString(3))) }
            .groupBy { it.first }.values.map { rows -> GroupWork(rows.first().second, rows.map { it.third }) }
    }

    fun deleteGroup(owner: String, group: String) = transaction {
        ServerGroupReplica.revoke(this, com.henry.dalapp.host.HostedId(serverId, owner), group)
        update("""DELETE FROM messages WHERE owner=? AND journal IN
            (SELECT ? || id FROM group_work WHERE owner=? AND group_id=?)""", owner, GROUP_JOURNAL_PREFIX, owner, group)
        // Removing the private question cascades to the run (including its returned output).
        update("UPDATE group_work SET group_id=NULL,anchor=NULL,digest=NULL WHERE owner=? AND group_id=?", owner, group)
    }

    /** Keep an approval's preview and capability ID in memory only. A restart invalidates both. */
    fun publish(owner: String, run: HostRun, messages: List<AgentMessage> = emptyList(), finished: Boolean = false,
        handoffId: String? = null, reviewedMedia: Set<String> = emptySet(), taskBaseline: String? = null) = transaction {
        if (taskBaseline != null) {
            check(finished && (run.status == SUCCEEDED || run.status == com.henry.dalapp.tasks.RunStatus.QUIET.name))
            val plan = checkNotNull(task(owner, run.taskId))
            check(plan.kind == com.henry.dalapp.tasks.TaskKind.CHECK)
            replaceTask(owner, plan, plan.copy(baseline = taskBaseline))
        }
        check(handoffId == null || messages.size == 1 && run.journal.isEmpty())
        val state = run.withoutApproval()
        change("UPDATE runs SET state=?, active=? WHERE owner=? AND id=? AND active=1",
            HostWire.json.encodeToString(state), if (finished) 0 else 1, owner, run.id)
        val regeneration = regenerationQuestion(owner, run.id)
        check(regeneration == null || handoffId == null)
        val journal = if (regeneration == null) run.journal else versionJournal(run.id)
        val continuing = historyOperation(owner, run.id)?.action == HostHistoryActions.CONTINUE
        for (row in messages) {
            append(owner, row, journal, handoffId)
            commitGeneratedMedia(owner, run, row)
        }
        if (reviewedMedia.isNotEmpty()) {
            val verification = messages.single()
            for (receipt in reviewedMedia) {
                val row = query("""SELECT m.body FROM messages m WHERE m.owner=? AND m.journal=? AND m.id=? AND EXISTS (
                    SELECT 1 FROM generated_media g WHERE g.owner=m.owner AND g.receipt=m.id AND (g.run_id=? OR (? AND
                        (m.journal<>'' OR m.seq > (SELECT q.seq FROM runs r JOIN messages q ON q.owner=r.owner AND q.id=r.question
                            WHERE r.owner=m.owner AND r.id=? AND q.journal='')))))""",
                    owner, journal, receipt, run.id, continuing, run.id) {
                    HostWire.json.decodeFromString<AgentMessage>(it.getString(1))
                }.single()
                val released = row.releaseMedia(verification)
                change("UPDATE messages SET body=? WHERE owner=? AND journal=? AND id=?",
                    HostWire.json.encodeToString(released), owner, journal, receipt)
            }
            if (journal.isEmpty()) bumpHistory(owner)
        }
        if (finished) {
            if (regeneration != null) finishRegeneration(owner, run.id, regeneration, run.status == SUCCEEDED)
            update("DELETE FROM generated_media WHERE owner=? AND run_id=? AND receipt IS NULL", owner, run.id)
            // The journal retains attachment names and the group key retains the retry digest, not the file bytes.
            if (run.isGroup) update("""DELETE FROM generated_media AS m
                WHERE m.owner=? AND m.run_id=? AND EXISTS ($GROUP_QUESTION_MEDIA)""", owner, run.id)
            // Only a peer admission records a sender. A phone-provided display name is never an owner.
            val sender = query("SELECT sender FROM runs WHERE owner=? AND id=?", owner, run.id) { it.getString(1) }.single()
            if (sender != null) returnHandoff(sender, run)
        }
    }

    /** A committed reservation is not evidence that its recipient ever started. */
    fun declineHandoff(owner: String, id: String, stopped: Boolean) = transaction {
        check(query("SELECT 1 FROM runs WHERE sender=? AND id=?", owner, id) { it.getInt(1) }.isEmpty())
        returnHandoff(owner, HostRun(id, if (stopped) ServerEngine.STOPPED else ServerEngine.FAILED,
            if (stopped) "委托已停止，接手好友未开始执行。" else "接手好友暂时无法接单，未开始执行。"))
    }

    internal fun Connection.returnHandoff(sender: String, run: HostRun) {
        val result = HostRun(run.id, run.status, run.detail.take(com.henry.dalapp.agent.MAX_DELEGATION_DETAIL))
        val returned = HostWire.json.encodeToJsonElement(HostRun.serializer(), result).jsonObject
        val dated = JsonObject(returned + ("returnedAt" to JsonPrimitive(System.currentTimeMillis())))
        change("UPDATE messages SET returned=? WHERE owner=? AND handoff=? AND returned IS NULL", dated.toString(), sender, run.id)
    }

    private fun Connection.append(owner: String, message: AgentMessage, journal: String, handoff: String? = null) = change(
        """INSERT INTO messages(owner,journal,seq,id,body,handoff) SELECT id,?,
            (SELECT coalesce(max(seq),0)+1 FROM messages WHERE owner=? AND journal=?), ?, ?, ?
            FROM assistants WHERE id=? AND profile IS NOT NULL""", journal, owner, journal, message.id,
        HostWire.json.encodeToString(message), handoff, owner)

    /** A returned result wins; otherwise the live peer run here, or the last state reported by a linked host. */
    @Synchronized fun handoffState(owner: String, target: String, id: String) = db.query(
        """SELECT coalesce(returned, (SELECT state FROM runs WHERE sender=? AND owner=? AND id=?),
                (SELECT state FROM remote_handoffs WHERE owner=? AND id=? AND target=?))
            FROM messages WHERE owner=? AND handoff=?""", owner, target, id, owner, id, target, owner, id,
    ) { row -> row.getString(1)?.let(::decodePeerState) }.singleOrNull()

    @Synchronized fun handoffReceipt(owner: String, id: String) = db.query(
        "SELECT body FROM messages WHERE owner=? AND handoff=? AND journal=''", owner, id,
    ) { HostWire.json.decodeFromString<AgentMessage>(it.getString(1)) }.singleOrNull()

    // The model needs the full transcript only on admission. A long read must not block other assistants' writes.
    fun history(owner: String, journal: String = ""): List<AgentMessage> = DriverManager.getConnection(url).use { read ->
        read.query("SELECT body FROM messages WHERE owner=? AND journal=? ORDER BY seq", owner, journal) {
            HostWire.json.decodeFromString<AgentMessage>(it.getString(1))
        }
    }

    /** Only the issuer's committed receipts can enter its transcript. No run means dispatch interrupted,
     * unless a linked host still owes the result. */
    private fun Connection.undeliveredHandoffs(owner: String) = query(
        """SELECT m.body,m.handoff,coalesce(m.returned,r.state) FROM messages m
            LEFT JOIN runs r ON r.sender=m.owner AND r.id=m.handoff
                AND r.owner=CASE WHEN m.handoff IS NOT NULL THEN json_extract(json_extract(m.body,'$.content'),'$.targetId') END
            WHERE m.owner=? AND m.journal='' AND m.handoff IS NOT NULL AND (m.returned IS NOT NULL OR (r.active IS NOT 1
                AND NOT EXISTS(SELECT 1 FROM remote_handoffs x WHERE x.owner=m.owner AND x.id=m.handoff)))
              AND NOT EXISTS(SELECT 1 FROM messages d WHERE d.owner=m.owner AND d.id=? || m.handoff)
            ORDER BY coalesce(json_extract(m.returned,'$.returnedAt'),json_extract(m.body,'$.createdAt')),m.seq""",
        owner, delegationResultId(""),
    ) { row ->
        HostWire.json.decodeFromString<AgentMessage>(row.getString(1)).peerResult(owner, row.getString(2),
            row.getString(3)?.let(::decodePeerState))
    }.filter { it.terminal }

    private val delegationJournalFilter get() = """FROM runs r JOIN messages q
        ON q.owner=r.owner AND q.id=r.question AND q.journal=r.id
        WHERE r.owner=? AND json_extract(r.state,'$.issuer')<>''"""
    private val delegationStart get() = "json_extract(r.state,'$.startedAt')"

    /** While holding the assistant lane. The cursor is stable across clock changes and equal millisecond starts. */
    @Synchronized fun nextDelegationStart(owner: String, now: Long): Long =
        maxOf(now, db.query("SELECT max($delegationStart) $delegationJournalFilter", owner) { it.getLong(1) }.single() + 1)

    @Synchronized fun delegationRunState(owner: String, id: String) = db.query(
        "SELECT r.state $delegationJournalFilter AND r.id=?", owner, id,
    ) { HostWire.json.decodeFromString<HostRun>(it.getString(1)) }.singleOrNull()

    @Synchronized fun delegationRuns(owner: String, after: Long?, before: Long?): DelegationRunPage {
        val (oldest, newest) = db.query("SELECT min($delegationStart),max($delegationStart) $delegationJournalFilter", owner) {
            it.getLong(1) to it.getLong(2)
        }.single()
        val forward = after != null
        val condition = if (forward) "$delegationStart>? ORDER BY $delegationStart" else "$delegationStart<? ORDER BY $delegationStart DESC"
        val rows = db.query("SELECT r.state $delegationJournalFilter AND $condition LIMIT 30", owner, after ?: before ?: Long.MAX_VALUE) {
            HostWire.json.decodeFromString<HostRun>(it.getString(1)).let { run -> run.copy(detail = run.detail.take(512)) }
        }.let { if (forward) it else it.asReversed() }
        return DelegationRunPage(rows, rows.firstOrNull()?.let { oldest < it.startedAt } == true,
            rows.lastOrNull()?.let { newest > it.startedAt } == true)
    }

    @Synchronized fun tail(owner: String, journal: String = ""): Long = db.query(
        "SELECT coalesce(max(seq),0) FROM messages WHERE owner=? AND journal=?", owner, journal,
    ) {
        it.getLong(1)
    }.single()

    /** Caller owns the assistant lane so the tail and its page refer to one committed state. */
    fun page(owner: String, after: Long?, before: Long?, tail: Long, journal: String = ""): MessagePage {
        val forward = after != null
        val condition = if (forward) "seq>? ORDER BY seq" else "seq<? ORDER BY seq DESC"
        val messages = ArrayList<AgentMessage>()
        var used = 0
        var first = 0L
        var last = 0L
        DriverManager.getConnection(url).use { read ->
            read.prepareStatement("SELECT seq,body FROM messages WHERE owner=? AND journal=? AND $condition LIMIT 64").use { query ->
                query.setString(1, owner)
                query.setString(2, journal)
                query.setLong(3, after ?: before ?: Long.MAX_VALUE)
                query.executeQuery().use { rows ->
                    while (rows.next()) {
                        val message = HostWire.json.decodeFromString<AgentMessage>(rows.getString(2)).forDisplay()
                        val size = HostWire.json.encodeToString(message).encodeToByteArray().size
                        if (messages.isNotEmpty() && used + size > PAGE_BYTES) break
                        used += size
                        val seq = rows.getLong(1)
                        if (messages.isEmpty() || !forward) first = seq
                        if (messages.isEmpty() || forward) last = seq
                        // One enormous tool output must not trap the cursor on the same page forever.
                        messages.add(if (size <= PAGE_BYTES) message else AgentMessage(id = message.id,
                            role = com.henry.dalapp.agent.MessageRole.NOTICE, createdAt = message.createdAt,
                            content = "这条消息太大，无法在手机上显示。原文仍保存在服务器。"))
                    }
                }
            }
        }
        if (!forward) messages.reverse()
        return MessagePage(messages, first, last, first > 1, last > 0 && last < tail)
    }

    @Synchronized fun tasks(owner: String) = db.query(
        "SELECT spec FROM tasks WHERE owner=? AND spec IS NOT NULL ORDER BY next_at IS NULL,next_at,id", owner,
    ) { HostWire.json.decodeFromString<HostTask>(it.getString(1)) }

    @Synchronized fun task(owner: String, id: String) = db.query(
        "SELECT spec FROM tasks WHERE owner=? AND id=? AND spec IS NOT NULL", owner, id,
    ) { HostWire.json.decodeFromString<HostTask>(it.getString(1)) }.singleOrNull()

    @Synchronized fun due(now: Long) = db.query(
        """SELECT owner,id FROM tasks WHERE next_at<=? OR json_extract(spec,'$.manualAt')<=?
            ORDER BY coalesce(json_extract(spec,'$.manualAt'),next_at),owner,id""", now, now,
    ) { it.getString(1) to it.getString(2) }

    @Synchronized fun recentTasks(owner: String) = db.query(
        """SELECT state FROM runs WHERE owner=? AND json_extract(state,'$.taskId')<>''
            ORDER BY json_extract(state,'$.startedAt') DESC LIMIT 30""", owner,
    ) { HostWire.json.decodeFromString<HostRun>(it.getString(1)).let { run -> run.copy(detail = run.detail.take(512)) } }

    @Synchronized fun createTask(owner: String, task: HostTask) = db.update(
        "INSERT INTO tasks(owner,id,spec) VALUES (?,?,?) ON CONFLICT(owner,id) DO NOTHING",
        owner, task.id, HostWire.json.encodeToString(task),
    ) == 1

    fun updateTask(owner: String, task: HostTask, next: HostTask?) = transaction {
        if (next == null) {
            // Leave only an ID tombstone. Deleting each journal's question cascades to its run.
            update("""DELETE FROM messages WHERE owner=? AND journal IN
                (SELECT id FROM runs WHERE owner=? AND json_extract(state,'$.taskId')=?)""", owner, owner, task.id)
        }
        replaceTask(owner, task, next)
    }

    private fun Connection.replaceTask(owner: String, old: HostTask, next: HostTask?) = change(
        "UPDATE tasks SET spec=? WHERE owner=? AND id=? AND json_extract(spec,'$.revision')=?",
        next?.let { HostWire.json.encodeToString(it) }, owner, old.id, old.revision,
    )

    private data class RosterHistory(
        val revision: Long,
        val previews: Map<String, com.henry.dalapp.agent.ChatPreview>,
        val tasks: Map<String, com.henry.dalapp.host.HostTaskReceipt>,
    )

    @Volatile private var rosterHistory: RosterHistory? = null

    // Query the single database writer's change counter without holding it across a history read.
    @Synchronized private fun rosterStorageRevision() = db.query("SELECT total_changes()") { it.getLong(1) }.single()

    fun rosterRecords(): Pair<Map<String, com.henry.dalapp.agent.ChatPreview>, Map<String, com.henry.dalapp.host.HostTaskReceipt>> {
        val revision = rosterStorageRevision()
        val records = rosterHistory?.takeIf { it.revision == revision } ?: readHistory {
            RosterHistory(revision, privateChatPreviews(), latestScheduledReceipts())
        }.also { rosterHistory = it }
        return records.previews to records.tasks
    }

    internal fun <T> readHistory(block: Connection.() -> T): T = DriverManager.getConnection(url).use { read ->
        read.autoCommit = false
        read.block()
    }

    @Synchronized internal fun <T> writeHistory(block: Connection.() -> T): T {
        var result: Result<T>? = null
        transaction { result = Result.success(block()) }
        return checkNotNull(result).getOrThrow()
    }

    @Synchronized private fun transaction(block: Connection.() -> Unit) {
        db.autoCommit = false
        try {
            db.block()
            db.commit()
        } catch (failure: Throwable) {
            try { db.rollback() } catch (rollback: Throwable) {
                failure.addSuppressed(rollback)
                db.close()
            }
            throw failure
        } finally {
            if (!db.isClosed) db.autoCommit = true
        }
    }

    /** Returned descriptors have no path; the active run is the only owner of staged bytes. */
    fun saveGeneratedMedia(owner: String, runId: String, name: String, mimeType: String, bytes: ByteArray,
        transcript: String = "",
    ): MessageAttachment {
        require(name.isNotBlank() && name.length <= 255 && name.none { it.isISOControl() || it == '/' || it == '\\' })
        require(transcript.length <= MAX_PROFILE && bytes.size.toLong() in 1L..MessageAttachment.MAX_BYTES)
        val kind = if (mimeType.startsWith("image/")) AttachmentKind.IMAGE else AttachmentKind.BINARY
        val media = MessageAttachment(name = name, mimeType = mimeType, kind = kind,
            localPath = "", sizeBytes = bytes.size.toLong(), transcript = transcript)
        require(media.hostedMediaExtension() != null && (kind != AttachmentKind.IMAGE || transcript.isEmpty()))
        return stageMedia(owner, runId, media, bytes)
    }

    fun saveGroupFile(owner: String, runId: String, name: String, mime: String, bytes: ByteArray): MessageAttachment {
        val file = MessageAttachment(name = name, mimeType = mime, localPath = "", sizeBytes = bytes.size.toLong())
        require(file.isGroupFileSnapshot())
        return stageMedia(owner, runId, file, bytes)
    }

    private fun stageMedia(owner: String, runId: String, media: MessageAttachment, bytes: ByteArray): MessageAttachment {
        require(validUuid(owner) && validUuid(runId))
        val digest = mediaDigest(bytes)
        transaction {
            if (media.isGroupFileSnapshot()) check(groupKey(owner, runId)?.groupId != null)
            change("""INSERT INTO generated_media(owner,id,run_id,descriptor,size,digest)
                SELECT owner,?,id,?,?,? FROM runs WHERE owner=? AND id=? AND active=1""",
                media.id, media.mediaDescriptor, media.sizeBytes, digest, owner, runId)
            val chunkBytes = HostFileChunk.BYTES
            for (start in bytes.indices step chunkBytes) {
                change("INSERT INTO generated_media_block VALUES (?,?,?,?)", owner, media.id, start.toLong(),
                    bytes.copyOfRange(start, minOf(bytes.size, start + chunkBytes)))
            }
        }
        return media
    }

    /** Only a descriptor from the owner's committed history can be used as a reference. */
    fun readGeneratedMedia(owner: String, attachment: MessageAttachment, groupRunId: String = ""): ByteArray {
        require(attachment.localPath.isEmpty() && validUuid(owner) && validUuid(attachment.id))
        if (attachment.sizeBytes !in 1L..MessageAttachment.MAX_BYTES) throw IOException("Media unavailable")
        val bytes = ByteArray(attachment.sizeBytes.toInt())
        var written = 0
        var digest: String? = null
        DriverManager.getConnection(url).use { read ->
            read.query("""SELECT b.start,b.data,m.digest FROM generated_media m JOIN generated_media_block b
                ON b.owner=m.owner AND b.media_id=m.id WHERE m.owner=? AND m.id=? AND m.receipt IS NOT NULL
                AND m.descriptor=? AND $VISIBLE_TURN_MEDIA ORDER BY b.start""",
                owner, attachment.id, attachment.mediaDescriptor, groupRunId) { row ->
                val data = row.getBytes(2)
                if (row.getLong(1) != written.toLong() || data.isEmpty() || data.size > bytes.size - written) {
                    throw IOException("Media unavailable")
                }
                if (written == 0) digest = row.getString(3)
                data.copyInto(bytes, destinationOffset = written)
                written += data.size
            }
        }
        if (written != bytes.size || mediaDigest(bytes) != digest) throw IOException("Media unavailable")
        return bytes
    }

    @Synchronized fun generatedMediaChunk(owner: String, request: HostFileRequest): HostFileChunk? {
        val id = request.attachmentId ?: return null
        if (!validUuid(owner) || !validUuid(id) || request.receiptId.isNotEmpty() || request.index != -1 ||
            request.taskRunId.isNotEmpty() || request.offset < 0 || request.offset % HostFileChunk.BYTES != 0L) return null
        if (request.groupRunId.isNotEmpty() && !validUuid(request.groupRunId)) return null
        val handoff = request.handoff
        if (handoff != null && (request.groupRunId.isNotEmpty() || db.handoffImages(owner, handoff).none { it.id == id })) return null
        // Ordinary downloads cannot select a delegated journal, even through the recipient's own lane.
        val mediaOwner = handoff?.targetId ?: owner
        return db.query("""SELECT m.size,b.data,m.digest,r.state,t.body FROM generated_media m
            JOIN generated_media_block b ON b.owner=m.owner AND b.media_id=m.id
            JOIN runs source ON source.owner=m.owner AND source.id=m.run_id
            LEFT JOIN group_work g ON g.owner=m.owner AND g.id=m.run_id
            LEFT JOIN runs r ON r.owner=g.owner AND r.id=g.id
            JOIN messages t ON t.owner=m.owner AND t.id=m.receipt
            WHERE m.owner=? AND m.id=? AND m.receipt IS NOT NULL AND b.start=?
            AND CASE WHEN json_extract(source.state,'$.issuer')<>'' THEN source.id ELSE '' END=?
            AND NOT EXISTS (SELECT 1 FROM json_each(t.body,'$.attachments') a WHERE json_extract(a.value,'$.awaitingReview')=1)
            AND coalesce(g.id,'')=? AND (g.id IS NULL OR (r.active=0 AND m.receipt<>r.question))""",
            mediaOwner, id, request.offset, handoff?.runId.orEmpty(), request.groupRunId) {
            if (request.groupRunId.isNotEmpty()) {
                val run = HostWire.json.decodeFromString<HostRun>(it.getString(4))
                val receipt = HostWire.json.decodeFromString<AgentMessage>(it.getString(5))
                if (!withRecoverableMedia(owner, run).allowsGroupDownload(receipt, id)) return@query null
            }
            HostFileChunk(request.offset, it.getLong(1), Base64.getEncoder().encodeToString(it.getBytes(2)),
                if (request.offset == 0L) it.getString(3) else null)
        }.singleOrNull()
    }

    @Synchronized fun readTurnAttachment(owner: String, file: MessageAttachment, offset: Long, size: Int,
                                        groupRunId: String = ""): ByteArray? {
        if (!validUuid(owner) || !validUuid(file.id) || file.localPath.isNotEmpty() ||
            file.sizeBytes !in 1L..MessageAttachment.MAX_BYTES || offset !in 0..file.sizeBytes ||
            size !in 0..HostFileChunk.BYTES || size.toLong() > file.sizeBytes - offset) return null
        val data = ByteArray(size)
        var copied = 0
        while (copied < size) {
            val start = offset + copied
            val block = start - start % HostFileChunk.BYTES
            val skip = (start - block).toInt()
            val count = minOf(HostFileChunk.BYTES - skip, size - copied)
            val bytes = db.query("""SELECT substr(b.data,?,?) FROM generated_media m JOIN generated_media_block b
                ON b.owner=m.owner AND b.media_id=m.id WHERE m.owner=? AND m.id=? AND m.receipt IS NOT NULL
                AND m.descriptor=? AND b.start=? AND $VISIBLE_TURN_MEDIA""",
                skip + 1, count, owner, file.id, file.mediaDescriptor, block, groupRunId) {
                it.getBytes(1)
            }.singleOrNull() ?: return null
            if (bytes.size != count) return null
            bytes.copyInto(data, copied)
            copied += count
        }
        return data
    }

    private fun Connection.commitGeneratedMedia(owner: String, run: HostRun, message: AgentMessage) {
        check(!run.isGroup || !message.privateToTurn)
        if (message.expression != null) {
            check(message.validExpression() && !message.isStreaming && !message.isError && !message.privateToTurn &&
                message.attachments.validGroupMedia())
        }
        if (message.role != MessageRole.TOOL && message.role != MessageRole.ASSISTANT) return
        if (run.issuer.isNotEmpty() && message.privateToTurn) return
        for (attachment in message.attachments) {
            if (attachment.localPath.isNotEmpty()) continue
            if (attachment.hostedMediaExtension() == null) {
                if (!run.isGroup || !attachment.isGroupFileSnapshot()) continue
                check(message.groupMedia().singleOrNull() == attachment)
            }
            change("""UPDATE generated_media SET receipt=? WHERE owner=? AND id=? AND run_id=? AND receipt IS NULL
                AND descriptor=?""", message.id, owner, attachment.id, run.id, attachment.mediaDescriptor)
        }
    }

    @Synchronized override fun close() = db.close()
}

/** Only owner questions and continuations share the main conversation. */
internal val HostRun.journal: String get() = when {
    isGroup -> GROUP_JOURNAL_PREFIX + id
    taskId.isEmpty() && issuer.isEmpty() -> ""
    else -> id
}
internal val HostRun.isGroup get() = groupId.isNotEmpty()
private const val GROUP_JOURNAL_PREFIX = "group:"
// Correlated against generated_media as m. Group outputs are not group-question media.
private const val GROUP_QUESTION_MEDIA = "SELECT 1 FROM group_work g JOIN runs r ON r.owner=g.owner AND r.id=g.id " +
    "WHERE g.owner=m.owner AND g.id=m.run_id AND r.question=m.receipt"
private const val VISIBLE_TURN_MEDIA =
    "(NOT EXISTS ($GROUP_QUESTION_MEDIA) OR (m.run_id=? AND EXISTS ($GROUP_QUESTION_MEDIA AND r.active=1)))"

internal data class DelegationRunPage(val rows: List<HostRun>, val earlier: Boolean, val later: Boolean)

private fun decodePeerState(json: String): HostRun = HostWire.json.decodeFromJsonElement(HostRun.serializer(),
    JsonObject(HostWire.json.parseToJsonElement(json).jsonObject - "returnedAt"))

// Review and delivery notes belong to the receipt, not the immutable bytes staged before the batch finished.
internal val MessageAttachment.mediaDescriptor: String
    get() = HostWire.json.encodeToString(if (awaitingReview || imageIssue != null) copy(awaitingReview = false, imageIssue = null) else this)

internal fun AgentMessage.forDisplay() = forMediaDisplay().let { visible ->
    visible.copy(providerPayloadJson = null, attachments = visible.attachments.map { it.copy(localPath = "") })
}

internal fun AgentMessage.displayDraft(): AgentMessage? = forDisplay().takeIf {
    HostWire.json.encodeToString(it).encodeToByteArray().size <= PAGE_BYTES
}

private fun Connection.createGeneratedMediaTables() = createStatement().use { sql ->
    sql.execute("""CREATE TABLE generated_media(
        owner TEXT NOT NULL, id TEXT NOT NULL, run_id TEXT NOT NULL, receipt TEXT,
        descriptor TEXT NOT NULL, size INTEGER NOT NULL CHECK(size>0), digest TEXT NOT NULL,
        PRIMARY KEY(owner,id), FOREIGN KEY(owner,run_id) REFERENCES runs(owner,id) ON DELETE CASCADE,
        FOREIGN KEY(owner,receipt) REFERENCES messages(owner,id) ON DELETE CASCADE
        ) WITHOUT ROWID""")
    sql.execute("CREATE INDEX generated_media_run ON generated_media(owner,run_id)")
    sql.execute("CREATE INDEX generated_media_receipt ON generated_media(owner,receipt)")
    sql.execute("""CREATE TABLE generated_media_block(
        owner TEXT NOT NULL, media_id TEXT NOT NULL, start INTEGER NOT NULL CHECK(start>=0), data BLOB NOT NULL,
        PRIMARY KEY(owner,media_id,start), FOREIGN KEY(owner,media_id) REFERENCES generated_media(owner,id) ON DELETE CASCADE
        ) WITHOUT ROWID""")
}

private fun mediaDigest(bytes: ByteArray) = Base64.getEncoder().encodeToString(
    MessageDigest.getInstance("SHA-256").digest(bytes))

internal fun Connection.update(sql: String, vararg args: Any?) = prepareStatement(sql).use { statement ->
    args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
    statement.executeUpdate()
}

internal fun Connection.change(sql: String, vararg args: Any?) = check(update(sql, *args) == 1) { "Lost database ownership" }

internal fun <T> Connection.query(sql: String, vararg args: Any?, decode: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { statement ->
        args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeQuery().use { rows -> buildList { while (rows.next()) add(decode(rows)) } }
    }
