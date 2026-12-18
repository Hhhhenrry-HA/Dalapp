package com.henry.dalapp.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 恢复的文件部分必须全有或全无：失败后本机附件/记忆/技能保持恢复前内容，且不留临时文件。 */
class StagedFileWritesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun applyThenFinishReplacesAndCreatesFiles() {
        val root = tmp.newFolder("data")
        val existing = File(root, "a.md").apply { writeText("old") }
        val created = File(root, "sub/b.md")

        val writes = StagedFileWrites()
        writes.put(existing, "new".toByteArray())
        writes.put(created, "fresh".toByteArray())
        writes.apply().finish()

        assertEquals("new", existing.readText())
        assertEquals("fresh", created.readText())
        assertEquals(setOf("a.md", "sub/b.md"), relativeFiles(root))
    }

    @Test
    fun rollbackAfterLaterStepFailureRestoresOriginalState() {
        val root = tmp.newFolder("data")
        val existing = File(root, "a.md").apply { writeText("old") }
        val created = File(root, "b.md")

        val writes = StagedFileWrites()
        writes.put(existing, "new".toByteArray())
        writes.put(created, "fresh".toByteArray())
        val applied = writes.apply()
        applied.rollback(IllegalStateException("database write failed"))

        assertEquals("old", existing.readText())
        assertFalse(created.exists())
        assertEquals(setOf("a.md"), relativeFiles(root))
    }

    @Test
    fun previousRecoveryArtifactsAreNotOverwrittenOrCleanedUp() {
        for (suffix in listOf("restore-tmp", "restore-bak")) {
            val root = tmp.newFolder(suffix)
            val target = root.resolve("note.md").apply { writeText("current") }
            val leftover = root.resolve(".note.md.$suffix").apply { writeText("recoverable") }
            val writes = StagedFileWrites()
            writes.put(root.resolve("new/child.md"), "new".encodeToByteArray())
            writes.put(target, "incoming".encodeToByteArray())
            org.junit.Assert.assertThrows(java.io.IOException::class.java) { writes.apply() }
            assertEquals("current", target.readText())
            assertEquals("recoverable", leftover.readText())
            assertFalse(root.resolve("new").exists())
        }
    }

    @Test
    fun stagingFailureLeavesTargetsUntouched() {
        val root = tmp.newFolder("data")
        val existing = File(root, "a.md").apply { writeText("old") }
        val blocker = File(root, "blocked").apply { writeText("i am a file, not a directory") }

        val writes = StagedFileWrites()
        writes.put(existing, "new".toByteArray())
        writes.put(File(blocker, "c.md"), "x".toByteArray())
        try {
            writes.apply()
            fail("staging into a non-directory must fail")
        } catch (expected: Exception) {
            // expected
        }

        assertEquals("old", existing.readText())
        assertEquals(setOf("a.md", "blocked"), relativeFiles(root))
        assertTrue(blocker.isFile)
    }

    private fun relativeFiles(root: File): Set<String> =
        root.walkTopDown().filter { it.isFile }
            .map { it.relativeTo(root).path.replace('\\', '/') }
            .toSet()
}
