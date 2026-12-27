package com.henry.dalapp.env

import com.henry.dalapp.agent.MessageAttachment
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.util.UUID

internal sealed interface FileStep {
    data class Save(val path: String, val bytes: ByteArray, val modeFrom: String?) : FileStep
    data class Move(val from: String, val to: String) : FileStep
    data class Remove(val path: String) : FileStep
}

internal class IncompleteCommit(val recoveryPath: String, cause: Throwable) :
    IllegalStateException("Could not verify rollback. Inspect the affected paths and $recoveryPath before retrying.", cause)

/** An approval may span arbitrary user edits. Planning and committing each hold the lock, waiting never does. */
internal class FileBatch(private val run: RunFiles) {
    private val space = run.space
    private val fs = space.backend
    private val expected = linkedMapOf<String, FileVersion>()
    private val children = linkedMapOf<String, Set<String>>()
    private val steps = mutableListOf<FileStep>()
    private val touched = linkedSetOf<String>()
    private val removed = mutableSetOf<String>()
    private val writes = linkedMapOf<String, ByteArray>()
    private val movedDigests = mutableMapOf<String, String>()
    private val addedDirectories = linkedSetOf<String>()
    private val rebased = linkedSetOf<String>()
    val rebasedPaths: Set<String> get() = rebased
    private var stagedBytes = 0L

    /** All original paths are checked before any real change. Virtual effects stay in the caller's patch plan. */
    suspend fun capture(path: String, text: Boolean = false, allowRebase: Boolean = false): ByteArray? {
        if (expected.containsKey(path)) {
            require(!text || entry(path)?.directory != true) { "Expected a file: $path" }
            return null
        }
        var ancestor = path.parent()
        while (ancestor !in expected) {
            val parent = fs.stat(ancestor)
            require(parent == null || parent.directory) { "Not a directory: $ancestor" }
            expected[ancestor] = FileVersion(parent)
            if (ancestor.isEmpty()) break
            ancestor = ancestor.parent()
        }
        val entry = fs.stat(path)
        if (entry?.directory == true && text) throw IllegalArgumentException("Expected a file: $path")
        if (entry?.directory == false) space.checkFile(path)
        val bytes = if (text && entry?.directory == false) fs.read(path) else null
        val digest = if (entry?.directory == false) bytes?.fingerprint() ?: fs.digest(path) else null
        val version = FileVersion(entry, digest)
        expected[path] = version
        if (run.changed(path, version)) {
            if (!allowRebase) throw WorkspaceConflict(listOf(path))
            rebased += path
        }
        return bytes
    }

    fun entry(path: String): FileEntry? = expected.getValue(path).entry

    suspend fun tree(path: String): List<FileEntry> {
        val entries = mutableListOf<FileEntry>()
        val pending = ArrayDeque<String>()
        pending.addLast(path)
        while (pending.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val next = pending.removeLast()
            capture(next)
            val item = entry(next) ?: if (next == path) return emptyList() else throw WorkspaceConflict(listOf(next))
            entries += item
            if (item.directory) {
                val contents = fs.list(next)
                for (child in contents) {
                    require(!child.blocked && fs.path(child.path) == child.path) { "Unsupported directory entry: ${child.path}" }
                    pending.addLast(child.path)
                }
                children[next] = contents.mapTo(mutableSetOf()) { it.path }
            } else space.checkFile(next)
        }
        run.verifyTree(path, entries.mapTo(mutableSetOf()) { it.path })
        return entries
    }

    suspend fun save(path: String, bytes: ByteArray, modeFrom: String? = null) {
        space.checkFile(path)
        require(bytes.size <= MessageAttachment.MAX_BYTES) { "File exceeds ${MessageAttachment.MAX_BYTES} bytes" }
        stagedBytes += bytes.size
        require(stagedBytes <= MessageAttachment.MAX_BYTES * 2) { "Batch too large; split the changes into smaller batches." }
        prepareParents(path)
        steps += FileStep.Save(path, bytes, modeFrom)
        writes[path] = bytes
        removed -= path
        touched += path
    }

