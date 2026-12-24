package com.henry.dalapp.server

import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupHistory
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.host.*
import java.sql.Connection
import java.util.UUID

private const val LEASE_MS = 7L * 24 * 60 * 60 * 1000
private const val TICKET_MS = 24L * 60 * 60 * 1000
internal class GroupReplicaRejected(val reason: String) : IllegalStateException(reason)
private fun verify(value: Boolean, reason: String = "INVALID") { if (!value) throw GroupReplicaRejected(reason) }

internal object ServerGroupReplica {
    private data class Head(val generation: String, val through: Int, val digest: String, val present: Boolean)
    private data class Row(val seq: Int, val body: String, val digest: String) {
        fun event() = HostWire.json.decodeFromString(GroupEvent.serializer(), body)
    }
    private data class Ticket(val id: String, val base: Int, val through: Int, val digest: String, val done: Boolean) {
        fun cursor() = HostGroupReplicaCursor(id, through, digest)
    }

    fun install(db: Connection) = db.createStatement().use { sql ->
        sql.execute("""CREATE TABLE IF NOT EXISTS group_replica_head(group_id TEXT PRIMARY KEY, generation TEXT NOT NULL,
            through INTEGER NOT NULL, digest TEXT NOT NULL, present INTEGER NOT NULL) WITHOUT ROWID""")
        sql.execute("""CREATE TABLE IF NOT EXISTS group_replica_retired(group_id TEXT NOT NULL, generation TEXT NOT NULL,
            PRIMARY KEY(group_id,generation)) WITHOUT ROWID""")
        sql.execute("""CREATE TABLE IF NOT EXISTS group_replica_event(group_id TEXT NOT NULL, seq INTEGER NOT NULL,
            body TEXT NOT NULL, digest TEXT NOT NULL, PRIMARY KEY(group_id,seq)) WITHOUT ROWID""")
        sql.execute("""CREATE TABLE IF NOT EXISTS group_replica_grant(group_id TEXT NOT NULL, owner TEXT NOT NULL,
            through INTEGER NOT NULL, expires INTEGER NOT NULL, PRIMARY KEY(group_id,owner)) WITHOUT ROWID""")
        sql.execute("""CREATE TABLE IF NOT EXISTS group_replica_revoked(group_id TEXT NOT NULL, owner TEXT NOT NULL,
            generation TEXT NOT NULL, through INTEGER NOT NULL, absent INTEGER NOT NULL,
            PRIMARY KEY(group_id,owner,generation)) WITHOUT ROWID""")
        sql.execute("""CREATE TABLE IF NOT EXISTS group_replica_ticket(id TEXT PRIMARY KEY, group_id TEXT NOT NULL, owner TEXT NOT NULL,
            generation TEXT NOT NULL, target INTEGER NOT NULL, target_digest TEXT NOT NULL, base INTEGER NOT NULL,
            through INTEGER NOT NULL, digest TEXT NOT NULL, expires INTEGER NOT NULL, done INTEGER NOT NULL,
            UNIQUE(group_id,owner,generation,target,target_digest)) WITHOUT ROWID""")
        sql.execute("""CREATE TABLE IF NOT EXISTS group_replica_pending(ticket TEXT NOT NULL REFERENCES group_replica_ticket(id) ON DELETE CASCADE,
            seq INTEGER NOT NULL, body TEXT NOT NULL, digest TEXT NOT NULL, PRIMARY KEY(ticket,seq)) WITHOUT ROWID""")
    }

    fun sweep(db: Connection, now: Long) {
        db.update("DELETE FROM group_replica_ticket WHERE expires<=?", now)
    }

