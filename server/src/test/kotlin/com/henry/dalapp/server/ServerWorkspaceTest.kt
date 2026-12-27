package com.henry.dalapp.server

import com.henry.dalapp.host.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.security.MessageDigest
import kotlinx.coroutines.test.runTest

class ServerWorkspaceTest {
    @get:Rule val folder = TemporaryFolder()

    private fun fixture(): Pair<java.nio.file.Path, ServerWorkspace> {
        val root = folder.newFolder().toPath().toRealPath()
        return root to ServerWorkspace(root, WorkspaceMoveJournal(folder.newFolder().toPath().resolve("move.json")))
    }

    @Test fun `workspace rejects escape paths and links including link aliases to private files`() {
        val (root, workspace) = fixture()
        val privateDir = folder.newFolder().toPath()
        val privateFile = Files.writeString(privateDir.resolve("private.txt"), "untouched")
        withDirectoryAlias(root.resolve("dir-link"), privateDir) {
            if (windowsHost) Files.createLink(root.resolve("file-link"), privateFile)
            else Files.createSymbolicLink(root.resolve("file-link"), privateFile)
            Files.createLink(root.resolve("hard-link"), privateFile)
            for (path in listOf("../private.txt", privateFile.toString(), "dir-link/private.txt", "file-link", "hard-link", ".dalapp-txn-hidden")) {
                assertFalse(workspace.execute(HostWorkspaceRequest(WorkspaceAction.TEXT, path)).ok)
                assertFalse(workspace.execute(HostWorkspaceRequest(WorkspaceAction.SAVE, path, text = "injected", original = "untouched")).ok)
            }
            assertFalse(workspace.execute(HostWorkspaceRequest(WorkspaceAction.MKDIR, "dir-link/outside")).ok)
            assertFalse(Files.exists(privateDir.resolve("outside")))
            assertEquals("untouched", Files.readString(privateFile))
            assertTrue(workspace.execute(HostWorkspaceRequest(WorkspaceAction.LIST)).workspace!!.entries.isEmpty())
        }
    }

    @Test fun `neither memory indexing nor retirement follows aliases into another home`() {
        val files = AssistantFiles(folder.newFolder().toPath())
        val id = UUID.randomUUID().toString()
        val memory = files.directory(id, "memory")
        val outside = folder.newFolder().toPath()
        val secret = Files.writeString(outside.resolve("private.md"), "must remain")
        Files.writeString(memory.resolve("own.md"), "mine")
        Files.createLink(memory.resolve("linked.md"), secret)
        withDirectoryAlias(memory.resolve("nested"), outside) {
            assertEquals(listOf("own.md"), memoryPaths(memory) { true })
            files.remove(id)
            assertFalse(Files.exists(memory))
            assertEquals("must remain", Files.readString(secret))
        }
    }

    @Test fun `interrupted replacement restores the original or recognizes its published successor without overwriting a third writer`() {
        for (state in listOf("missing", "published", "unrelated")) {
            val root = folder.newFolder().toPath().toRealPath()
            val journal = WorkspaceMoveJournal(folder.newFolder().toPath().resolve("move.json"))
            val original = Files.writeString(root.resolve("work.txt"), "original")
            val candidate = Files.writeString(root.resolve("new"), "published")
            val id = UUID.randomUUID().toString()
            val backup = root.resolve(com.henry.dalapp.model.WorkspacePath.STAGING_PREFIX + id)
            val links = serverPlatform.workspace.fileLinks
            val old = links.attributes(original)
            journal.start(WorkspaceMoveJournal.Entry("work.txt", id, old.fileKey().toString(), old.creationTime().toString(),
                links.attributes(candidate).fileKey().toString()))
            Files.move(original, backup)
            if (state == "published") Files.move(candidate, original)
            if (state == "unrelated") Files.writeString(original, state)
            val result = ServerWorkspace(root, journal).execute(HostWorkspaceRequest(WorkspaceAction.LIST))
            if (state == "unrelated") {
                assertEquals("WORKSPACE_CHANGED", result.error)
                assertEquals("original", Files.readString(backup))
                assertNotNull(journal.read())
            } else {
                assertTrue(result.ok)
                assertNull(journal.read())
                assertFalse(Files.exists(backup))
            }
            assertEquals(if (state == "missing") "original" else state, Files.readString(original))
        }
    }

