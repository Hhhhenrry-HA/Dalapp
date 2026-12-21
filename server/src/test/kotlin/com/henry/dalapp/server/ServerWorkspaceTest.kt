package com.henry.dalapp.server

import com.henry.dalapp.host.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.SecureDirectoryStream
import kotlinx.coroutines.test.runTest

class ServerWorkspaceTest {
    @get:Rule val folder = TemporaryFolder()

    private fun fixture(): Pair<java.nio.file.Path, ServerWorkspace> {
        val root = folder.newFolder().toPath().toRealPath()
        assumeTrue(Files.newDirectoryStream(root).use { it is SecureDirectoryStream<*> })
        return root to ServerWorkspace(root)
    }

    @Test fun `workspace rejects escape paths and links including link aliases to private files`() {
        val (root, workspace) = fixture()
        val privateDir = folder.newFolder().toPath()
        val privateFile = Files.writeString(privateDir.resolve("private.txt"), "untouched")
        Files.createSymbolicLink(root.resolve("dir-link"), privateDir)
        Files.createSymbolicLink(root.resolve("file-link"), privateFile)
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
        val reply = workspace.execute(empty)
        assertTrue(reply.ok)
        assertEquals("notes (2).txt", reply.workspace!!.imported)
        assertEquals(0L, Files.size(root.resolve("notes (2).txt")))
        assertEquals("keep me", Files.readString(root.resolve("notes.txt")))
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
