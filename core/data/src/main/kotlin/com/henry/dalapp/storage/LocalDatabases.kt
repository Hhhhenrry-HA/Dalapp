package com.henry.dalapp.storage

import android.content.Context
import java.io.Closeable

/** The migration and the repository must use the same service store. Both open lazily on IO. */
internal class LocalDatabases(val main: DalappDatabase, val services: ServiceDatabase) : Closeable {
    override fun close() {
        try { main.close() } finally { services.close() }
    }

    companion object {
        fun build(context: Context): LocalDatabases {
            val services = ServiceDatabase.build(context)
            return LocalDatabases(DalappDatabase.build(context, services), services)
        }
    }
}