    @Test fun `create and move never replace files and stale delete keeps replaced content`() {
        val (root, workspace) = fixture()
        fun request(op: WorkspaceAction, path: String = "", target: String = "", text: String = "", original: String? = null, rev: String = "") =
            workspace.execute(HostWorkspaceRequest(op, path, target = target, text = text, original = original, revision = rev))
        assertTrue(request(WorkspaceAction.MKDIR, "folder").ok)
        assertTrue(request(WorkspaceAction.SAVE, "a.txt", text = "a").ok)
        assertTrue(request(WorkspaceAction.SAVE, "b.txt", text = "b").ok)
        assertFalse(request(WorkspaceAction.SAVE, "a.txt", text = "replace").ok)
        val original = request(WorkspaceAction.LIST).workspace!!.entries.single { it.path == "a.txt" }.revision
        assertFalse(request(WorkspaceAction.MOVE, "a.txt", "b.txt", rev = original).ok)
        assertTrue(request(WorkspaceAction.MOVE, "a.txt", "folder/a.txt", rev = original).ok)
        assertEquals("b", Files.readString(root.resolve("b.txt")))
        val nested = request(WorkspaceAction.LIST, "folder").workspace!!.entries.single().revision
        assertFalse(request(WorkspaceAction.SAVE, "folder/a.txt", text = "overwrite", original = "not a").ok)
        assertTrue(request(WorkspaceAction.SAVE, "folder/a.txt", text = "changed", original = "a").ok)
        assertFalse(request(WorkspaceAction.DELETE, "folder/a.txt", rev = nested).ok)
        val parent = request(WorkspaceAction.LIST).workspace!!.entries.single { it.directory }
        assertFalse(parent.deletable)
        assertFalse(request(WorkspaceAction.DELETE, "folder", rev = parent.revision).ok)
        assertEquals("changed", Files.readString(root.resolve("folder/a.txt")))
    }

    @Test fun `empty imported files preserve an existing file with the same name`() {
        val (root, workspace) = fixture()
        Files.writeString(root.resolve("notes.txt"), "keep me")
        val empty = HostWorkspaceRequest(WorkspaceAction.IMPORT, target = "notes.txt")
        val reply = workspace.execute(empty, staging = folder.newFolder().toPath().resolve("temporary.part"))
        assertTrue(reply.ok)
        assertEquals("notes (2).txt", reply.workspace!!.imported)
        assertEquals(0L, Files.size(root.resolve("notes (2).txt")))
        assertEquals("keep me", Files.readString(root.resolve("notes.txt")))
    }

    @Test fun `directory sync failure after publication leaves the import unconfirmed`() {
        val (root, _) = fixture()
        val journal = WorkspaceMoveJournal(folder.newFolder().toPath().resolve("move.json"))
        val storage = object : WorkspaceAccess by serverPlatform.workspace {
            override fun syncDirectory(path: java.nio.file.Path) { throw java.io.IOException() }
        }
        val staging = folder.newFolder().toPath().resolve("temporary.part")
        val reply = ServerWorkspace(root, journal, storage).execute(
            HostWorkspaceRequest(WorkspaceAction.IMPORT, target = "notes.txt"), staging = staging,
        )
        assertEquals("WORKSPACE_IMPORT_UNCONFIRMED", reply.error)
        assertFalse(Files.exists(staging))
        assertEquals(listOf("notes.txt"), Files.newDirectoryStream(root).use { files -> files.map { it.fileName.toString() } })
    }

