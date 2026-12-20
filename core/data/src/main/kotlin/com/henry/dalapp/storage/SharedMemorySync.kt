package com.henry.dalapp.storage

import com.henry.dalapp.host.*

/** One pass over a single paired replica. An interrupted pass always restarts with a fresh pull. */
internal suspend fun synchronizeMemory(
    grant: ServiceGrant,
    snapshot: suspend () -> Map<String, String>,
    merge: suspend (Map<String, String>, Map<String, String>) -> Map<String, String>,
    send: suspend (HostRequest) -> HostReply,
) {
    val pull = HostRequest("memoryPull", revision = grant.revision, approved = grant.shared)
    suspend fun checked(request: HostRequest) = send(request).also {
        check(it.ok && it.revision == grant.revision && it.changeToken.isNotEmpty())
    }
    val first = checked(pull)
    val token = first.changeToken
    val page = checkNotNull(first.memory)
    val dirty = page.data.isNotEmpty()
    val documents = if (dirty) {
        val transfer = MemoryTransfer(page.digest, MemoryPage.MAX * 2 + 128)
        var text = transfer.accept(page)
        while (text == null) {
            val reply = checked(pull.copy(changeToken = token, memory = MemoryPage(offset = transfer.offset)))
            check(reply.changeToken == token)
            text = transfer.accept(checkNotNull(reply.memory))
        }
        val delta = HostWire.json.decodeFromString<MemoryDelta>(text)
        merge(delta.base, delta.incoming)
    } else {
        check(!page.more && page.offset == 0)
        if (!grant.shared) return
        snapshot()
    }
    if (!grant.shared) {
        // The device has already closed its tools. Clear the frozen changes only after local publication.
        checked(pull.copy(action = "memoryAck", changeToken = token))
        return
    }
    val encoded = encodeSharedMemory(documents)
    val digest = contentDigest(encoded)
    if (!dirty && page.digest == digest) return
    var offset = 0
    while (offset < encoded.length) {
        val part = MemoryPage.slice(encoded, offset, digest)
        val reply = checked(pull.copy(action = "memoryPush", changeToken = token, memory = part))
        check((reply.changeToken == token) == part.more)
        offset += part.data.length
    }
}
