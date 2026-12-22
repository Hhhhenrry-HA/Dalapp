package com.henry.dalapp.tasks

import com.henry.dalapp.env.CommandSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.logging.Logger

private fun MessageDigest.token() = Base64.getUrlEncoder().withoutPadding().encodeToString(digest())

/** A batch identity plus, only when output was saved, its archive digest. */
internal data class TaskCursor(val batch: String, val output: String?) {
    fun encode() = if (output == null) batch else "$batch.$output"

    companion object {
        private val format = Regex("([A-Za-z0-9_-]{43})(?:\\.([A-Za-z0-9_-]{43}))?")

        fun parse(value: String): TaskCursor {
            val match = checkNotNull(format.matchEntire(value)) { "Invalid task cursor" }
            return TaskCursor(match.groupValues[1], match.groups[2]?.value)
        }

        fun batchId(identity: String): String = MessageDigest.getInstance("SHA-256").run {
            update(identity.encodeToByteArray())
            token()
        }
    }
}

/** Private, one-use sidecar. The task transaction publishes the digest only after the writer
 * closes. Before publication a crash leaves a RUNNING task, never a resumable partial file. */
internal class TaskOutputs(private val root: File) {
    private fun path(run: String) = root.toPath().resolve("$run.bin").also {
        require(UUID.fromString(run).toString() == run)
    }

    suspend fun publish(run: String, commands: CommandSession?, commit: suspend (String?) -> Unit) = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance("SHA-256")
        var created = false
        try {
            val saved = commands?.saveOutputs(run) {
                Files.createDirectories(root.toPath())
                check(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
                val output = Files.newOutputStream(path(run), CREATE_NEW)
                created = true
                DataOutputStream(DigestOutputStream(output, digest).buffered())
            } == true
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                commit(if (saved) digest.token() else null)
                created = false // The committed run now owns this file, even if the worker is cancelled.
            }
        } finally {
            if (created) delete(run)
        }
    }

    suspend fun restore(run: String, token: String, commands: CommandSession) = withContext(Dispatchers.IO) {
        check(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
        val digest = MessageDigest.getInstance("SHA-256")
        val file = path(run)
        check(Files.isRegularFile(file, NOFOLLOW_LINKS)) { "Missing task output" }
        val input = Files.newInputStream(file, NOFOLLOW_LINKS)
        try {
            DataInputStream(DigestInputStream(input, digest).buffered()).use { commands.restoreOutputs(run, it) }
            check(digest.token() == token) { "Task output does not match the saved run" }
        } catch (failure: Exception) {
            commands.close()
            throw failure
        }
    }

    suspend fun discard(run: String) = withContext(Dispatchers.IO) {
        if (Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) delete(run)
    }

    suspend fun sweep(active: Set<String>) = withContext(Dispatchers.IO) {
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) return@withContext
        val names = root.list() ?: return@withContext log.warning("Cannot list task output files")
        for (name in names) {
            if (!name.endsWith(".bin")) continue
            val run = name.removeSuffix(".bin")
            if (run !in active && runCatching { UUID.fromString(run).toString() }.getOrNull() == run) delete(run)
        }
    }

    private fun delete(run: String) {
        try { Files.deleteIfExists(path(run)) }
        catch (_: IOException) { log.warning("Cannot remove task output; retrying at startup") }
    }

    private companion object { val log: Logger = Logger.getLogger(TaskOutputs::class.java.name) }
}
