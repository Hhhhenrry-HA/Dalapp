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

/** Markdown is authoritative. The local editor, backup and tool runs share this space, including during SSH runs. */
class MarkdownMemoryRepository(
    private val memoryRoot: File,
    private val memoryDao: MemoryDao,
) {
    val files = FileSpace.markdown(memoryRoot) { updates ->
        val rows = updates.mapNotNull { (path, text) -> text?.let { indexEntityFor(path, memoryRoot.resolve(path), it) } }
        // Remove old FTS content before replacing rows; the entire set changes in one Room transaction.
        memoryDao.applyDocumentChanges(updates.keys.toList(), rows)
    }

    private fun resolveSafeMarkdown(rawPath: String): Pair<String, File> {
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
        files.editDocument(expected.path, null) { it == expected.body && memoryDao.findByPath(expected.path) == expected }

    /** Backup restore holds files.exclusive across filesystem replacement and the restore transaction. */
    internal suspend fun prepareRestore(rawPath: String, content: String): Pair<File, MemoryDocEntity> {
        val (rel, file) = resolveSafeMarkdown(rawPath)
        return file to indexEntityFor(rel, file, content)
    }

    private suspend fun indexEntityFor(rel: String, file: File, content: String): MemoryDocEntity {
        val title = content.lineSequence().firstOrNull { it.trim().startsWith("#") }
            ?.trim()?.trimStart('#')?.trim()?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension
        return MemoryDocEntity(
            rowid = memoryDao.findRowIdByPath(rel) ?: 0L,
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
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val safe = trimmed.replace("\"", " ").trim()
        memoryDao.search(safe.takeIf { it.isNotEmpty() }?.let { "\"$it\"" }, trimmed)
    }

    private fun documents(): Sequence<File> = memoryRoot.walkTopDown()
        .onEnter { !isFileStagingPath(it.name) && !Files.isSymbolicLink(it.toPath()) }
        .onFail { _, error -> throw error }
        .filter { it.isFile && it.extension.equals("md", true) && !isFileStagingPath(it.name) && !Files.isSymbolicLink(it.toPath()) }

    internal suspend fun snapshot(): Map<String, String> = files.exclusive {
        documents().associate { it.relativeTo(memoryRoot).invariantSeparatorsPath to it.readText() }
    }

    // The chat estimate only needs a change signal, never the editor's full list of bodies.
    fun observeChanges() = memoryDao.observeInvalidations()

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
