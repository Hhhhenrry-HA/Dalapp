package com.henry.dalapp.server

import java.nio.channels.FileChannel
import java.nio.file.Path

/** The import and move logs live outside the model's workspace. A successful write must be durable. */
internal interface PrivateStorage {
    fun directory(path: Path): Path
    fun restrictFile(path: Path)
    fun removeTree(path: Path)
    /** Caller holds the upload directory through close or publication. */
    fun openPartial(path: Path): FileChannel
    fun finishUpload(partial: Path, complete: Path, expected: String): Boolean
    fun checkDatabaseFile(path: Path) {}
    fun writeRecord(path: Path, staging: Path, bytes: ByteArray, replace: Boolean)
    fun deleteRecord(path: Path)
}

internal fun privateDirectory(path: Path): Path = serverPlatform.storage.directory(path)
