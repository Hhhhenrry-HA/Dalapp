package com.henry.dalapp.mobile

import android.content.ContentResolver
import com.henry.dalapp.contract.resident.WireArchiveCommand
import com.henry.dalapp.contract.resident.WireBackupReceipt
import com.henry.dalapp.contract.resident.WireBackupSelection
import com.henry.dalapp.contract.resident.WireImportSummary
import android.content.Context
import android.net.Uri
import com.henry.dalapp.network.externalDocument
import kotlinx.serialization.json.*
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID

// SAF and the resident never exchange a filesystem path or an unbounded array.
internal suspend fun AndroidResident.backupDocument(
    context: Context, uri: Uri, password: String, selection: WireBackupSelection?, limit: Long,
): Unit = archiveIo {
    require(uri.externalDocument(context))
    val resolver = context.contentResolver
    val id = UUID.randomUUID().toString().replace("-", "")
    val local = transfer(id)
    try {
        if (selection != null) {
            val receipt = WireBackupReceipt.read(archive(WireArchiveCommand.Export(selection, password), id))
            resolver.saveVerifiedArchive(uri, local, receipt.archive_sha256)
        } else {
            check(local.createNewFile())
            checkNotNull(resolver.openInputStream(uri)).use { source ->
                local.outputStream().use { target ->
                    val bytes = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val count = source.read(bytes)
                        if (count == -1) break
                        check(count > 0)
                        total += count
                        if (total > limit) throw HomeFailure("budget")
                        target.write(bytes, 0, count)
                    }
                }
            }
            WireImportSummary.read(archive(WireArchiveCommand.Restore(password), id))
        }
        Unit
    } finally {
        java.nio.file.Files.deleteIfExists(local.toPath())
    }
}

internal suspend fun AndroidResident.readableDocument(
    context: Context, uri: Uri, selection: WireBackupSelection,
) = archiveIo {
    require(uri.externalDocument(context))
    val id = UUID.randomUUID().toString().replace("-", "")
    val local = transfer(id)
    try {
        archive(WireArchiveCommand.Readable(selection), id)
        context.contentResolver.saveVerifiedArchive(uri, local)
    } finally {
        java.nio.file.Files.deleteIfExists(local.toPath())
    }
}

// Some providers acknowledge the write but store a truncated document.
// Verify the actual destination against the exact bytes we handed over.
internal fun ContentResolver.saveVerifiedArchive(uri: Uri, local: File, expected: String? = null) {
    val size = local.length()
    check(size > 0)
    val sent = MessageDigest.getInstance("SHA-256")
    checkNotNull(openOutputStream(uri, "wt")).use { out ->
        DigestInputStream(local.inputStream(), sent).use { check(it.copyTo(out) == size) }
    }
    val hash = sent.digest()
    if (expected != null) check(hash.joinToString("") { "%02x".format(it) } == expected)
    checkNotNull(openInputStream(uri)).use { actual ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val count = actual.read(buffer)
            if (count < 0) break
            total += count
            check(count > 0 && total <= size)
            digest.update(buffer, 0, count)
        }
        check(total == size && hash.contentEquals(digest.digest()))
    }
}