    fun request(db: Connection, member: HostedId, req: HostRequest, now: Long): HostGroupReplicaCursor {
        val ref = req.groupRef ?: throw GroupReplicaRejected("INVALID")
        verify(ref.groupId == req.groupId && validUuid(ref.groupId) && validUuid(ref.generation) && ref.through > 0 &&
            ref.digest.length == 44, "INVALID")
        sweep(db, now)
        val head = db.head(ref.groupId)
        verify(!db.retired(ref), "STALE_GROUP_HISTORY")
        verify(head == null || head.generation == ref.generation || !head.present, "STALE_GROUP_HISTORY")
        val ticket = db.ticket(ref, member.assistant)
        return when (req.action) {
            HOST_GROUP_REPLICA_BEGIN -> {
                val through = head?.takeIf { it.present && it.generation == ref.generation }?.through?.coerceAtMost(ref.through) ?: 0
                if (ticket != null && through <= ticket.through) ticket.cursor() else {
                    val digest = if (through == 0) "" else checkNotNull(db.confirmedDigest(ref.groupId, through))
                    verify(through != ref.through || digest == ref.digest, "STALE_GROUP_HISTORY")
                    val id = ticket?.id ?: UUID.randomUUID().toString()
                    if (ticket == null) {
                        db.change("INSERT INTO group_replica_ticket VALUES(?,?,?,?,?,?,?,?,?,?,0)", id, ref.groupId, member.assistant,
                            ref.generation, ref.through, ref.digest, through, through, digest, now + TICKET_MS)
                    } else {
                        // A peer committed more of the same prefix while this member was disconnected.
                        // Preserve its ticket and compare its entire staged prefix before replacing those rows.
                        verify(ticket.through == 0 || db.confirmedDigest(ref.groupId, ticket.through) == ticket.digest,
                            "STALE_GROUP_HISTORY")
                        db.update("DELETE FROM group_replica_pending WHERE ticket=?", id)
                        db.change("UPDATE group_replica_ticket SET base=?,through=?,digest=?,expires=? WHERE id=?",
                            through, through, digest, now + TICKET_MS, id)
                    }
                    HostGroupReplicaCursor(id, through, digest)
                }
            }
            HOST_GROUP_REPLICA_PAGE -> {
                val current = ticket ?: throw GroupReplicaRejected("STALE_GROUP_HISTORY")
                val page = req.groupReplicaPage ?: throw GroupReplicaRejected("INVALID")
                verify(page.cursor.ticket == current.id && page.cursor.through in 0..current.through &&
                    page.events.size in 1..MAX_GROUP_REPLICA_PAGE_EVENTS &&
                    page.events.size <= ref.through - page.cursor.through &&
                    // An old page can be replayed after BEGIN rebases the ticket, but cannot cross
                    // the rebased boundary. Every existing entry must still match its stored digest.
                    (page.cursor.through >= current.base || page.events.size <= current.base - page.cursor.through))
                val encoded = page.events.map {
                    verify(it.attachments.isEmpty() && it.remoteAttachmentRecipients.isEmpty())
                    HostWire.json.encodeToString(GroupEvent.serializer(), it)
                }
                verify(encoded.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() } + encoded.size + 1 <=
                    HostWire.MAX_GROUP_INPUT_BYTES, "REQUEST_TOO_LARGE")
                var seq = page.cursor.through
                var digest = page.cursor.digest
                val before = db.ticketDigest(ref, current, seq)
                verify(before == digest, "STALE_GROUP_HISTORY")
                for (body in encoded) {
                    seq++
                    digest = groupReplicaDigest(digest, body)
                    if (seq <= current.through) verify(db.ticketDigest(ref, current, seq) == digest, "STALE_GROUP_HISTORY")
                    else db.change("INSERT INTO group_replica_pending VALUES(?,?,?,?)", current.id, seq, body, digest)
                }
                if (seq <= current.through) current.cursor() else {
                    verify(seq != ref.through || digest == ref.digest, "STALE_GROUP_HISTORY")
                    db.change("UPDATE group_replica_ticket SET through=?,digest=?,expires=? WHERE id=?", seq, digest, now + TICKET_MS, current.id)
                    HostGroupReplicaCursor(current.id, seq, digest)
                }
            }
            HOST_GROUP_REPLICA_COMMIT -> {
                val current = ticket ?: throw GroupReplicaRejected("STALE_GROUP_HISTORY")
                verify(req.groupReplicaCursor == current.cursor() && current.through == ref.through && current.digest == ref.digest,
                    "STALE_GROUP_HISTORY")
                commit(db, member, ref, head, current, now)
                current.cursor()
            }
            else -> throw GroupReplicaRejected("INVALID")
        }
    }

    private fun commit(db: Connection, member: HostedId, ref: HostGroupRef, head: Head?, ticket: Ticket, now: Long) {
        val same = head?.takeIf { it.generation == ref.generation }
        val active = same?.takeIf { it.present }
        val fence = db.query("SELECT through,absent FROM group_replica_revoked WHERE group_id=? AND owner=? AND generation=?",
            ref.groupId, member.assistant, ref.generation) { it.getInt(1) to it.getBoolean(2) }.singleOrNull()
        if (active != null && ref.through <= active.through && fence == null &&
            db.confirmedDigest(ref.groupId, ref.through) == ref.digest) {
            verify(member.key in db.latestMembers(ref.groupId, ref.through) &&
                member.key in db.latestMembers(ref.groupId, active.through), "NOT_FOUND")
            db.confirm(member, ref, ticket, now)
            return
        }
        val rows = db.rows(ref.groupId, ticket.base) + db.query(
            "SELECT seq,body,digest FROM group_replica_pending WHERE ticket=? ORDER BY seq", ticket.id, decode = ::row)
        val snapshot = if (ticket.done) db.rows(ref.groupId, ref.through) else rows
        verify(snapshot.size == ref.through && snapshot.first().event().id == ref.generation && snapshot.last().digest == ref.digest,
            "STALE_GROUP_HISTORY")
        if (same != null && (active == null || ref.through >= same.through)) {
            verify(snapshot.getOrNull(same.through - 1)?.digest == same.digest, "STALE_GROUP_HISTORY")
        }
        if (active != null) {
            val overlap = minOf(ref.through, active.through)
            verify(snapshot[overlap - 1].digest == db.confirmedDigest(ref.groupId, overlap), "STALE_GROUP_HISTORY")
        }
        val history = GroupHistory()
        var left = fence?.second == true
        for (entry in snapshot) {
            val event = entry.event()
            verify(history.append(event))
            if (fence != null && entry.seq > fence.first && event.profile?.members?.none { it.id == member.key } == true) left = true
        }
        verify(member.key in history.members && (fence == null || left && ref.through > fence.first), "NOT_FOUND")
        if (active != null && active.through > ref.through) verify(db.latestMembers(ref.groupId, active.through).contains(member.key), "NOT_FOUND")
        if (head != null && same == null) db.update("INSERT OR IGNORE INTO group_replica_retired VALUES(?,?)", ref.groupId, head.generation)
        val progress = active?.through ?: 0
        for (entry in snapshot.drop(progress)) db.change("INSERT INTO group_replica_event VALUES(?,?,?,?)",
            ref.groupId, entry.seq, entry.body, entry.digest)
        if (ref.through >= progress) db.change("""INSERT INTO group_replica_head VALUES(?,?,?,?,1) ON CONFLICT(group_id) DO UPDATE SET
            generation=excluded.generation,through=excluded.through,digest=excluded.digest,present=1""", ref.groupId, ref.generation, ref.through, ref.digest)
        db.confirm(member, ref, ticket, now)
    }

    private fun Connection.confirm(member: HostedId, ref: HostGroupRef, ticket: Ticket, now: Long) {
        update("DELETE FROM group_replica_revoked WHERE group_id=? AND owner=? AND generation=?", ref.groupId, member.assistant, ref.generation)
        change("""INSERT INTO group_replica_grant VALUES(?,?,?,?) ON CONFLICT(group_id,owner) DO UPDATE SET
            through=max(through,excluded.through),expires=excluded.expires""", ref.groupId, member.assistant, ref.through, now + LEASE_MS)
        update("DELETE FROM group_replica_pending WHERE ticket=?", ticket.id)
        change("UPDATE group_replica_ticket SET done=1,expires=? WHERE id=?", now + TICKET_MS, ticket.id)
    }

    fun canRead(db: Connection, member: HostedId, ref: HostGroupRef, now: Long): Boolean {
        val head = db.head(ref.groupId)?.takeIf { it.present && it.generation == ref.generation } ?: return false
        val allowed = db.allowed(ref.groupId, member.assistant, now) ?: return false
        return ref.through in 1..allowed && db.confirmedDigest(ref.groupId, ref.through) == ref.digest &&
            member.key in db.latestMembers(ref.groupId, head.through) && member.key in db.latestMembers(ref.groupId, ref.through)
    }

    fun canUseGuests(db: Connection, member: HostedId, ref: HostGroupRef,
                     guests: Collection<com.henry.dalapp.agent.GroupMember>, now: Long): Boolean =
        canRead(db, member, ref, now) && db.latestRoster(ref.groupId, checkNotNull(db.head(ref.groupId)).through).containsAll(guests)

    fun read(db: Connection, member: HostedId, ref: HostGroupRef, now: Long): GroupThread? =
        if (canRead(db, member, ref, now)) GroupThread(ref.groupId, db.rows(ref.groupId, ref.through).map { it.event() }) else null

    fun groups(db: Connection, member: HostedId, now: Long): List<GroupThread> = db.query("""SELECT h.group_id,h.generation,g.through,e.digest
        FROM group_replica_grant g JOIN group_replica_head h ON h.group_id=g.group_id AND h.present=1
        JOIN group_replica_event e ON e.group_id=g.group_id AND e.seq=g.through
        WHERE g.owner=? AND g.expires>? ORDER BY h.group_id""", member.assistant, now) {
        HostGroupRef(it.getString(1), it.getString(2), it.getInt(3), it.getString(4))
    }.mapNotNull { read(db, member, it, now) }

    fun confirmedAt(db: Connection, member: HostedId, group: String, now: Long): Long? {
        val head = db.head(group)?.takeIf { it.present } ?: return null
        if (member.key !in db.latestMembers(group, head.through)) return null
        return db.query("SELECT expires FROM group_replica_grant WHERE group_id=? AND owner=? AND expires>?",
            group, member.assistant, now) { it.getLong(1) - LEASE_MS }.singleOrNull()
    }

    fun isCurrent(db: Connection, ref: HostGroupRef): Boolean = db.head(ref.groupId)?.let {
        it.present && it.generation == ref.generation && it.through == ref.through && it.digest == ref.digest
    } == true

    fun revoke(db: Connection, member: HostedId, group: String) {
        val pending = db.query("SELECT generation,max(target) FROM group_replica_ticket WHERE group_id=? AND owner=? AND done=0 GROUP BY generation",
            group, member.assistant) { it.getString(1) to it.getInt(2) }
        db.update("DELETE FROM group_replica_ticket WHERE group_id=? AND owner=?", group, member.assistant)
        val head = db.head(group)
        val hadGrant = db.update("DELETE FROM group_replica_grant WHERE group_id=? AND owner=?", group, member.assistant) == 1
        for ((generation, through) in pending) {
            if (generation != head?.generation || !hadGrant) db.update(
                "INSERT OR IGNORE INTO group_replica_revoked VALUES(?,?,?,?,0)", group, member.assistant, generation, through)
        }
        if (!hadGrant || head == null) return
        db.change("INSERT OR REPLACE INTO group_replica_revoked VALUES(?,?,?,?,?)", group, member.assistant,
            head.generation, head.through, if (member.key in db.latestMembers(group, head.through)) 0 else 1)
        if (db.query("SELECT 1 FROM group_replica_grant WHERE group_id=? LIMIT 1", group) { true }.isEmpty()) {
            db.update("DELETE FROM group_replica_event WHERE group_id=?", group)
            db.update("DELETE FROM group_replica_ticket WHERE group_id=?", group)
            db.change("UPDATE group_replica_head SET present=0 WHERE group_id=?", group)
        }
    }

    fun revokeAll(db: Connection, member: HostedId) {
        for (group in db.query("SELECT group_id FROM group_replica_grant WHERE owner=?", member.assistant) { it.getString(1) }) revoke(db, member, group)
        db.update("DELETE FROM group_replica_ticket WHERE owner=?", member.assistant)
    }

    private fun row(rs: java.sql.ResultSet) = Row(rs.getInt(1), rs.getString(2), rs.getString(3))
    private fun Connection.head(group: String) = query("SELECT generation,through,digest,present FROM group_replica_head WHERE group_id=?", group) {
        Head(it.getString(1), it.getInt(2), it.getString(3), it.getBoolean(4))
    }.singleOrNull()
    private fun Connection.retired(ref: HostGroupRef) = query("SELECT 1 FROM group_replica_retired WHERE group_id=? AND generation=?", ref.groupId, ref.generation) { true }.isNotEmpty()
    private fun Connection.rows(group: String, through: Int) = query("SELECT seq,body,digest FROM group_replica_event WHERE group_id=? AND seq<=? ORDER BY seq", group, through, decode = ::row)
    private fun Connection.confirmedDigest(group: String, through: Int) = query("SELECT digest FROM group_replica_event WHERE group_id=? AND seq=?", group, through) { it.getString(1) }.singleOrNull()
    private fun Connection.allowed(group: String, owner: String, now: Long) = query("SELECT through FROM group_replica_grant WHERE group_id=? AND owner=? AND expires>?", group, owner, now) { it.getInt(1) }.singleOrNull()
    private fun Connection.latestMembers(group: String, through: Int) = latestRoster(group, through).map { it.id }
    private fun Connection.latestRoster(group: String, through: Int) = query("""SELECT body FROM group_replica_event WHERE group_id=? AND seq<=?
        AND json_type(body,'$.profile')='object' ORDER BY seq DESC LIMIT 1""", group, through) {
        HostWire.json.decodeFromString(GroupEvent.serializer(), it.getString(1)).profile!!.members
    }.singleOrNull().orEmpty()
    private fun Connection.ticket(ref: HostGroupRef, owner: String) = query("""SELECT id,base,through,digest,done FROM group_replica_ticket
        WHERE group_id=? AND owner=? AND generation=? AND target=? AND target_digest=?""", ref.groupId, owner, ref.generation, ref.through, ref.digest) {
        Ticket(it.getString(1), it.getInt(2), it.getInt(3), it.getString(4), it.getBoolean(5))
    }.singleOrNull()
    private fun Connection.ticketDigest(ref: HostGroupRef, ticket: Ticket, seq: Int): String? = when {
        seq == 0 -> ""
        seq <= ticket.base || ticket.done -> confirmedDigest(ref.groupId, seq)
        else -> query("SELECT digest FROM group_replica_pending WHERE ticket=? AND seq=?", ticket.id, seq) { it.getString(1) }.singleOrNull()
    }
}
