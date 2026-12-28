package com.henry.dalapp.storage

import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.UUID

/** Each reader consumes only its own changes. These rows live on Room's
 * writer connection, never in the saved database, and contain no messages. */
internal class ChangedPositions {
    private val token = UUID.randomUUID().toString()

    fun start(db: SupportSQLiteDatabase) = with(db) {
        execSQL("""CREATE TEMP TABLE IF NOT EXISTS live_positions(
            owner TEXT, reader TEXT, dirty INTEGER, PRIMARY KEY(owner, reader))""")
        // Mark both sides of a move, as well as same-ID edits and cascading deletes.
        fun mark(row: String) = """
            UPDATE live_positions SET dirty=$row.position
            WHERE owner=$row.conversationId AND (dirty IS NULL OR dirty>$row.position);
        """
        for ((op, body) in listOf("INSERT" to mark("NEW"), "DELETE" to mark("OLD"), "UPDATE" to mark("OLD") + mark("NEW"))) {
            execSQL("CREATE TEMP TRIGGER IF NOT EXISTS live_$op AFTER $op ON main.messages BEGIN $body END")
        }
    }

    fun reset(db: SupportSQLiteDatabase, owner: String) {
        db.execSQL("INSERT OR REPLACE INTO live_positions(owner,reader,dirty) VALUES(?,?,0)", arrayOf(owner, token))
    }

    fun roster(db: SupportSQLiteDatabase): Set<String> {
        db.execSQL("""DELETE FROM live_positions WHERE reader=? AND owner NOT IN
            (SELECT conversationId FROM local_assistants)""", arrayOf(token))
        db.execSQL("""INSERT OR IGNORE INTO live_positions(owner,reader,dirty)
            SELECT conversationId,?,0 FROM local_assistants""", arrayOf(token))
        return db.query("SELECT owner FROM live_positions WHERE reader=?", arrayOf(token)).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
    }

    fun take(db: SupportSQLiteDatabase): Map<String, Int> {
        val args = arrayOf(token)
        val result = db.query("SELECT owner,dirty FROM live_positions WHERE reader=? AND dirty IS NOT NULL", args).use { cursor ->
            buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getInt(1)) }
        }
        if (result.isNotEmpty()) db.execSQL("UPDATE live_positions SET dirty=NULL WHERE reader=? AND dirty IS NOT NULL", args)
        return result
    }

    fun close(db: SupportSQLiteDatabase) {
        db.execSQL("DELETE FROM live_positions WHERE reader=?", arrayOf(token))
    }
}