    @Test fun `failure writing final import receipt returns only a confirmed outcome or the original intent`() {
        for (persisted in listOf(false, true)) {
            val owner = UUID.randomUUID().toString()
            val run = UUID.randomUUID().toString()
            val request = HostRequest(HOST_WORKSPACE_WRITE, assistantId = owner, runId = run,
                workspace = HostWorkspaceRequest(WorkspaceAction.IMPORT, target = "report.txt"))
            val status = request.copy(action = HOST_WORKSPACE_READ, workspace = HostWorkspaceRequest(WorkspaceAction.IMPORT_STATUS))
            val expected = if (persisted) WorkspaceImportState.COMPLETE else WorkspaceImportState.UNCONFIRMED
            val failure = object : PrivateStorage by serverPlatform.storage {
                override fun writeRecord(path: java.nio.file.Path, staging: java.nio.file.Path, bytes: ByteArray, replace: Boolean) {
                    if (!replace || persisted) serverPlatform.storage.writeRecord(path, staging, bytes, replace)
                    if (replace) throw java.io.IOException()
                }
            }
            ServerStore(folder.newFolder().toPath()).use { store ->
                assertEquals(expected, store.workspace(owner, request, failure).workspace?.importState)
                assertEquals(expected, store.workspace(owner, status).workspace?.importState)
                assertEquals(expected, store.workspace(owner, request).workspace?.importState)
                val root = store.files.directory(owner, "workspace")
                assertEquals(listOf("report.txt"), Files.newDirectoryStream(root).use { it.map { file -> file.fileName.toString() } })
            }
        }
    }

