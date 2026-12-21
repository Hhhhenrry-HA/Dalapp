package com.henry.dalapp.integration

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.henry.dalapp.storage.DalappBackupCodec
import java.io.IOException
import java.io.InputStream

internal enum class IncomingFileKind { Backup, PrivateKey, Unknown, Unreadable }
internal data class IncomingFile(val name: String?, val kind: IncomingFileKind)

internal const val INCOMING_FILE_PROBE_BYTES = 8 * 1024
private val privateKeyLabels = setOf(
    "PRIVATE KEY", "ENCRYPTED PRIVATE KEY", "OPENSSH PRIVATE KEY", "RSA PRIVATE KEY",
    "EC PRIVATE KEY", "DSA PRIVATE KEY", "ED25519 PRIVATE KEY", "SSH2 ENCRYPTED PRIVATE KEY",
)
private val puttyPrivateHeader = Regex("PuTTY-User-Key-File-[23]: (?:ssh|ecdsa)-.+")

internal fun inspectIncomingFile(input: InputStream): IncomingFileKind {
    val bytes = ByteArray(INCOMING_FILE_PROBE_BYTES)
    try {
        var length = 0
        while (length < bytes.size) {
            val count = input.read(bytes, length, bytes.size - length)
            if (count <= 0) break
            length += count
        }
        if (length >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            DalappBackupCodec.matchesArchivePrefix(bytes.copyOf(length))) return IncomingFileKind.Backup

        val head = bytes.decodeToString(endIndex = length).removePrefix("\uFEFF")
        if (head.startsWith("openssh-key-v1\u0000") || head.lineSequence().any { line ->
                val marker = line.trim()
                val pem = marker.removeSurrounding("-----BEGIN ", "-----")
                (pem != marker && pem in privateKeyLabels) || marker == "---- BEGIN SSH2 ENCRYPTED PRIVATE KEY ----" ||
                    puttyPrivateHeader.matches(marker)
            }) return IncomingFileKind.PrivateKey
        return IncomingFileKind.Unknown
    } finally {
        bytes.fill(0)
    }
}

internal fun ContentResolver.inspectIncomingFile(uri: Uri): IncomingFile {
    val name = try {
        query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0)?.take(200) else null
        }
    } catch (_: RuntimeException) {
        null
    }
    val kind = try {
        openInputStream(uri)?.use(::inspectIncomingFile) ?: IncomingFileKind.Unreadable
    } catch (_: IOException) {
        IncomingFileKind.Unreadable
    } catch (_: RuntimeException) {
        IncomingFileKind.Unreadable
    }
    return IncomingFile(name?.takeIf(String::isNotBlank), kind)
}
