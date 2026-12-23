package com.henry.dalapp.session

import android.util.AtomicFile
import com.henry.dalapp.agent.McpToolDescriptor
import com.henry.dalapp.env.McpNpm
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.storage.SecretCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException

/** No SSH password, terminal grant, assistant access or live tool definitions in the installation file. */
@Serializable
class McpDevice internal constructor(
    val id: String, val name: String, val host: String, val port: Int, val username: String, val fingerprint: String,
) {
    val address: String get() = "$username@$host:$port"
    fun sameTarget(other: McpDevice?) = other != null && id == other.id && host == other.host && port == other.port &&
        username == other.username && fingerprint == other.fingerprint
    internal fun matches(config: SshEnvironmentConfig) = config.hostVerified && config.id == id &&
        config.assistantHostKey == fingerprint && config.host == host && config.username == username && config.port == port

    internal companion object {
        fun of(config: SshEnvironmentConfig): McpDevice {
            require(config.hostVerified)
            return McpDevice(config.id, config.name, config.host, config.port, config.username, checkNotNull(config.assistantHostKey))
        }
    }
}

class McpInstallPlan internal constructor(
    val target: McpDevice, val pkg: String, val version: String, val entries: List<String>,
    val args: List<String>, val node: String, val npm: String, val architecture: String, val engine: String,
    internal val integrity: String,
)

@Serializable
class McpInstallation internal constructor(
    val id: String, val target: McpDevice, val pkg: String, val version: String,
    val entry: String, val args: List<String>, val installed: Boolean,
) {
    init {
        require(Regex("[0-9a-f]{32}").matches(id) && McpNpm.validName(pkg) && McpNpm.validVersion(version))
        require(McpNpm.entry.matches(entry) && McpNpm.validArgs(args))
    }
    val coordinate: String get() = "$pkg@$version"
    val directory: String get() = "~/.dalapp-mcp/$id"
    internal fun confirmed() = McpInstallation(id, target, pkg, version, entry, args, installed = true)
}

internal class McpGrant(val createdAt: Long)
internal class SshTool(val descriptor: McpToolDescriptor, val description: String)
internal class McpInvocation(val owner: String?, val run: String)

/** Replaced on every state transition. A grant object doubles as the epoch for pending approvals. */
class McpDeviceService internal constructor(
    val installation: McpInstallation,
    internal val catalog: List<SshTool> = emptyList(),
    internal val grants: Map<String, McpGrant> = emptyMap(),
    internal val invocation: McpInvocation? = null,
    val busy: Boolean = false,
    val log: List<String> = emptyList(),
) {
    val enabled: Boolean get() = catalog.isNotEmpty()
    val running: Boolean get() = invocation != null
    val toolNames: List<String> get() = catalog.map { it.descriptor.remoteName }
    val allowed: Set<String> get() = grants.keys.toSet()
    internal fun permits(owner: String, grant: McpGrant, tool: SshTool) = grants[owner] === grant && tool in catalog
    internal fun updated(
        installation: McpInstallation = this.installation, catalog: List<SshTool> = this.catalog,
        grants: Map<String, McpGrant> = this.grants, invocation: McpInvocation? = this.invocation,
        busy: Boolean = this.busy, event: String? = null,
    ) = McpDeviceService(installation, catalog, grants, invocation, busy,
        if (event == null) log else (log + event).takeLast(12))
}

/** Preserve only the target and cleanup handle across app restarts. Owned by SshMcpManager. */
internal class McpInstallStore(path: File) {
    private val file = AtomicFile(path)

    suspend fun load(): List<McpInstallation> = withContext(Dispatchers.IO) {
        val stored = try { file.readFully().decodeToString() }
        catch (error: FileNotFoundException) { if (file.baseFile.exists()) throw error else return@withContext emptyList() }
        Json.decodeFromString<List<McpInstallation>>(SecretCipher.decrypt(stored)).also { list ->
            check(list.distinctBy { it.id }.size == list.size)
        }
    }

    suspend fun save(list: List<McpInstallation>) = withContext(Dispatchers.IO) {
        val encoded = SecretCipher.encrypt(Json.encodeToString(list)).encodeToByteArray()
        val stream = file.startWrite()
        try {
            stream.write(encoded)
            file.finishWrite(stream)
            check(file.readFully().contentEquals(encoded))
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }
}