    fun remove(path: String, entries: List<FileEntry>? = null) {
        steps += FileStep.Remove(path)
        for (source in entries?.map { it.path } ?: listOf(path)) {
            touched += source
            removed += source
            writes.remove(source)
        }
    }

    suspend fun move(from: String, to: String, entries: List<FileEntry>? = null) {
        prepareParents(to)
        steps += FileStep.Move(from, to)
        for (source in entries?.map { it.path } ?: listOf(from)) {
            val target = to + source.removePrefix(from)
            touched += source
            touched += target
            removed += source
            removed -= target
            writes.remove(source)?.let { writes[target] = it }
            (movedDigests.remove(source) ?: expected[source]?.digest)?.let { movedDigests[target] = it }
        }
    }

    private fun prepareParents(path: String) {
        var parent = path.parent()
        while (parent.isNotEmpty()) {
            require(parent !in touched && entry(parent)?.directory != false) { "File used as directory: $parent" }
            if (entry(parent) == null) addedDirectories += parent
            parent = parent.parent()
        }
        require(path !in addedDirectories) { "Directory used as file: $path" }
    }

    private suspend fun verify() {
        val conflicts = mutableListOf<String>()
        for ((path, version) in expected) {
            val entry = fs.stat(path)
            val digest = if (entry?.directory == false && version.digest != null) fs.digest(path) else null
            if (path in addedDirectories && entry?.directory == true) {
                // A sibling may legitimately have created a shared parent during approval.
                // It is not ours to remove on rollback; remember its identity for publication.
                expected[path] = FileVersion(entry)
                continue
            }
            if (!version.matches(FileVersion(entry, digest)) ||
                (path in children && children[path] != fs.list(path).mapTo(mutableSetOf()) { it.path })) conflicts += path
        }
        if (conflicts.isNotEmpty()) throw WorkspaceConflict(conflicts)
    }

    /** The index callback is the last fallible commit step. It owns its database transaction. */
    suspend fun commit(): String? {
        if (steps.isEmpty()) { verify(); return null }
        val txn = FileTransaction(fs)
        val versions = linkedMapOf<String, FileVersion>()
        try {
            txn.stage(steps, addedDirectories)
            verify()
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                txn.apply(steps, addedDirectories, expected)
                val rows = linkedMapOf<String, String?>()
                for (parent in addedDirectories) {
                    versions[parent] = FileVersion(checkNotNull(fs.stat(parent)).also { check(it.directory) })
                }
                for (path in touched) {
                    val entry = if (path in removed) null else checkNotNull(fs.stat(path)) { "Missing committed path: $path" }
                    val bytes = writes[path]
                    val digest = if (entry?.directory == false) bytes?.fingerprint() ?: movedDigests[path] else null
                    // A successful rebase only proves the quoted region. Keep the run's old
                    // baseline until a complete read covers the other writer's changes.
                    if (path !in rebased) versions[path] = FileVersion(entry, digest)
                    if (space.markdownOnly) {
                        if (entry?.directory == false) {
                            space.checkFile(path)
                            rows[path] = (bytes ?: fs.read(path)).fileText()
                        } else if (expected[path]?.entry?.directory == false) rows[path] = null
                    }
                }
                space.updateIndex?.invoke(rows)
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) { txn.rollback(failure) }
            throw failure
        }
        run.committed(versions, writes)
        return withContext(NonCancellable) { txn.finish() }
    }
}

/** Originals stay in the same filesystem for rename and restoration. Never clean an unverified rollback. */
private class FileTransaction(private val fs: FileBackend) {
    private val dir = TXN_PREFIX + UUID.randomUUID()
    private val undo = mutableListOf<suspend () -> Unit>()
    private var started = false
    private val manifest = "$dir/plan.json"
    private fun moveName(index: Int) = "move-$index"
    private fun withdrawnName(index: Int) = "withdrawn-$index"

