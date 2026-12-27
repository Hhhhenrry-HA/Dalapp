package com.henry.dalapp.server

import com.henry.dalapp.agent.MemoryDescription
import com.henry.dalapp.agent.MemoryDirectory
import com.henry.dalapp.env.FileSpace
import com.henry.dalapp.env.ReplicaFiles
import com.henry.dalapp.host.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** The last accepted phone snapshot plus offline edits. File batches and sync commit one SQLite row. */
@Serializable
internal data class ReplicaState(
    val grant: Long, val enabled: Boolean, val base: Map<String, String>, val edits: Map<String, String?> = emptyMap(),
) {
    fun current() = base.toMutableMap().apply {
        for ((path, text) in edits) if (text == null) remove(path) else put(path, text)
    }
    fun delta() = MemoryDelta(base.filterKeys { it in edits }, edits.mapNotNull { (key, value) -> value?.let { key to it } }.toMap())
    override fun toString() = "ReplicaState($grant, $enabled, pending=${edits.size})"
}

internal data class ReplicaAccess(val files: FileSpace, val directory: MemoryDirectory, val pending: Boolean)

internal class ServerReplica(private val store: ServerStore, private val invalidate: () -> Unit) {
    private val requests = Mutex()
    @Volatile private var saved = store.replica()
    val accessGrant get() = state.takeIf { it.enabled }?.grant
    val version get() = saved.revision
    private val state get() = saved.item ?: ReplicaState(0, false, emptyMap())
    @Volatile private var view = if (state.enabled) createView(state) else null
    private class Upload(val version: Long, val grant: Long, digest: String) {
        val transfer = MemoryTransfer(digest, MemoryPage.MAX)
    }
    private var upload: Upload? = null
    private class Download(val version: Long, val text: String) { val digest = contentDigest(text) }
    private var download: Download? = null

    private fun createView(initial: ReplicaState) = ReplicaFiles(initial.current()) { changes ->
        // Inside the FileSpace lock: replacement and revocation cannot interleave here.
        val before = state
        check(before.enabled)
        val edits = before.edits.toMutableMap()
        for ((path, text) in changes) {
            if (text == before.base[path]) edits.remove(path) else edits[path] = text
        }
        val next = before.copy(edits = edits)
        encodeSharedMemory(next.current()) // Never accept an offline edit we cannot return.
        save(next)
    }

    private fun save(next: ReplicaState) {
        val revision = Math.addExact(version, 1L)
        store.share("memory", "shared", revision, HostWire.json.encodeToString(next), emptySet())
        saved = Revision(revision, next)
    }

    /** Manager requests have drained and the disabled replica's final edits were acknowledged. */
    fun resetAfterUnpair() {
        check(!state.enabled && state.edits.isEmpty() && view == null)
        upload = null
        download = null
        saved = Revision(0, null)
    }

    suspend fun access(): ReplicaAccess? {
        val active = view ?: return null
        return active.files.exclusive {
            val snapshot = state
            if (!snapshot.enabled || view !== active) return@exclusive null
            val docs = snapshot.current()
            ReplicaAccess(active.files, MemoryDirectory.from(docs.keys) { MemoryDescription.parse(docs.getValue(it)) }, snapshot.edits.isNotEmpty())
        }
    }

    private suspend fun publish(expected: Long, next: ReplicaState): Boolean {
        val active = view
        if (active == null) {
            if (version != expected) return false
            val replacement = if (next.enabled) createView(next) else null
            save(next)
            view = replacement
        } else {
            try {
                active.replace(if (next.enabled) next.current() else null) {
                    if (version != expected) throw ConcurrentModificationException()
                    save(next)
                    if (!next.enabled) { view = null; invalidate() }
                }
            } catch (_: ConcurrentModificationException) { return false }
        }
        upload = null
        download = null
        return true
    }

    suspend fun request(req: HostRequest): HostReply = requests.withLock {
        try { exchange(req) } catch (_: IllegalArgumentException) { ServerEngine.error("INVALID") }
    }

    private suspend fun exchange(req: HostRequest): HostReply {
        val expected = version
        val old = state
        fun stale() = ServerEngine.error("STALE")
        fun reply(page: MemoryPage? = null) = HostReply(true, revision = req.revision, changeToken = version.toString(), memory = page)
        require(req.revision > 0)
        if (req.revision < old.grant || (req.changeToken.isNotEmpty() && req.changeToken != expected.toString())) return stale()
        when (req.action) {
            "memoryPull" -> {
                if (req.approved && req.revision == old.grant && !old.enabled) return stale()
                if (!req.approved && (old.enabled || old.grant != req.revision)) {
                    // Block new reads first. Keep only unreturned changes until the phone acknowledges them.
                    if (old.enabled && old.grant == req.revision) return stale()
                    if (!publish(expected, old.copy(grant = req.revision, enabled = false,
                            base = old.base.filterKeys { it in old.edits }))) return stale()
                }
                val current = state
                if (current.edits.isEmpty()) {
                    if (version != expected && req.approved) return stale()
                    val digest = if (current.enabled && current.grant == req.revision) contentDigest(encodeSharedMemory(current.base)) else ""
                    return HostReply(true, revision = req.revision, changeToken = (if (req.approved) expected else version).toString(), memory = MemoryPage(digest = digest))
                }
                val token = version
                if (state !== current) return stale()
                val offset = req.memory?.offset ?: 0
                val batch = download?.takeIf { it.version == token } ?: Download(token,
                    HostWire.json.encodeToString(current.delta())).also { download = it }
                val page = MemoryPage.slice(batch.text, offset, batch.digest)
                if (!page.more) download = null
                return HostReply(true, revision = req.revision, changeToken = token.toString(), memory = page)
            }
            "memoryAck" -> {
                if (old.enabled || req.revision != old.grant || req.changeToken.isEmpty()) return stale()
                if (!publish(expected, ReplicaState(req.revision, false, emptyMap()))) return stale()
            }
            "memoryPush" -> {
                if (!req.approved || req.changeToken.isEmpty() || (!old.enabled && req.revision == old.grant)) return stale()
                val page = requireNotNull(req.memory)
                if (page.offset == 0) upload = Upload(expected, req.revision, page.digest)
                val batch = requireNotNull(upload)
                if (batch.version != expected || batch.grant != req.revision) return stale()
                val text = batch.transfer.accept(page) ?: return reply()
                upload = null
                val docs = HostWire.json.decodeFromString<Map<String, String>>(text)
                require(encodeSharedMemory(docs) == text)
                if (!publish(expected, ReplicaState(req.revision, true, docs))) return stale()
            }
            else -> return ServerEngine.error("UNSUPPORTED")
        }
        return reply()
    }
}
