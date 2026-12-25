package com.henry.dalapp.ui.components

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.henry.dalapp.model.WorkspacePath
import java.io.File
import java.io.IOException

/** Snapshot an existing regular file under a caller-supplied, trusted application directory. */
suspend fun stageWorkspaceFile(
    context: Context,
    root: File,
    relativePath: String,
    name: String? = null,
    mimeType: String? = null,
    expectedDigest: String? = null,
    expectedSize: Long? = null,
    preview: Boolean = false,
): DeliveredFile {
    val segments = deliveryPathSegments(relativePath) ?: throw IOException()
    return FileDelivery.stage(context, name ?: segments.last(), mimeType, preview) { output ->
        var directory = openDirectory(root.absolutePath)
        try {
            // Anchor each lookup at an open directory. A concurrent rename or symlink replacement
            // cannot redirect the next lookup to a different parent.
            for (segment in segments.dropLast(1)) {
                val next = openDirectory("/proc/self/fd/${directory.fd}/$segment")
                directory.close()
                directory = next
            }
            val fd = Os.open("/proc/self/fd/${directory.fd}/${segments.last()}", FILE_FLAGS, 0)
            try {
                val attributes = Os.fstat(fd)
                if (!OsConstants.S_ISREG(attributes.st_mode) || attributes.st_nlink.toLong() != 1L) throw IOException()
                if (attributes.st_size > FileDelivery.MAX_BYTES) throw FileDeliveryLimit()
                if (expectedSize != null && attributes.st_size != expectedSize) throw IOException()
                val file = ParcelFileDescriptor.dup(fd)
                ParcelFileDescriptor.AutoCloseInputStream(file).use { input ->
                    if (expectedDigest == null) FileDelivery.copy(input, output) else {
                        val hash = java.security.MessageDigest.getInstance("SHA-256")
                        FileDelivery.copy(java.security.DigestInputStream(input, hash), output)
                        if (java.util.Base64.getEncoder().encodeToString(hash.digest()) != expectedDigest) throw IOException()
                    }
                }
            } finally {
                Os.close(fd)
            }
        } finally {
            directory.close()
        }
    }
}

internal fun deliveryPathSegments(path: String): List<String>? = WorkspacePath.deliverySegments(path)

private fun openDirectory(path: String): ParcelFileDescriptor {
    val fd = Os.open(path, FILE_FLAGS, 0)
    return try {
        if (!OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) throw IOException()
        ParcelFileDescriptor.dup(fd)
    } finally {
        Os.close(fd)
    }
}

private val FILE_FLAGS = OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC
