package com.henry.dalapp.network

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import java.io.File
import java.io.IOException
import java.net.Socket

/** Loopback is shared across Android apps. Accept only when the *other end* of this exact TCP
 * connection is an open socket in this process. WebView cannot attach our own proxy headers.
 * Never enumerate other processes or treat a missing descriptor as permission. */
internal fun ownsClient(accepted: Socket): Boolean {
    val peer = accepted.remoteSocketAddress
    val local = accepted.localSocketAddress
    val descriptors = File("/proc/self/fd").list() ?: return false
    for (entry in descriptors.reversed()) {
        val fd = entry.toIntOrNull() ?: continue
        try {
            if (!Os.readlink("/proc/self/fd/$entry").startsWith("socket:[")) continue
            // dup before reading both endpoints: fd numbers may be reused by other threads.
            ParcelFileDescriptor.fromFd(fd).use { copy ->
                if (Os.getsockname(copy.fileDescriptor) == peer && Os.getpeername(copy.fileDescriptor) == local) {
                    return true
                }
            }
        } catch (_: ErrnoException) {
            // Non-TCP or already closed. Only a verified pair above grants access.
        } catch (_: IOException) {
            // Closed between enumeration and dup.
        }
    }
    return false
}
