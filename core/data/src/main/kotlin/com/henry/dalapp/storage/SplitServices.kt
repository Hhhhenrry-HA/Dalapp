package com.henry.dalapp.storage

import android.database.Cursor
import android.database.sqlite.SQLiteDatabaseCorruptException
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory

// Only for direct upgrades from the two unsplit releases. Retire with their upgrade paths.
internal const val LEGACY_RESET_VERSION = 10
internal const val SERVICE_SPLIT_VERSION = 12

/** v0.0.15: leave every business table in place. Room validates and commits this part last. */
internal class SplitServices(private val services: ServiceDatabase) : Migration(11, SERVICE_SPLIT_VERSION) {
    override fun migrate(db: SupportSQLiteDatabase) {
        copyServices(db, services, legacy = false)
        for (table in serviceColumns.keys.reversed()) db.execSQL("DROP TABLE `$table`")
        // Earlier questions have no reliable sender link. Never infer one from message text.
        db.execSQL("ALTER TABLE messages ADD COLUMN delegationSourceJson TEXT")
    }
}

/**
 * Room's destructive-migration callback runs AFTER the old tables are gone. For v0.0.14 only,
 * copy before delegating the upgrade to Room, inside the source upgrade transaction. Neither
 * database may be silently deleted by the platform's default corruption handler.
 */
internal class PreservingOpenHelper(private val beforeLegacyReset: ((SupportSQLiteDatabase) -> Unit)? = null) :
    SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val room = configuration.callback
        val callback = object : SupportSQLiteOpenHelper.Callback(room.version) {
            override fun onConfigure(db: SupportSQLiteDatabase) = room.onConfigure(db)
            override fun onCreate(db: SupportSQLiteDatabase) = room.onCreate(db)
            override fun onOpen(db: SupportSQLiteDatabase) = room.onOpen(db)
            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                room.onDowngrade(db, oldVersion, newVersion)

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                if (oldVersion == LEGACY_RESET_VERSION) beforeLegacyReset?.invoke(db)
                room.onUpgrade(db, oldVersion, newVersion)
            }

            override fun onCorruption(db: SupportSQLiteDatabase): Nothing = throw SQLiteDatabaseCorruptException()
        }
        return FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
            .name(configuration.name).noBackupDirectory(configuration.useNoBackupDirectory).callback(callback).build())
    }
}

internal fun legacyServiceTransfer(services: ServiceDatabase) = PreservingOpenHelper { db ->
    copyServices(db, services, legacy = true)
}

// Frozen v0.0.15 columns, in parent-before-child order. Never decode or re-encrypt a credential.
private val serviceColumns = linkedMapOf(
    "provider_profiles" to "id,name,provider,baseUrl,apiKey,modelListAuth,updatedAt",
    "provider_models" to "id,profileId,modelId,displayName,contextLength,maxOutputTokens,supportsVision," +
        "supportsReasoning,supportsTools,reasoningLevel,temperature,sortOrder",
    "mcp_servers" to "id,name,url,encryptedHeadersJson,enabled,updatedAt",
    "ssh_environments" to "id,name,host,port,username,authType,encryptedPassword,encryptedPrivateKeyPem," +
        "encryptedPassphrase,remoteRootDir,updatedAt,assistantGrant",
)

private fun copyServices(source: SupportSQLiteDatabase, services: ServiceDatabase, legacy: Boolean) {
    val expected = if (legacy) "e9bed0699380e00bf8aa9e4e0cc15f68" else "a38c2d9ca75de4e142bfaa8b1e09ce3c"
    source.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use {
        check(it.moveToFirst() && it.getString(0) == expected) { "Unrecognized source database" }
    }
    val target = services.openHelper.writableDatabase
    target.beginTransaction()
    try {
        // A process death after the first commit can leave both copies. Only accept an exact
        // match on retry; never merge with or overwrite an independently modified service store.
        val empty = serviceColumns.keys.all { table -> target.query("SELECT 1 FROM `$table` LIMIT 1").use { !it.moveToFirst() } }
        for ((table, columns) in serviceColumns) {
            // A device-wide host fingerprint never grants access to any newly created assistant.
            val from = if (legacy && table == "ssh_environments") columns.substringBeforeLast(',') + ",NULL" else columns
            val rows = source.rows(table, from)
            if (empty && rows.isNotEmpty()) {
                val params = rows.first().joinToString(",") { "?" }
                val insert = "INSERT INTO `$table` ($columns) VALUES ($params)"
                for (row in rows) target.execSQL(insert, row.toTypedArray())
            }
            check(target.rows(table, columns) == rows) { "Service transfer mismatch: $table" }
        }
        target.setTransactionSuccessful()
    } finally {
        target.endTransaction()
    }
}

private fun SupportSQLiteDatabase.rows(table: String, columns: String): List<List<Any?>> =
    query("SELECT $columns FROM `$table` ORDER BY id").use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(List(cursor.columnCount) { index ->
                when (cursor.getType(index)) {
                    Cursor.FIELD_TYPE_NULL -> null
                    Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                    Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
                    Cursor.FIELD_TYPE_STRING -> cursor.getString(index)
                    else -> error("Unexpected service field type in $table")
                }
            })
        }
    }
