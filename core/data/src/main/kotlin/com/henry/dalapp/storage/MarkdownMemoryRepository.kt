package com.henry.dalapp.storage

import com.henry.dalapp.agent.MemoryDescription
import com.henry.dalapp.agent.MemoryDirectory
import com.henry.dalapp.env.FileSpace
import com.henry.dalapp.env.isFileStagingPath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

private const val RETIRED_PREFIX = ".retired-"

/** Only installation-local keys may select a home; never use an imported ID or an assistant's name. */
class AssistantDirectories(private val root: File, private val memoryDao: MemoryDao) {
    internal fun forAssistant(key: String): MarkdownMemoryRepository {
        require(key == java.util.UUID.fromString(key).toString())
        val home = root.resolve(key)
        require(!Files.isSymbolicLink(root.toPath()) && !Files.isSymbolicLink(home.toPath())) { "Invalid assistant storage" }
        return MarkdownMemoryRepository(home, memoryDao, key)
    }

    // A live key after a crash means the deletion transaction never committed.
    internal fun cleanUnusedRoots(live: Set<String>) {
        if (!Files.exists(root.toPath(), NOFOLLOW_LINKS)) return
        check(!Files.isSymbolicLink(root.toPath()) && root.isDirectory) { "Invalid assistant storage" }
        Files.newDirectoryStream(root.toPath()).use { children ->
            for (child in children) {
                val name = child.fileName.toString()
                val key = name.removePrefix(RETIRED_PREFIX)
                if (runCatching { java.util.UUID.fromString(key).toString() }.getOrNull() != key) continue
                if (key !in live) deleteTree(child)
                else if (key != name) {
                    val target = root.resolve(key).toPath()
                    check(!Files.exists(target, NOFOLLOW_LINKS) && !Files.isSymbolicLink(child)) { "Invalid retired assistant storage" }
                    Files.move(child, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                }
            }
        }
    }
}

private fun deleteTree(root: java.nio.file.Path) {
    if (!Files.exists(root, NOFOLLOW_LINKS)) return
    Files.walk(root).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
    }
}

