package com.henry.dalapp.storage

import android.content.Context
import androidx.room.Room

internal fun memoryDatabases(context: Context) = LocalDatabases(
    Room.inMemoryDatabaseBuilder(context, DalappDatabase::class.java).build(),
    Room.inMemoryDatabaseBuilder(context, ServiceDatabase::class.java).build(),
)
