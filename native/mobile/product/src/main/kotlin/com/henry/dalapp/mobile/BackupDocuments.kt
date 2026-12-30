package com.henry.dalapp.mobile

import android.content.Context
import android.net.Uri
import com.henry.dalapp.network.externalDocument
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.UUID

// SAF and the resident never exchange a filesystem path or an unbounded array.
internal suspend fun AndroidResident.backupDocument(
    context: Context, uri: Uri, password: String, selection: JsonObject?, limit: Long,
): JsonObject = archiveIo {
    require(uri.externalDocument(context))
    val resolver = context.contentResolver
    val id = UUID.randomUUID().toString().replace("-", "")
    val local = transfer(id)
    try {
        if (selection != null) {
            val receipt = archive("export", id) {
                put("password", password)
                put("selection", selection)
            }.jsonObject
            checkNotNull(resolver.openOutputStream(uri, "wt")).use { out ->
                local.inputStream().use { check(it.copyTo(out) == local.length()) }
            }
            // Some providers acknowledge a write before all bytes reach storage.
            checkNotNull(resolver.openInputStream(uri)).use { actual ->
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = actual.read(buffer)
                    if (n < 0) break
                    total += n
                    check(n > 0 && total <= limit)
                    digest.update(buffer, 0, n)
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                check(hash == receipt.string("archive_sha256"))
            }
            receipt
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
            archive("restore", id) { put("password", password) }.jsonObject
        }
    } finally {
        java.nio.file.Files.deleteIfExists(local.toPath())
    }
}
