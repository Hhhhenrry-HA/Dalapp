package com.henry.dalapp.env

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import java.security.MessageDigest

/** Fingerprints cover even same-size, same-second SSH writes. Text retained for rebasing is bounded per run. */
internal fun ByteArray.fingerprint(): String = java.util.Base64.getEncoder()
    .encodeToString(MessageDigest.getInstance("SHA-256").digest(this))

internal fun java.io.InputStream.fingerprint(): String {
    val sha = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) {
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
        val n = read(buffer)
        if (n < 0) break
        sha.update(buffer, 0, n)
    }
    return java.util.Base64.getEncoder().encodeToString(sha.digest())
}

internal class WorkspaceConflict(val paths: List<String>, val detail: JsonObject? = null) :
    IllegalStateException("Files changed. Read the affected paths again before editing.")

internal data class FileVersion(val entry: FileEntry?, val digest: String? = null) {
    fun matches(other: FileVersion): Boolean = when {
        digest != null -> entry == other.entry && digest == other.digest
        entry?.directory == true -> other.entry?.directory == true && entry.identity == other.entry.identity
        else -> entry == other.entry
    }
}

/** One instance per scope and run. Reads in another run never grant permission to overwrite a stale file. */
internal class RunFiles(val space: FileSpace) {
    private val observations = Any()
    private val seen = mutableMapOf<String, FileVersion>()
    private val directories = mutableMapOf<String, MutableSet<String>>()
    private val texts = linkedMapOf<String, String>()
    private var retainedChars = 0
    private fun discard(path: String) {
        partial.remove(path)
        retainedChars -= texts.remove(path)?.length ?: 0
    }

    private fun observe(path: String, entry: FileEntry?, digest: String? = null, text: String? = null) {
        discard(path)
        seen[path] = FileVersion(entry, digest)
        if (text != null) {
            while (retainedChars + text.length > MAX_RETAINED) discard(texts.keys.first())
            texts[path] = text
            retainedChars += text.length
        }
    }

    private class Coverage(val digest: String) {
        val rows = java.util.BitSet()
        private val fragments = mutableMapOf<Int, MutableList<IntRange>>()

        fun record(data: JsonObject) {
            fun number(key: String) = data.getValue(key).jsonPrimitive.int
            val first = number("startLine")
            val last = number("endLine")
            for (line in first..last) {
                if (rows[line]) continue
                var from = if (line == first) number("column") else 1
                var to = if (line == last && data["nextOffset"] == data["endLine"]) number("endColumn") else Int.MAX_VALUE
                // Only a fragment reaching the actual line ending can complete a row.
                val parts = fragments[line]
                parts?.removeAll { part ->
                    val joins = part.first - 1 <= to && part.last >= from - 1
                    if (joins) {
                        from = minOf(from, part.first)
                        to = maxOf(to, part.last)
                    }
                    joins
                }
                if (from == 1 && to == Int.MAX_VALUE) {
                    rows.set(line)
                    fragments.remove(line)
                } else fragments.getOrPut(line) { mutableListOf() }.add(from..to)
            }
        }
    }
    private val partial = mutableMapOf<String, Coverage>()

    suspend fun query(name: String, args: JsonObject, gitIgnore: Boolean = false): JsonObject {
        val explicit = name == ToolNames.READ || name == ToolNames.LS
        val metadata = mutableMapOf<String, FileEntry>()
        val hashes = mutableMapOf<String, String>()
        var readVersion: FileVersion? = null
        var readText: String? = null
        val access = object : FileAccess by space.view {
            override suspend fun stat(path: String): FileEntry? = space.view.stat(path)?.also { metadata[path] = it }
            override suspend fun list(path: String): List<FileEntry> = space.view.list(path).also { entries ->
                for (item in entries) metadata[item.path] = item
            }
        }
        val data = lookup(name, args, access, gitIgnore) { entry, bytes, text ->
            val digest = bytes.fingerprint()
            if (explicit) {
                readVersion = FileVersion(entry, digest)
                if (bytes.size <= MAX_RETAINED) readText = text
            } else hashes[entry.path] = digest
        }
        currentCoroutineContext().ensureActive()
        synchronized(observations) { recordQuery(data, explicit, metadata, hashes, readVersion, readText) }
        return data
    }

