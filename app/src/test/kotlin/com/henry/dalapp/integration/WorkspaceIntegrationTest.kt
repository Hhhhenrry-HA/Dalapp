package com.henry.dalapp.integration

import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.feature.environment.importWorkspaceFile
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.SecureDirectoryStream
import java.util.UUID

class WorkspaceIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun grant() = WorkspaceGrant(UUID.randomUUID().toString(), "owner", listOf("assistant", "workspace"), WorkspaceDiskKey(10, 9))

    @Test fun onlyCurrentGrantIdsAreValidAfterReauthorization() {
        val first = grant()
        val second = grant()
        val path = listOf("notes", "my file.md")
        assertEquals(second, WorkspaceGrant.decode(second.encode()))
        assertNull(WorkspaceGrant.decode(null))
        assertEquals(path, second.partsOf(second.documentId(path)))
        assertEquals(emptyList<String>(), second.partsOf(second.token))
        assertThrows(FileNotFoundException::class.java) { second.partsOf(first.documentId(path)) }
        assertThrows(FileNotFoundException::class.java) { second.partsOf(first.token) }
    }

    @Test fun privatePathsAndTraversalAreRejectedEvenWhenTheTokenIsKnown() {
        val access = grant()
        for (path in listOf("../memory/notes.md", "/notes", "dir//file", "dir/.git/config", "dir/.env",
            "dir/.dalapp-txn-1/staged", "dir/secret.PEM", "dir/id_ed25519", "dir\\notes.txt", "dir/notes\u0000")) {
            assertThrows(path, FileNotFoundException::class.java) { access.partsOf("${access.token}/$path") }
        }
    }

    @Test fun existingFileIsKeptAndOversizedInputLeavesNoFile() = runTest {
        val root = temporary.newFolder()
        assumeSecureDirectory(root)
        val workspace = LocalDirectoryWorkspace(root)
        val existing = File(root, "notes.txt").apply { writeText("original") }
        val copied = workspace.importWorkspaceFile("", "notes.txt") { "new".byteInputStream() }
        assertEquals("notes (2).txt", copied.path)
        assertEquals(3L, copied.size)
        assertEquals("original", existing.readText())
        assertEquals("new", File(root, copied.path).readText())
        val thrown = runCatching {
            workspace.importWorkspaceFile("", "large.txt", byteLimit = 2) { "abc".byteInputStream() }
        }.exceptionOrNull()
        assertTrue(thrown is IOException)
        assertFalse(File(root, "large.txt").exists())
    }

    @Test fun importsCannotTraverseLinksOrReplaceLinks() = runTest {
        val root = temporary.newFolder()
        assumeSecureDirectory(root)
        val outside = temporary.newFolder()
        val secret = File(outside, "secret.txt").apply { writeText("private") }
        Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
        Files.createSymbolicLink(File(root, "notes.txt").toPath(), secret.toPath())
        val workspace = LocalDirectoryWorkspace(root)
        assertTrue(runCatching {
            workspace.importWorkspaceFile("escape", "escaped.txt") { "new".byteInputStream() }
        }.isFailure)
        assertFalse(File(outside, "escaped.txt").exists())
        val copied = workspace.importWorkspaceFile("", "notes.txt") { "new".byteInputStream() }
        assertEquals("notes (2).txt", copied.path)
        assertEquals("private", secret.readText())
        assertTrue(Files.isSymbolicLink(File(root, "notes.txt").toPath()))
    }

    private fun assumeSecureDirectory(root: File) {
        Files.newDirectoryStream(root.toPath()).use { assumeTrue(it is SecureDirectoryStream<*>) }
    }
}
