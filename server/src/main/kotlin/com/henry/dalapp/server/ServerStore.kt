package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostWire
import kotlinx.serialization.Serializable
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

@Serializable
internal class ProviderRevision(val revision: Long, val provider: ProviderProfile? = null)

@Serializable
internal class ItemRevision<T>(val revision: Long, val item: T? = null)

@Serializable
internal data class ServerConfig(
    val serverId: String = UUID.randomUUID().toString(),
    val token: String = "",
    val user: String = "",
    val userRevision: Long = 0,
    val providers: Map<String, ProviderRevision> = emptyMap(),
    val skills: Map<String, ItemRevision<SkillDocument>> = emptyMap(),
    val mcps: Map<String, ItemRevision<McpServerConfig>> = emptyMap(),
)

@Serializable
internal data class StoredRun(val state: HostRun, val questionId: String)

@Serializable
internal data class AssistantRecord(
    val assistant: HostAssistant,
    val history: List<AgentMessage> = emptyList(),
    val runs: Map<String, StoredRun> = emptyMap(),
    val activeId: String? = null,
    val deleted: Boolean = false,
) {
    val active get() = activeId?.let { runs.getValue(it).state }
}

/** Each commit replaces one snapshot. The owning server holds the exclusive process lock. */
internal class ServerStore(private val root: Path) {
    private val configs = root.resolve("config.json")
    private val assistants = privateDirectory(root.resolve("assistants"))

    init {
        // An interrupted pre-rename write did not commit. Remove any stage carrying old secrets.
        for (directory in listOf(root, assistants)) {
            Files.newDirectoryStream(directory, ".dalapp-*.tmp").use { entries ->
                for (entry in entries) Files.deleteIfExists(entry)
            }
        }
    }

    fun config(): ServerConfig = read<ServerConfig>(configs) ?: ServerConfig().also(::save)
    fun save(config: ServerConfig) = write(configs, config)

    fun all(): List<AssistantRecord> = Files.newDirectoryStream(assistants, "*.json").use { entries ->
        entries.sorted().map { path ->
            val record = checkNotNull(read<AssistantRecord>(path))
            check(path == recordPath(record.assistant.id)) { "Invalid assistant snapshot" }
            if (record.deleted) cleanFiles(record.assistant.id)
            record
        }.filterNot { it.deleted }
    }

    fun hasRecord(id: String): Boolean = Files.exists(recordPath(id), NOFOLLOW_LINKS)
    fun save(record: AssistantRecord) = write(recordPath(record.assistant.id), record)

    fun files(id: String, scope: String): Path {
        require(scope == "workspace" || scope == "memory")
        return privateDirectory(privateDirectory(fileRoot(id)).resolve(scope))
    }

    fun cleanFiles(id: String) {
        val path = fileRoot(id)
        if (!Files.exists(path, NOFOLLOW_LINKS)) return
        Files.walk(path).use { entries -> entries.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }

    private fun fileRoot(id: String) = assistants.resolve(requireUuid(id))
    private fun recordPath(id: String) = assistants.resolve("${requireUuid(id)}.json")

    private inline fun <reified T> read(path: Path): T? {
        if (!Files.exists(path, NOFOLLOW_LINKS)) return null
        check(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Invalid stored record" }
        restrict(path, "rw-------")
        return HostWire.json.decodeFromString<T>(Files.readString(path))
    }

    private inline fun <reified T> write(path: Path, value: T) {
        val bytes = HostWire.json.encodeToString(value).toByteArray(Charsets.UTF_8)
        val attributes = if (posix(path.parent)) arrayOf(mode("rw-------")) else emptyArray()
        val stage = Files.createTempFile(path.parent, ".dalapp-", ".tmp", *attributes)
        try {
            FileChannel.open(stage, WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(stage, path, ATOMIC_MOVE, REPLACE_EXISTING)
            if (posix(path.parent)) FileChannel.open(path.parent, READ).use { it.force(true) }
        } finally {
            Files.deleteIfExists(stage)
        }
    }
}

/** The same account may operate the daemon through its existing SSH login. Other accounts cannot. */
internal fun privateDirectory(path: Path): Path {
    path.parent?.let { Files.createDirectories(it) }
    if (!Files.exists(path, NOFOLLOW_LINKS)) {
        try {
            if (posix(path.parent)) Files.createDirectory(path, mode("rwx------")) else Files.createDirectory(path)
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            // Another command made the directory between the check and creation.
        }
    }
    check(Files.isDirectory(path, NOFOLLOW_LINKS)) { "Invalid private directory" }
    restrict(path, "rwx------")
    return path
}

internal fun mode(value: String) = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(value))
private fun posix(path: Path): Boolean = Files.getFileStore(path).supportsFileAttributeView("posix")
internal fun restrict(path: Path, permissions: String) {
    if (posix(path.parent)) Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions))
}

internal fun validUuid(value: String): Boolean = try {
    UUID.fromString(value).toString() == value
} catch (_: IllegalArgumentException) { false }

private fun requireUuid(value: String): String = value.also { require(validUuid(it)) }
