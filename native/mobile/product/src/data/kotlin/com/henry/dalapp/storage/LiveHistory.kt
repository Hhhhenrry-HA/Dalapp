package com.henry.dalapp.storage

import androidx.room.withTransaction
import com.henry.dalapp.agent.AgentMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The order is local to this repository. A read at or after a reply commit
 * replaces its on-screen draft, even when a subsequent edit removed the row. */
class HistoryRead internal constructor(val messages: List<AgentMessage>, val order: Long)

/**
 * One immutable projection per observed conversation, shared by reads before
 * and during a turn. Writers do not have to publish or await a UI snapshot.
 * Only positions are kept in SQLite TEMP, on the same writer connection as
 * Room transactions. A rollback therefore also rolls back its invalidation.
 */
internal class LiveHistory(private val db: DalappDatabase) {
    private val dao = db.conversationDao()
    private val gate = Mutex()
    private val open = mutableMapOf<String, View>()
    private var order = 0L

    // Called inside the same Room transaction as the final insert.
    fun replyOrder(): Long = ++order

    private class View {
        val changes = ChangedPositions()
        var readers = 0
        var snapshot: Snapshot? = null
    }

    private class Snapshot(val positions: IntArray, val read: HistoryRead)

    fun observe(owner: String): Flow<HistoryRead> = flow {
        val view = gate.withLock {
            val entry = open[owner] ?: View().also { created ->
                db.withTransaction { created.changes.start(db.openHelper.writableDatabase) }
                open[owner] = created
            }
            entry.readers++
            entry
        }
        try {
            db.invalidationTracker.createFlow("messages").collect {
                emit(gate.withLock { refresh(owner, view) })
            }
        } finally {
            withContext(NonCancellable) {
                gate.withLock {
                    if (--view.readers == 0) {
                        open.remove(owner)
                        db.withTransaction { view.changes.close(db.openHelper.writableDatabase) }
                    }
                }
            }
        }
    }.distinctUntilChanged()

    suspend fun messages(owner: String): List<AgentMessage> {
        val live = gate.withLock { open[owner]?.let { refresh(owner, it) } }
        return live?.messages ?: decode(dao.getMessages(owner))
    }

    private suspend fun decode(rows: List<MessageEntity>) =
        withContext(Dispatchers.Default) { rows.map { it.toDomain() } }

    private suspend fun refresh(owner: String, view: View): HistoryRead {
        val previous = view.snapshot
        // If cancellation lands between consuming the dirty position and
        // publication, the next read must start from the database again.
        view.snapshot = null
        val change = db.withTransaction {
            val writer = db.openHelper.writableDatabase
            if (previous == null) view.changes.reset(writer, owner)
            val from = view.changes.take(writer)[owner] ?: return@withTransaction null
            Triple(from, dao.messagesSince(owner, from), order)
        }
        val next = if (change == null) checkNotNull(previous) else withContext(Dispatchers.Default) {
            val (from, rows, at) = change
            val keep = previous?.positions?.binarySearch(from)?.let { if (it < 0) -it - 1 else it } ?: 0
            val positions = previous?.positions?.copyOf(keep + rows.size) ?: IntArray(rows.size)
            val result = buildList(positions.size) {
                if (keep != 0) addAll(checkNotNull(previous).read.messages.subList(0, keep))
                rows.forEachIndexed { i, row ->
                    positions[keep + i] = row.position
                    add(row.toDomain())
                }
            }
            Snapshot(positions, HistoryRead(result, at))
        }
        view.snapshot = next
        return next.read
    }
}
