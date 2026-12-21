package com.henry.dalapp.integration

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
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import com.henry.dalapp.R
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/** The OS enforces MANAGE_DOCUMENTS or URI grants. The workspace generation gates both. */
class WorkspaceDocumentsProvider : DocumentsProvider() {
    private val access get() = WorkspaceAccess.of(requireNotNull(context))
    private val readSlots = Semaphore(16)
    private val worker by lazy { Handler(HandlerThread("WorkspaceDocuments").apply { start() }.looper) }

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: rootColumns)
        try {
            documentAccess {
                access.read { grant, _ ->
                    result.put(mapOf(
                        Root.COLUMN_ROOT_ID to grant.token,
                        Root.COLUMN_DOCUMENT_ID to grant.documentId(emptyList()),
                        Root.COLUMN_FLAGS to (Root.FLAG_LOCAL_ONLY or Root.FLAG_SUPPORTS_IS_CHILD),
                        Root.COLUMN_TITLE to title(),
                        Root.COLUMN_ICON to R.mipmap.ic_launcher,
                    ))
                }
            }
        } catch (_: FileNotFoundException) { /* No active, available grant. */ }
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor = documentAccess {
        access.read(documentId.substringBefore('/')) { grant, root ->
            MatrixCursor(projection ?: documentColumns).apply { addDocument(grant, root.lookup(grant.partsOf(documentId))) }
        }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        documentAccess {
            access.read(parentDocumentId.substringBefore('/')) { grant, root ->
                val parent = grant.partsOf(parentDocumentId)
                val (entries, truncated) = root.list(parent)
                MatrixCursor(projection ?: documentColumns).apply {
                    entries.sortedWith(compareBy<WorkspaceDocument> { !it.directory }.thenBy { it.parts.last() })
                        .forEach { addDocument(grant, it) }
                    if (truncated) extras = Bundle().apply {
                        putString(DocumentsContract.EXTRA_INFO, requireNotNull(context).getString(R.string.integration_workspace_listing_limit))
                    }
                }
            }
        }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean = try {
        documentAccess {
            access.read(parentDocumentId.substringBefore('/')) { grant, root ->
                val parent = grant.partsOf(parentDocumentId)
                val child = grant.partsOf(documentId)
                child.size > parent.size && child.take(parent.size) == parent &&
                    root.lookup(parent).directory && root.lookup(child).parts == child
            }
        }
    } catch (_: FileNotFoundException) { false }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor = documentAccess {
        if (mode != "r") throw SecurityException("Read only")
        signal?.throwIfCanceled()
        if (!readSlots.tryAcquire()) missingDocument()
        val token = documentId.substringBefore('/')
        val workspaceAccess = access
        val released = AtomicBoolean(false)
        fun release() { if (released.compareAndSet(false, true)) readSlots.release() }
        try {
            val identity = workspaceAccess.read(token) { grant, root ->
                root.withFile(grant.partsOf(documentId)) { _, stat -> WorkspaceDiskKey(stat) }
            }
            val callback = object : ProxyFileDescriptorCallback() {
                private fun <T> read(block: (ParcelFileDescriptor, android.system.StructStat) -> T): T = try {
                    documentAccess {
                        workspaceAccess.read(token) { grant, root ->
                            root.withFile(grant.partsOf(documentId)) { fd, stat ->
                                if (WorkspaceDiskKey(stat) != identity) missingDocument()
                                block(fd, stat)
                            }
                        }
                    }
                } catch (_: FileNotFoundException) {
                    throw ErrnoException("workspace document", OsConstants.EACCES)
                }

                override fun onGetSize(): Long = read { _, stat -> stat.st_size }
                override fun onRead(offset: Long, size: Int, data: ByteArray): Int = read { fd, _ ->
                    Os.pread(fd.fileDescriptor, data, 0, size, offset)
                }
                override fun onRelease() = release()
            }
            signal?.throwIfCanceled()
            val storage = requireNotNull(context).getSystemService(StorageManager::class.java) ?: missingDocument()
            storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, worker)
        } catch (error: Throwable) {
            release()
            throw error
        }
    }

    private fun title() = requireNotNull(context).getString(R.string.integration_workspace_provider_title)

    private fun MatrixCursor.addDocument(grant: WorkspaceGrant, entry: WorkspaceDocument) {
        val name = entry.parts.lastOrNull() ?: title()
        val mime = if (entry.directory) Document.MIME_TYPE_DIR else
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT))
                ?: "application/octet-stream"
        put(mapOf(
            Document.COLUMN_DOCUMENT_ID to grant.documentId(entry.parts),
            Document.COLUMN_DISPLAY_NAME to name,
            Document.COLUMN_MIME_TYPE to mime,
            Document.COLUMN_FLAGS to 0,
            Document.COLUMN_SIZE to entry.stat.st_size.takeUnless { entry.directory },
            Document.COLUMN_LAST_MODIFIED to entry.stat.st_mtime * 1000,
        ))
    }

    private fun MatrixCursor.put(values: Map<String, Any?>) = addRow(columnNames.map { values[it] })

    private inline fun <T> documentAccess(block: () -> T): T = try { block() }
    catch (_: IOException) { missingDocument() }
    catch (_: ErrnoException) { missingDocument() }
    catch (_: DirectoryIteratorException) { missingDocument() }

    private companion object {
        val rootColumns = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_FLAGS, Root.COLUMN_TITLE, Root.COLUMN_ICON)
        val documentColumns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
    }
}