/** Working files and private Markdown have separate file roots but one deletion boundary. */
class MarkdownMemoryRepository internal constructor(
    private val home: File,
    private val memoryDao: MemoryDao,
    internal val scope: String,
) {
    private val memoryRoot = home.resolve("memory")
    internal val workspace = com.henry.dalapp.env.LocalDirectoryWorkspace(home.resolve("workspace"))
    private val quarantined = home.resolveSibling(RETIRED_PREFIX + scope).toPath()
    @Volatile private var retired = false

    internal fun quarantine() {
        check(!retired && !Files.exists(quarantined, NOFOLLOW_LINKS))
        check(!Files.isSymbolicLink(home.toPath()))
        Files.move(home.toPath(), quarantined, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    internal fun undoQuarantine() {
        check(!Files.exists(home.toPath(), NOFOLLOW_LINKS))
        Files.move(quarantined, home.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    internal fun retire() {
        retired = true
        deleteTree(quarantined)
        deleteTree(home.toPath())
    }

    val files = FileSpace.markdown(memoryRoot) { updates ->
        check(!retired) { "Assistant workspace no longer exists" }
        val rows = updates.mapNotNull { (path, text) -> text?.let { indexEntityFor(path, memoryRoot.resolve(path), it) } }
        // Remove old FTS content before replacing rows; the entire set changes in one Room transaction.
        memoryDao.applyDocumentChanges(updates.keys.toList(), rows, scope)
    }

    private fun resolveSafeMarkdown(rawPath: String): Pair<String, File> {
        check(!retired) { "Assistant workspace no longer exists" }
        val name = rawPath.removePrefix("/").removePrefix("\\")
        require(name.isNotBlank() && !isFileStagingPath(name))
        val rel = if (name.endsWith(".md", ignoreCase = true)) name else "$name.md"
        val root = memoryRoot.canonicalFile
        var target = root
        for (part in rel.split('/')) {
            require(part.isNotBlank() && part != "." && part != ".." && '\\' !in part)
            target = target.resolve(part)
            require(!Files.isSymbolicLink(target.toPath())) { "Cannot follow a memory link" }
        }
        require(target.canonicalFile == target && target.path.startsWith(root.path + File.separator))
        return rel to target
    }

    suspend fun saveIfCurrent(rawPath: String, content: String, original: String?): Boolean {
        val (path, _) = withContext(Dispatchers.IO) { resolveSafeMarkdown(rawPath) }
        return files.editDocument(path, content) { it == original }
    }

    suspend fun deleteIfCurrent(expected: MemoryDocEntity): Boolean =
        files.editDocument(expected.path, null) { it == expected.body && memoryDao.findByPath(expected.path, scope) == expected }

    /** Backup restore holds files.exclusive across filesystem replacement and the restore transaction. */
    internal suspend fun prepareRestore(rawPath: String, content: String): Pair<File, MemoryDocEntity> {
        val (rel, file) = resolveSafeMarkdown(rawPath)
        return file to indexEntityFor(rel, file, content)
    }

    private suspend fun indexEntityFor(rel: String, file: File, content: String): MemoryDocEntity {
        val title = content.lineSequence().firstOrNull { it.trim().startsWith("#") }
            ?.trim()?.trimStart('#')?.trim()?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension
        return MemoryDocEntity(
            scope = scope,
            rowid = memoryDao.findRowIdByPath(rel, scope) ?: 0L,
            path = rel,
            title = title,
            body = content,
            updatedAt = System.currentTimeMillis(),
        )
    }

    suspend fun readMemory(rawPath: String): String? {
        val (path, _) = withContext(Dispatchers.IO) { resolveSafeMarkdown(rawPath) }
        return files.readDocument(path)
    }

    suspend fun search(query: String): List<MemoryDocEntity> = withContext(Dispatchers.IO) {
        check(!retired) { "Assistant workspace no longer exists" }
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val safe = trimmed.replace("\"", " ").trim()
        memoryDao.search(safe.takeIf { it.isNotEmpty() }?.let { "\"$it\"" }, trimmed, scope)
    }

    private fun documents(): Sequence<File> {
        check(!retired) { "Assistant workspace no longer exists" }
        return memoryRoot.walkTopDown()
            .onEnter { !isFileStagingPath(it.name) && !Files.isSymbolicLink(it.toPath()) }
            .onFail { _, error -> throw error }
            .filter { it.isFile && it.extension.equals("md", true) && !isFileStagingPath(it.name) && !Files.isSymbolicLink(it.toPath()) }
    }

    internal suspend fun snapshot(): Map<String, String> = files.exclusive { snapshotLocked() }

    internal fun snapshotLocked(): Map<String, String> =
        documents().associate { it.relativeTo(memoryRoot).invariantSeparatorsPath to it.readText() }

    // The chat estimate only needs a change signal, never the editor's full list of bodies.
    fun observeChanges() = memoryDao.observeInvalidations(scope)

    suspend fun directory(): MemoryDirectory = files.exclusive {
        // Markdown owns the metadata, including for files not yet indexed. Only inspect a bounded
        // header for entries that fit, never hydrate the Room body or a whole unbroken line.
        val docs = documents().associateBy { it.relativeTo(memoryRoot).invariantSeparatorsPath }
        val prefix = MemoryDescription.PREFIX.encodeToByteArray()
        val buffer = ByteArray(MemoryDescription.headerLimit * 3) // At most three UTF-8 bytes per UTF-16 unit.
        MemoryDirectory.from(docs.keys) { path ->
            Files.newInputStream(docs.getValue(path).toPath(), NOFOLLOW_LINKS).use { input ->
                var count = 0
                fun fillTo(limit: Int) {
                    while (count < limit) {
                        val n = input.read(buffer, count, limit - count)
                        if (n < 0) return
                        count += n
                    }
                }
                fillTo(prefix.size)
                if (count < prefix.size || prefix.indices.any { prefix[it] != buffer[it] }) return@use null
                fillTo(buffer.size)
                MemoryDescription.parse(buffer.decodeToString(0, count))
            }
        }
    }
}
