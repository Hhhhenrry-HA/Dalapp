package com.henry.dalapp.env

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.UserPrincipal
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

/** Output survives neither the turn nor a restart. The lock prevents scavenging a still-live owner. */
internal class CommandSpillArea private constructor(
    private val path: Path,
    private val channel: FileChannel,
    private val lock: FileLock,
) : Closeable {
    val directory: File get() = path.toFile()

    override fun close() {
        try {
            cleanup("Cannot clean command output") { deleteStreams(path) }
            cleanup("Cannot release command output lease") { lock.release() }
            cleanup("Cannot close command output lease") { channel.close() }
            cleanup("Cannot remove command output directory") { deleteArea(path) }
        } finally { localLeases.remove(path) }
    }

    companion object {
        private const val PREFIX = "dalapp-command-"
        private const val LEASE = "owner.lock"
        private val sweepStarted = AtomicBoolean()
        // A second descriptor for our own lease can release fcntl locks when closed on Linux.
        private val localLeases = ConcurrentHashMap.newKeySet<Path>()
        private val logger = Logger.getLogger(CommandSpillArea::class.java.name)

        private inline fun cleanup(message: String, action: () -> Unit) {
            try { action() } catch (e: IOException) { logger.log(Level.WARNING, message, e) }
            catch (e: DirectoryIteratorException) { logger.log(Level.WARNING, message, e) }
        }

        private fun scheduleSweep(current: Path) {
            if (!sweepStarted.compareAndSet(false, true)) return
            try {
                val owner = Files.getOwner(current, NOFOLLOW_LINKS)
                val timer = Executors.newSingleThreadScheduledExecutor { run ->
                    Thread(run, "dalapp-command-spill-cleanup").apply { isDaemon = true }
                }
                timer.scheduleWithFixedDelay({
                    cleanup("Cannot reclaim stale command output") {
                        sweep(current.parent, owner, System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))
                    }
                }, 0, 1, TimeUnit.HOURS)
            } catch (e: IOException) {
                logger.log(Level.WARNING, "Cannot identify the command output directory owner", e)
                sweepStarted.set(false)
            } catch (e: UnsupportedOperationException) {
                logger.log(Level.WARNING, "Filesystem cannot identify command output directory ownership", e)
            }
        }

        fun open(root: Path? = null): CommandSpillArea {
            val path = (if (root == null) Files.createTempDirectory(PREFIX) else Files.createTempDirectory(root, PREFIX))
                .toAbsolutePath().normalize()
            check(localLeases.add(path))
            try {
                val channel = FileChannel.open(path.resolve(LEASE), CREATE_NEW, WRITE)
                val lock = try { channel.lock() } catch (e: IOException) {
                    cleanup("Cannot close incomplete command output lease") { channel.close() }
                    throw e
                }
                return CommandSpillArea(path, channel, lock).also { if (root == null) scheduleSweep(path) }
            } catch (e: IOException) {
                cleanup("Cannot remove incomplete command output directory") { deleteArea(path) }
                localLeases.remove(path)
                throw e
            }
        }

        internal fun sweep(root: Path, owner: UserPrincipal, expiresBefore: Long) {
            Files.newDirectoryStream(root, "$PREFIX*").use { candidates ->
                for (candidate in candidates) {
                    if (candidate.toAbsolutePath().normalize() in localLeases || !Files.isDirectory(candidate, NOFOLLOW_LINKS)) continue
                    try {
                        if (Files.getOwner(candidate, NOFOLLOW_LINKS) != owner ||
                            Files.getLastModifiedTime(candidate, NOFOLLOW_LINKS).toMillis() >= expiresBefore) continue
                        val lease = candidate.resolve(LEASE)
                        if (!Files.isRegularFile(lease, NOFOLLOW_LINKS)) {
                            // An interrupted setup with no lease cannot have started storing output.
                            if (!Files.exists(lease, NOFOLLOW_LINKS)) Files.deleteIfExists(candidate)
                            continue
                        }
                        val options = setOf<OpenOption>(WRITE, NOFOLLOW_LINKS)
                        val reaped = FileChannel.open(lease, options).use { handle ->
                            val acquired = try { handle.tryLock() } catch (_: java.nio.channels.OverlappingFileLockException) { null }
                            acquired?.use { deleteStreams(candidate); true } ?: false
                        }
                        if (reaped) deleteArea(candidate)
                    } catch (e: IOException) {
                        logger.log(Level.FINE, "Cannot reclaim command output directory", e)
                    }
                }
            }
        }

        private fun deleteStreams(path: Path) {
            Files.newDirectoryStream(path, "stream-*.bin").use { children ->
                for (child in children) cleanup("Cannot remove command output stream") { Files.deleteIfExists(child) }
            }
        }

        private fun deleteArea(path: Path) {
            // Keep the lease file so a later pass can retry a partial cleanup.
            Files.newDirectoryStream(path).use { children -> if (children.any { it.fileName.toString() != LEASE }) return }
            Files.deleteIfExists(path.resolve(LEASE))
            Files.deleteIfExists(path)
        }
    }
}
