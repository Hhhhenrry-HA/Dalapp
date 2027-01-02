package com.henry.dalapp.integration

import com.henry.dalapp.contract.resident.*

import android.database.Cursor
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import android.webkit.MimeTypeMap
import com.henry.dalapp.DalappApplication
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import java.io.FileNotFoundException
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

/** Android checks the caller's URI permission; Rust resolves every opaque ID. */
class WorkspaceDocumentsProvider : DocumentsProvider() {
    private val app get() = requireNotNull(context).applicationContext as DalappApplication
    private val slots = Semaphore(16)
    private val worker by lazy { Handler(HandlerThread("WorkspaceDocuments").apply { start() }.looper) }

    override fun onCreate() = true

    private fun <T> read(block: PhoneHome.() -> T): T = try {
        runBlocking { app.resident.read(block) }
    } catch (e: Exception) {
        throw FileNotFoundException().apply { initCause(e) }
    }

    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(projection ?: rootColumns).apply {
        val grant = read { activeWorkspaceGrant() } ?: return@apply
        put(mapOf(
            Root.COLUMN_ROOT_ID to grant.token,
            Root.COLUMN_DOCUMENT_ID to grant.root.id,
            Root.COLUMN_FLAGS to (Root.FLAG_LOCAL_ONLY or Root.FLAG_SUPPORTS_IS_CHILD),
            Root.COLUMN_TITLE to app.getString(R.string.integration_workspace_provider_title),
            Root.COLUMN_ICON to R.mipmap.ic_launcher,
        ))
    }

    private fun stat(documentId: String) = read { WireSharedDocument.read(systemDocuments(WireDocumentAction.Stat(documentId))) }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: documentColumns).apply { addDocument(stat(documentId)) }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val result = read { WireSharedChildren.read(systemDocuments(WireDocumentAction.Children(parentDocumentId))) }
        return MatrixCursor(projection ?: documentColumns).apply {
            result.entries.forEach { addDocument(it) }
            if (result.truncated) extras = Bundle().apply {
                putString(DocumentsContract.EXTRA_INFO, app.getString(R.string.integration_workspace_listing_limit))
            }
        }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean = try {
        read {
            systemDocuments(WireDocumentAction.Child(parentDocumentId, documentId)).jsonPrimitive.boolean
        }
    } catch (_: FileNotFoundException) { false }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException()
        signal?.throwIfCanceled()
        if (!slots.tryAcquire()) throw FileNotFoundException()
        val released = AtomicBoolean(false)
        fun release() { if (released.compareAndSet(false, true)) slots.release() }
        try {
            if (stat(documentId).directory) throw FileNotFoundException()
            val callback = object : ProxyFileDescriptorCallback() {
                private fun <T> checked(block: () -> T): T = try { block() }
                catch (_: FileNotFoundException) { throw ErrnoException("workspace", OsConstants.EACCES) }

                override fun onGetSize() = checked { stat(documentId).size }

                // A proxy can request more than one Rust chunk. Recheck the
                // same grant and version before each chunk, including seeks.
                override fun onRead(offset: Long, size: Int, data: ByteArray): Int = checked {
                    var copied = 0
                    while (copied < size) {
                        val part = read { documentChunk(documentId, offset + copied, size - copied) }
                        if (part.isEmpty()) break
                        part.copyInto(data, destinationOffset = copied)
                        copied += part.size
                    }
                    copied
                }

                override fun onRelease() = release()
            }
            signal?.throwIfCanceled()
            val storage = app.getSystemService(StorageManager::class.java) ?: throw FileNotFoundException()
            return storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, worker)
        } catch (e: Throwable) {
            release()
            throw e
        }
    }

    private fun MatrixCursor.addDocument(entry: WireSharedDocument) {
        val name = entry.name
        val directory = entry.directory
        val mime = if (directory) Document.MIME_TYPE_DIR else
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"
        put(mapOf(
            Document.COLUMN_DOCUMENT_ID to entry.id,
            Document.COLUMN_DISPLAY_NAME to name,
            Document.COLUMN_MIME_TYPE to mime,
            Document.COLUMN_FLAGS to 0,
            Document.COLUMN_SIZE to entry.size.takeUnless { directory },
        ))
    }

    private fun MatrixCursor.put(values: Map<String, Any?>) = addRow(columnNames.map { values[it] })

    private companion object {
        val rootColumns = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_FLAGS, Root.COLUMN_TITLE,
            Root.COLUMN_ICON)
        val documentColumns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_FLAGS, Document.COLUMN_SIZE)
    }
}
