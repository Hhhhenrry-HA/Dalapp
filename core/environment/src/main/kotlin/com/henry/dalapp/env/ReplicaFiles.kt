package com.henry.dalapp.env

import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.model.WorkspacePath
import java.util.UUID

/** Database-backed Markdown: only the final batch enters SQLite, never the staging area. */
class ReplicaFiles(initial: Map<String, String>, commit: suspend (Map<String, String?>) -> Unit) {
    private val tree = ReplicaTree(initial)
    val files = FileSpace(tree, updateIndex = commit)

    suspend fun replace(documents: Map<String, String>?, persist: () -> Unit) = files.exclusive {
        val next = documents?.let { tree.prepare(it) }
        persist()
        tree.entries = next
    }
}

private class ReplicaTree(initial: Map<String, String>) : FileBackend {
    class Node(val data: ByteArray? = null, val identity: String = UUID.randomUUID().toString())
    var entries: MutableMap<String, Node>? = null
    private val nodes get() = checkNotNull(entries) { "Shared memory access ended" }
    init { entries = prepare(initial) }

    fun prepare(documents: Map<String, String>): MutableMap<String, Node> {
        val next = mutableMapOf<String, Node>()
        fun directory(path: String) {
            val node = next.getOrPut(path) { entries?.get(path)?.takeIf { it.data == null } ?: Node() }
            require(node.data == null)
        }
        directory("")
        for ((path, text) in documents) {
            require(path.endsWith(".md", true) && '\u0000' !in text && WorkspacePath.isUtf8(text))
            val parts = portableParts(path)
            var parent = ""
            for (part in parts.dropLast(1)) {
                parent = if (parent.isEmpty()) part else "$parent/$part"
                directory(parent)
            }
            val bytes = text.encodeToByteArray()
            require(bytes.size <= MessageAttachment.MAX_BYTES && path !in next)
            next[path] = entries?.get(path)?.takeIf { it.data?.contentEquals(bytes) == true } ?: Node(bytes)
        }
        return next
    }

    // A remote edit must also fit in the phone filesystem on the next sync.
    private fun portableParts(path: String): List<String> {
        require(path.none(Char::isISOControl) && path.encodeToByteArray().size <= 3072)
        return requireNotNull(WorkspacePath.segments(path)).also { parts ->
            require(parts.size <= 128 && parts.all { it.encodeToByteArray().size <= 255 })
        }
    }
    override fun path(raw: String, allowRoot: Boolean): String = relativePath(raw, allowRoot).also {
        if (it.isNotEmpty()) portableParts(it)
    }
    private fun String.container() = substringBeforeLast('/', "")
    private fun Node.entry(path: String) = FileEntry(path, data == null, data?.size?.toLong() ?: 0L, identity, identity = identity)
    override suspend fun stat(path: String) = nodes[path]?.entry(path)
    override suspend fun list(path: String): List<FileEntry> {
        check(nodes.getValue(path).data == null)
        return nodes.mapNotNull { (key, node) -> if (key.isNotEmpty() && key.container() == path) node.entry(key) else null }
    }
    override suspend fun read(path: String, expectedSize: Long?): ByteArray {
        val data = checkNotNull(nodes.getValue(path).data)
        checkReadSnapshot(data.size.toLong(), expectedSize)
        return data.copyOf()
    }
    private fun vacant(path: String) {
        check(path !in nodes && nodes.getValue(path.container()).data == null)
    }
    override suspend fun mkdir(path: String) { vacant(path); nodes[path] = Node() }
    override suspend fun put(path: String, bytes: ByteArray) { vacant(path); nodes[path] = Node(bytes.copyOf()) }
    override suspend fun rename(from: String, to: String) {
        vacant(to)
        check(from.isNotEmpty() && from in nodes && !to.startsWith("$from/"))
        for (key in nodes.keys.filter { it == from || it.startsWith("$from/") }) {
            nodes[to + key.removePrefix(from)] = checkNotNull(nodes.remove(key))
        }
    }
    override suspend fun remove(path: String, directory: Boolean) {
        check(path.isNotEmpty() && (nodes.getValue(path).data == null) == directory)
        check(!directory || nodes.keys.none { it.startsWith("$path/") })
        nodes.remove(path)
    }
}