    suspend fun stage(steps: List<FileStep>, parents: Set<String>) {
        fs.mkdir(dir)
        started = true
        // A recovery map, not an automatic replay log: a lost reply does not prove a rename failed.
        val plan = buildJsonObject {
            put("parents", JsonArray(parents.map(::JsonPrimitive)))
            put("steps", buildJsonArray {
                for ((index, step) in steps.withIndex()) add(buildJsonObject {
                    when (step) {
                        is FileStep.Save -> {
                            put("path", step.path); put("staged", "new-$index"); put("backup", "old-$index")
                            put("withdrawn", withdrawnName(index))
                        }
                        is FileStep.Remove -> { put("path", step.path); put("backup", "old-$index") }
                        is FileStep.Move -> {
                            put("fromPath", step.from); put("toPath", step.to)
                            put("staged", moveName(index)); put("withdrawn", withdrawnName(index))
                        }
                    }
                })
            })
        }
        fs.put(manifest, plan.toString().encodeToByteArray())
        for ((index, step) in steps.withIndex()) if (step is FileStep.Save) {
            currentCoroutineContext().ensureActive()
            val target = "$dir/new-$index"
            fs.put(target, step.bytes)
            step.modeFrom?.let { fs.copyMode(it, target) }
        }
    }

    private var uncertain = false
    private var unconfirmedSftpMutation = false

    private suspend fun tryPublish(from: String, to: String): Boolean = try {
        (fs as? SftpFiles)?.tryPublish(from, to) == true
    } catch (failure: SftpRenameUnconfirmed) {
        unconfirmedSftpMutation = true
        throw failure
    }

    private suspend fun publish(from: String, to: String, version: FileVersion, index: Int): FileVersion {
        if (!tryPublish(from, to)) return rename(from, to, version)
        val published = version.copy(entry = checkNotNull(version.entry).copy(path = to))
        // Publication leaves a private hard link. Withdraw only a confirmed, unchanged
        // publication and use a fresh private name, not the still-occupied source slot.
        undo += {
            verifyVersion(to, published)
            fs.rename(to, "$dir/${withdrawnName(index)}")
        }
        return published
    }

    private suspend fun verifyVersion(path: String, version: FileVersion) {
        val entry = fs.stat(path)
        if (entry != version.entry || (version.digest != null && fs.digest(path) != version.digest)) {
            throw WorkspaceConflict(listOf(path))
        }
    }

    private val current = mutableMapOf<String, FileVersion>()

    private suspend fun moveChecked(from: String, to: String, version: FileVersion) {
        if (fs is LocalFiles) fs.moveChecked(from, to, version, current)
        else fs.rename(from, to)
    }

    private suspend fun rename(from: String, to: String, version: FileVersion): FileVersion {
        val published = version.copy(entry = checkNotNull(version.entry).copy(path = to))
        val restore: suspend () -> Unit = {
            // A user or another process can edit a published name before a later step fails.
            // Never move that edit into staging where cleanup would silently discard it.
            if (fs.stat(from) != null) throw WorkspaceConflict(listOf(from))
            verifyVersion(to, published)
            if (!tryPublish(to, from)) moveChecked(to, from, published)
        }
        try {
            moveChecked(from, to, version)
        } catch (failure: Throwable) {
            if (fs is SftpFiles && failure is Exception) {
                if (failure is SftpRenameUnconfirmed) unconfirmedSftpMutation = true
                throw failure
            }
            // Never delete a possible backup unless the outcome can actually be established.
            uncertain = true
            try {
                val source = fs.stat(from)
                val target = fs.stat(to)
                if (source == null && target != null) undo += restore
                uncertain = (source == null) == (target == null)
                if (fs is LocalFiles && failure is java.io.IOException) {
                    val parent = fs.stat(to.parent())
                    java.util.logging.Logger.getLogger(FileTransaction::class.java.name).log(
                        java.util.logging.Level.WARNING,
                        "File commit: rename $from -> $to; sourceExists=${source != null}, " +
                            "destinationExists=${target != null}, destinationParentExists=${parent?.directory == true}",
                        failure,
                    )
                }
            } catch (probe: Exception) {
                failure.addSuppressed(probe)
            }
            throw failure
        }
        undo += restore
        return published
    }

