package com.henry.dalapp.server

import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.host.HostPortraitChunk
import java.io.IOException
import java.sql.Connection

/** Incomplete transfers are neither persisted nor visible to readers. Lock order is lane → staging. */
internal class ServerPortraitStages(private val clock: () -> Long = System::nanoTime) {
    private data class Key(val owner: String, val transfer: String)
    private class Picture(val ref: PortraitRef, val bytes: ByteArray = ByteArray(ref.sizeBytes.toInt()), var end: Int = 0)
    private class Stage(val revision: Long, var touched: Long, val pictures: MutableMap<String, Picture> = mutableMapOf())
    private val stages = mutableMapOf<Key, Stage>()

    @Synchronized fun append(owner: String, transfer: String, revision: Long, chunk: HostPortraitChunk): Boolean {
        val now = clock()
        expire(now)
        val block = chunk.bytes() ?: return false
        val key = Key(owner, transfer)
        val stage = stages[key] ?: run {
            if (chunk.offset != 0 || stages.size >= 16) return false
            Stage(revision, now).also { stages[key] = it }
        }
        if (stage.revision != revision) return false
        val picture = stage.pictures[chunk.ref.id] ?: run {
            if (chunk.offset != 0 || stage.pictures.size >= FriendExpression.MAX_PORTRAITS) return false
            Picture(chunk.ref).also { stage.pictures[chunk.ref.id] = it }
        }
        if (picture.ref != chunk.ref || chunk.offset != picture.end) return false
        val next = chunk.offset + block.size
        block.copyInto(picture.bytes, chunk.offset)
        if (next == picture.bytes.size && !picture.ref.matches(picture.bytes)) return false
        picture.end = next
        stage.touched = now
        return true
    }

    /** Consume exactly once, even when the eventual compare-and-set or write fails. */
    @Synchronized fun take(owner: String, transfer: String, revision: Long): Map<PortraitRef, ByteArray>? {
        expire()
        val stage = stages.remove(Key(owner, transfer)) ?: return null
        if (stage.revision != revision || stage.pictures.values.any { it.end != it.bytes.size }) return null
        return stage.pictures.values.associate { it.ref to it.bytes }
    }

    @Synchronized fun discard(owner: String, transfer: String) { stages.remove(Key(owner, transfer)) }
    @Synchronized fun discardOwner(owner: String) { stages.keys.removeAll { it.owner == owner } }
    @Synchronized fun expire(now: Long = clock()) { stages.values.removeAll { now - it.touched >= 120_000_000_000L } }
}

internal fun Connection.installPortraitStorage() = createStatement().use { sql ->
    sql.execute("""CREATE TABLE friend_portrait(owner TEXT NOT NULL REFERENCES assistants(id),
        id TEXT NOT NULL, body BLOB NOT NULL, PRIMARY KEY(owner,id)) WITHOUT ROWID""")
}

internal fun Connection.portraitBytes(owner: String, ref: PortraitRef): ByteArray =
    query("SELECT body FROM friend_portrait WHERE owner=? AND id=? AND length(body)=?", owner, ref.id, ref.sizeBytes) {
        it.getBytes(1)
    }.singleOrNull()?.takeIf(ref::matches) ?: throw IOException("Friend portrait unavailable")

internal fun Connection.replacePortraits(owner: String, retained: List<PortraitRef>, next: List<PortraitRef>, uploads: Map<PortraitRef, ByteArray>) {
    require(uploads.keys.all { it in next } && next.all { it in uploads || it in retained })
    for (ref in next) {
        val bytes = uploads[ref]
        if (bytes == null) portraitBytes(owner, ref)
        else {
            require(ref.matches(bytes))
            change("""INSERT INTO friend_portrait VALUES (?,?,?)
                ON CONFLICT(owner,id) DO UPDATE SET body=excluded.body""", owner, ref.id, bytes)
        }
    }
    val ids = next.map { it.id }.toSet()
    for (ref in retained) if (ref.id !in ids) change("DELETE FROM friend_portrait WHERE owner=? AND id=?", owner, ref.id)
}