    @Test fun `lost final replies replay the same empty and uploaded imports after restart`() {
        val (root, _) = fixture()
        val owner = UUID.randomUUID().toString()
        val otherOwner = UUID.randomUUID().toString()
        val emptyRun = UUID.randomUUID().toString()
        val uploadedRun = UUID.randomUUID().toString()
        val bytes = "uploaded contents".encodeToByteArray()
        val b64 = Base64.getEncoder()
        val ref = HostAttachmentRef(UUID.randomUUID().toString(), "upload.txt", "text/plain", bytes.size.toLong(),
            b64.encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes)))
        val empty = HostRequest(HOST_WORKSPACE_WRITE, assistantId = owner, runId = emptyRun,
            workspace = HostWorkspaceRequest(WorkspaceAction.IMPORT, target = "empty.txt"))
        val uploaded = HostRequest(HOST_WORKSPACE_WRITE, assistantId = owner, runId = uploadedRun, attachments = listOf(ref),
            workspace = HostWorkspaceRequest(WorkspaceAction.IMPORT))
        fun HostRequest.status() = copy(action = HOST_WORKSPACE_READ,
            workspace = HostWorkspaceRequest(WorkspaceAction.IMPORT_STATUS), attachments = emptyList())
        ServerStore(root).use { store ->
            assertEquals(WorkspaceImportState.NOT_RECORDED, store.workspace(owner, empty.status()).workspace?.importState)
            assertTrue(store.uploads.receive(owner, uploadedRun, HostUpload(ref, data = b64.encodeToString(bytes)))!!.complete)
            // The server processed both requests, but the client treats their replies as lost.
            assertEquals(WorkspaceImportState.COMPLETE, store.workspace(owner, empty).workspace?.importState)
            assertEquals(WorkspaceImportState.COMPLETE, store.workspace(owner, uploaded).workspace?.importState)
            assertNull(store.uploads.withCompleted(owner, uploadedRun, listOf(ref)) { true })
        }
        ServerStore(root).use { store ->
            for ((request, file) in listOf(empty to "empty.txt", uploaded to "upload.txt")) {
                assertEquals(file, store.workspace(owner, request.status()).workspace?.imported)
                assertEquals(file, store.workspace(owner, request).workspace?.imported)
                assertEquals(WorkspaceImportState.NOT_RECORDED,
                    store.workspace(otherOwner, request.status().copy(assistantId = otherOwner)).workspace?.importState)
            }
            assertFalse(store.workspace(owner, empty.copy(workspace = empty.workspace!!.copy(target = "different.txt"))).ok)
            assertFalse(store.workspace(owner, uploaded.copy(attachments = listOf(ref.copy(name = "different.txt")))).ok)
            val files = store.files.directory(owner, "workspace")
            assertEquals(setOf("empty.txt", "upload.txt"), Files.newDirectoryStream(files).use { entries -> entries.map { it.fileName.toString() }.toSet() })
            assertEquals(0L, Files.size(files.resolve("empty.txt")))
            assertArrayEquals(bytes, Files.readAllBytes(files.resolve("upload.txt")))
        }
    }

    @Test fun `an interrupted import discards hidden bytes and never replays ambiguous publication`() {
        val (root, _) = fixture()
        val owner = UUID.randomUUID().toString()
        val run = UUID.randomUUID().toString()
        val command = HostWorkspaceRequest(WorkspaceAction.IMPORT, target = "target.txt")
        ServerStore(root).use { store ->
            val receipt = WorkspaceImportReceipts(store.files.workspaceImportReceipts(owner))
            receipt.record(run, WorkspaceImportReceipts.Receipt(command, emptyList()))
            Files.writeString(receipt.stage(run), "incomplete bytes")
            val status = store.workspace(owner, HostRequest(HOST_WORKSPACE_READ, assistantId = owner, runId = run,
                workspace = HostWorkspaceRequest(WorkspaceAction.IMPORT_STATUS)))
            assertEquals(WorkspaceImportState.UNCONFIRMED, status.workspace?.importState)
            assertFalse(Files.exists(receipt.stage(run)))
            val retry = store.workspace(owner, HostRequest(HOST_WORKSPACE_WRITE, assistantId = owner, runId = run, workspace = command))
            assertEquals(WorkspaceImportState.UNCONFIRMED, retry.workspace?.importState)
            assertFalse(Files.exists(store.files.directory(owner, "workspace").resolve("target.txt")))
        }
    }

    @Test fun `interrupted hard link move restores the original when both names survive`() {
        val (root, _) = fixture()
        val journal = WorkspaceMoveJournal(folder.newFolder().toPath().resolve("move.json"))
        val original = Files.writeString(root.resolve("before"), "keep content")
        val attr = serverPlatform.workspace.fileLinks.attributes(original)
        journal.start(WorkspaceMoveJournal.Entry("before", "after", attr.fileKey().toString(), attr.creationTime().toString()))
        Files.createLink(root.resolve("after"), original)
        val restarted = ServerWorkspace(root, journal)
        assertEquals(listOf("before"), restarted.execute(HostWorkspaceRequest(WorkspaceAction.LIST)).workspace?.entries?.map { it.path })
        assertEquals("keep content", Files.readString(original))
        assertFalse(Files.exists(root.resolve("after")))
        assertNull(journal.read())
    }

    @Test fun `recovery keeps a completed move when only the new name survives`() {
        val (root, _) = fixture()
        val journal = WorkspaceMoveJournal(folder.newFolder().toPath().resolve("move.json"))
        val original = Files.writeString(root.resolve("before"), "keep content")
        val attr = serverPlatform.workspace.fileLinks.attributes(original)
        journal.start(WorkspaceMoveJournal.Entry("before", "after", attr.fileKey().toString(), attr.creationTime().toString()))
        val destination = Files.createLink(root.resolve("after"), original)
        Files.delete(original)
        val restarted = ServerWorkspace(root, journal)
        assertEquals(listOf("after"), restarted.execute(HostWorkspaceRequest(WorkspaceAction.LIST)).workspace?.entries?.map { it.path })
        assertEquals("keep content", Files.readString(destination))
        assertNull(journal.read())
    }

    @Test fun `download checks selected version and transfers multiple chunks with integrity verification`() = runTest {
        val (root, workspace) = fixture()
        val file = root.resolve("blob")
        val bytes = ByteArray(HostFileChunk.BYTES + 81) { (it % 239).toByte() }
        Files.write(file, bytes)
        val entry = workspace.execute(HostWorkspaceRequest(WorkspaceAction.LIST)).workspace!!.entries.single()
        val output = ByteArrayOutputStream()
        HostFileRequest().copyTo(output, entry.size) { cursor ->
            workspace.execute(HostWorkspaceRequest(WorkspaceAction.DOWNLOAD, "blob", revision = entry.revision,
                offset = cursor.offset)).file!!
        }
        assertArrayEquals(bytes, output.toByteArray())
        Files.delete(file)
        Files.writeString(file, "replacement")
        assertFalse(workspace.execute(HostWorkspaceRequest(WorkspaceAction.DOWNLOAD, "blob", revision = entry.revision)).ok)
    }
}