    private fun recordQuery(data: JsonObject, explicit: Boolean, metadata: Map<String, FileEntry>,
                            hashes: Map<String, String>, version: FileVersion?, text: String?) {
        val path = data["path"].patchString()
        if (data["ok"] != JsonPrimitive(true)) {
            if (explicit && path != null && data["error"].patchString() in setOf("file_not_found", "directory_not_found")) {
                observe(path, null)
            }
            return
        }
        val returned = (data["items"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("path").patchString() }
        if (path != null && data["type"].patchString() == "directory") {
            if (path.isNotEmpty()) observe(path, metadata.getValue(path))
            if (data["offset"] == JsonPrimitive(1) && data["truncated"] == JsonPrimitive(false)) {
                directories[path] = returned.toMutableSet()
                for (removed in seen.keys.filter { it.parent() == path && it !in directories.getValue(path) }) observe(removed, null)
            }
        }
        for (item in returned.distinct()) {
            if (seen[item]?.digest == null) seen[item] = FileVersion(metadata[item], hashes[item])
        }
        if (version == null || path == null) return
        val fingerprint = checkNotNull(version.digest)
        if (!changed(path, version) || data["truncated"] == JsonPrimitive(false)) {
            observe(path, version.entry, fingerprint, text)
        } else {
            val coverage = partial[path]?.takeIf { it.digest == fingerprint }
                ?: Coverage(fingerprint).also { partial[path] = it }
            coverage.record(data)
            if (coverage.rows.nextClearBit(1) > data.getValue("totalLines").jsonPrimitive.int) {
                observe(path, version.entry, fingerprint, text)
            }
        }
    }

    fun observeBinary(path: String, entry: FileEntry?, bytes: ByteArray) = observe(path, entry, bytes.fingerprint())

    fun observedRows(path: String, current: String): java.util.BitSet? = partial[path]?.takeIf {
        current.encodeToByteArray().fingerprint() == it.digest
    }?.rows

    // A prior directory listing is not evidence of the content of a later script output.
    fun contentChanged(path: String, now: FileVersion): Boolean = seen[path]?.digest != null && changed(path, now)

    fun changed(path: String, now: FileVersion): Boolean {
        val previous = seen[path]
        if (previous != null) return !previous.matches(now)
        return now.entry != null && directories[path.parent()]?.contains(path) == false
    }

    fun verifyTree(path: String, members: Set<String>) {
        val missing = seen.filter { (key, value) -> value.entry != null && key.startsWith("$path/") && key !in members }.keys
        if (missing.isNotEmpty()) throw WorkspaceConflict(missing.toList())
    }

    fun priorText(path: String) = texts[path]

    fun committed(changes: Map<String, FileVersion>, contents: Map<String, ByteArray>) {
        for ((path, version) in changes) {
            directories.remove(path)
            directories[path.parent()]?.let { siblings ->
                if (version.entry == null) siblings.remove(path) else siblings.add(path)
            }
            discard(path)
            val bytes = contents[path]
            if (bytes != null) observe(path, version.entry, bytes.fingerprint(),
                bytes.takeIf { it.size <= MAX_RETAINED && 0.toByte() !in it }?.decodeToString())
            else seen[path] = version
        }
    }

    private companion object { const val MAX_RETAINED = 2 * 1024 * 1024 }
}

internal fun String.parent(): String = substringBeforeLast('/', "")

/** Never move an old quote to a lookalike in a concurrently edited middle section. */
internal suspend fun canRebase(before: String, current: String, edits: List<JsonObject>, verified: java.util.BitSet?): Boolean {
    val old = if (before.isEmpty()) emptyList() else before.lines()
    val now = if (current.isEmpty()) emptyList() else current.lines()
    fun same(n: Int) = n in 1..now.size && (verified?.get(n) == true || now[n - 1] == old.getOrNull(n - 1))
    var prefix = 0
    val common = minOf(old.size, now.size)
    while (prefix < common && old[prefix] == now[prefix]) prefix++
    var suffix = 0
    while (suffix < common - prefix && old[old.lastIndex - suffix] == now[now.lastIndex - suffix]) suffix++
    val previous = old.joinToString("\n")
    val text = now.joinToString("\n")
    fun String.unique(part: String) = indexOf(part) >= 0 && indexOf(part) == lastIndexOf(part)
    return edits.all { edit ->
        currentCoroutineContext().ensureActive()
        fun line(key: String) = edit[key].patchLineNumber()?.takeIf { it <= Int.MAX_VALUE }?.toInt()
        val at = line("insertAtLine")
        val quote = edit["oldString"]?.jsonPrimitive?.content
        when {
            at != null -> at in 1..(now.size + 1) && (at == 1 || same(at - 1)) &&
                (if (at <= now.size) same(at) else now.size == old.size)
            quote != null -> {
                val literal = quote.lines().joinToString("\n")
                val numbered = numberedPatchQuote(literal)
                if (numbered != null) numbered.second.withIndex().all { (index, line) ->
                    now.getOrNull(numbered.first - 1 + index) == line
                } else if (!text.unique(literal)) false else {
                    val first = text.substring(0, text.indexOf(literal)).count { it == '\n' } + 1
                    val last = first + literal.count { it == '\n' }
                    if (literal !in previous) verified != null && verified.nextClearBit(first) > last
                    else previous.unique(literal) && (last <= prefix || first > now.size - suffix)
                }
            }
            else -> {
                val start = line("startLine") ?: return@all false
                val end = line("endLine") ?: return@all false
                start <= end && end <= now.size && (start..end).all(::same)
            }
        }
    }
}