    suspend fun apply(steps: List<FileStep>, parents: Set<String>, expected: Map<String, FileVersion>) {
        current.putAll(expected)
        if (fs is LocalFiles) current[dir] = FileVersion(checkNotNull(fs.stat(dir)))
        suspend fun guardParent(path: String) {
            val parent = path.parent()
            val version = current.getValue(parent)
            if (version.entry?.directory != true || !version.matches(FileVersion(fs.stat(parent)))) {
                throw WorkspaceConflict(listOf(parent))
            }
        }
        suspend fun guard(path: String): FileVersion {
            guardParent(path)
            val version = current.getValue(path)
            verifyVersion(path, version)
            return version
        }
        for (parent in parents.sortedBy { it.length }) {
            if (expected.getValue(parent).entry != null) continue
            guardParent(parent)
            if (fs.stat(parent) != null) throw WorkspaceConflict(listOf(parent))
            try {
                fs.mkdir(parent)
                val created = FileVersion(checkNotNull(fs.stat(parent)).also { check(it.directory) })
                current[parent] = created
                undo += {
                    check(created.matches(FileVersion(fs.stat(parent))))
                    fs.remove(parent, true)
                }
            } catch (failure: Throwable) {
                // Never assume a directory found after a lost mkdir reply is ours to delete.
                uncertain = true
                try { uncertain = fs.stat(parent) != null } catch (probe: Exception) { failure.addSuppressed(probe) }
                throw failure
            }
        }
        for ((index, step) in steps.withIndex()) when (step) {
            is FileStep.Save -> {
                val staged = "$dir/new-$index"
                val next = FileVersion(checkNotNull(fs.stat(staged)).also { check(!it.directory) }, step.bytes.fingerprint())
                val previous = guard(step.path)
                if (previous.entry != null) rename(step.path, "$dir/old-$index", previous)
                current[step.path] = publish(staged, step.path, next, index)
            }
            is FileStep.Move -> {
                val source = guard(step.from)
                check(guard(step.to).entry == null)
                current[step.to] = if (source.entry?.directory == false && fs is SftpFiles && fs.usesPosixRename()) {
                    val staged = "$dir/${moveName(index)}"
                    val version = rename(step.from, staged, source)
                    verifyVersion(staged, version)
                    publish(staged, step.to, version, index)
                } else rename(step.from, step.to, source)
                current[step.from] = FileVersion(null)
            }
            is FileStep.Remove -> {
                val previous = guard(step.path)
                rename(step.path, "$dir/old-$index", previous)
                current[step.path] = FileVersion(null)
            }
        }
    }

    suspend fun rollback(failure: Throwable) {
        if (!started) return
        // A lost mutation reply leaves both the public paths and the staged links as
        // recovery evidence. Existence alone cannot identify who created a public name.
        if (unconfirmedSftpMutation) throw IncompleteCommit(dir, failure)
        var incomplete = false
        for (action in undo.asReversed()) try {
            action()
        } catch (error: Exception) {
            incomplete = true
            failure.addSuppressed(error)
            if (error is SftpRenameUnconfirmed) throw IncompleteCommit(dir, failure)
        }
        if (uncertain || incomplete || finish() != null) throw IncompleteCommit(dir, failure)
    }

    suspend fun finish(): String? = try {
        val remaining = ArrayDeque<FileEntry>()
        val directories = mutableListOf<String>()
        var hasManifest = false
        remaining.addAll(fs.list(dir))
        while (remaining.isNotEmpty()) {
            val item = remaining.removeLast()
            check(!item.blocked && item.path.startsWith("$dir/"))
            if (item.path == manifest) {
                hasManifest = true
            } else if (item.directory) {
                directories += item.path
                remaining.addAll(fs.list(item.path))
            } else fs.remove(item.path, false)
        }
        for (path in directories.asReversed()) fs.remove(path, true)
        if (hasManifest) fs.remove(manifest, false)
        fs.remove(dir, true)
        null
    } catch (error: Exception) {
        "Changes committed; staging cleanup failed at $dir: ${error.fileErrorDetail()}"
    }
}
