package com.henry.dalapp.env

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit

class CommandSpillRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `unavailable spill still returns the retained head and tail with a byte gap`() {
        val root = temp.newFolder()
        val fixture = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        CommandStream(12, { root }).use { stream ->
            stream.write(fixture.encodeToByteArray())
            val spill = checkNotNull(root.listFiles()).single().toPath()
            // Rename the spill so recovery doesn't depend on whether an OS permits unlinking an open file.
            // On systems that disallow it, closing this writer before moving is not part of the scenario.
            try {
                Files.move(spill, spill.resolveSibling("moved"))
            } catch (failure: java.nio.file.FileSystemException) {
                // Windows reports a sharing violation, not access denied, for an open file.
                org.junit.Assume.assumeNoException(failure)
            }
            val head = stream.page(0, 6, finished = true)
            assertEquals("ABC", head.text)
            assertEquals(3L, head.nextOffset)
            val tail = stream.page(head.nextOffset, 20, finished = true)
            assertEquals("RSTUVWXYZ", tail.text)
            assertEquals(17L, tail.offset)
            assertEquals(14L, tail.skippedBytes)
            assertEquals(fixture.length.toLong(), tail.nextOffset)
        }
    }

    @Test fun `truncated spill preserves its surviving prefix and falls back to the tail`() {
        val root = temp.newFolder()
        CommandStream(12, { root }).use { stream ->
            stream.write("ABCDEFGHIJKLMNOPQRSTUVWXYZ".encodeToByteArray())
            RandomAccessFile(checkNotNull(root.listFiles()).single(), "rw").use { it.setLength(7) }
            val prefix = stream.page(0, 12, finished = true)
            assertEquals("ABCDEFG", prefix.text)
            assertEquals(7L, prefix.nextOffset)
            val tail = stream.page(prefix.nextOffset, 12, finished = true)
            assertEquals("RSTUVWXYZ", tail.text)
            assertEquals(10L, tail.skippedBytes)
            assertEquals(26L, tail.nextOffset)
        }
    }

    @Test fun `failed stdout close does not prevent stderr close or replace the exit result`() = runBlocking {
        var stderrClosed = false
        var stopped = false
        val process = object : Process() {
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getInputStream() = object : ByteArrayInputStream("out".encodeToByteArray()) {
                override fun close() { throw IOException("stdout failure") }
            }
            override fun getErrorStream() = object : ByteArrayInputStream("err".encodeToByteArray()) {
                override fun close() { stderrClosed = true }
            }
            override fun waitFor() = 42
            override fun exitValue() = 42
            override fun destroy() = Unit
        }
        val result = CommandCapture().use { capture ->
            collectShellProcess(process, 1_000, capture) { stopped = true }
        }
        assertEquals(42, result.exitCode)
        assertEquals("out", result.stdout)
        assertEquals("err", result.stderr)
        assertTrue(stopped)
        assertTrue(stderrClosed)
    }

    @Test fun `another sweep reaps a lease that ages past retention but never an active lease`() {
        val root = temp.newFolder().toPath()
        val crashed = Files.createDirectory(root.resolve("dalapp-command-crashed"))
        val active = Files.createDirectory(root.resolve("dalapp-command-active"))
        fun populate(dir: java.nio.file.Path) {
            Files.createFile(dir.resolve("owner.lock"))
            Files.writeString(dir.resolve("stream-test.bin"), "retained")
        }
        populate(crashed)
        populate(active)
        val day = TimeUnit.DAYS.toMillis(1)
        val now = System.currentTimeMillis()
        Files.setLastModifiedTime(active, FileTime.fromMillis(now - 2 * day))
        Files.setLastModifiedTime(crashed, FileTime.fromMillis(now))
        val owner = Files.getOwner(crashed)
        CommandSpillArea.open(root).use { lease ->
            val local = lease.directory.toPath()
            Files.writeString(local.resolve("stream-local.bin"), "local")
            Files.setLastModifiedTime(local, FileTime.fromMillis(now - 2 * day))
            FileChannel.open(active.resolve("owner.lock"), WRITE).use { channel ->
                channel.lock().use {
                    CommandSpillArea.sweep(root, owner, now - day)
                    assertTrue(Files.exists(crashed.resolve("stream-test.bin")))
                    CommandSpillArea.sweep(root, owner, now + day)
                    assertFalse(Files.exists(crashed))
                    assertEquals("retained", Files.readString(active.resolve("stream-test.bin")))
                    assertEquals("local", Files.readString(local.resolve("stream-local.bin")))
                }
            }
        }
    }
}
