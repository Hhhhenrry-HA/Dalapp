package com.henry.dalapp.server

import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostWire
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/** Start the unpacked distribution with a disposable home. No systemd, SSH, network or model services. */
class ServerDistributionTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `bridge forwards one complete bounded frame or nothing`() {
        val large = "x".repeat(DEFAULT_BUFFER_SIZE * 2)
        fun frame(wire: String, max: Int = large.length) = readFrame(wire.byteInputStream(), max)?.toByteArray()
        assertArrayEquals(large.encodeToByteArray(), frame("$large\nignored\n"))
        assertArrayEquals("你好".encodeToByteArray(), frame("你好\n", 6))
        assertNull(frame("你好\n", 5))
        assertNull(frame("${large}x\n"))
        assertNull(frame(large))
        assertNull(frame("\n"))
    }

    @Test fun `packaged launcher admits only the paired client after a crash and restart`() {
        assumeTrue(System.getProperty("os.name") == "Linux")
        val root = folder.root.toPath().toRealPath()
        val home = Files.createDirectory(root.resolve("home"))
        val archive = File(checkNotNull(System.getProperty("dalapp.test.archive")))
        val launcher = unpack(archive, Files.createDirectory(root.resolve("install")))
        val data = home.resolve(".local/share/dalapp-server/data")
        val socket = data.resolve("api.sock")
        require(socket.toString().encodeToByteArray().size < 108 && home.none { it.toString().any(Char::isWhitespace) })
        fun launch(action: String) = ProcessBuilder(launcher.toString(), action).apply {
            directory(root.toFile())
            environment().apply {
                clear()
                put("PATH", "/usr/bin:/bin")
                put("HOME", home.toString())
                put("JAVA_HOME", System.getProperty("java.home"))
                put("JDK_JAVA_OPTIONS", "-Duser.home=$home -Djava.io.tmpdir=$root")
            }
            redirectError(ProcessBuilder.Redirect.INHERIT)
        }.start()
        fun rpc(request: HostRequest): HostReply {
            val client = launch("rpc")
            try {
                client.outputStream.bufferedWriter().use { it.write(HostWire.json.encodeToString(request)); it.newLine() }
                assertTrue(client.waitFor(15, TimeUnit.SECONDS))
                assertEquals(0, client.exitValue())
                return HostWire.json.decodeFromString(client.inputStream.bufferedReader().use { it.readText() })
            } finally {
                if (client.isAlive) {
                    client.destroyForcibly()
                    assertTrue(client.waitFor(10, TimeUnit.SECONDS))
                }
            }
        }
        val token = UUID.randomUUID().toString()
        var identity: String? = null
        repeat(2) { boot ->
            val daemon = launch("serve")
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                var ping: HostReply
                do {
                    check(daemon.isAlive && System.nanoTime() < deadline) { "Packaged server did not become ready" }
                    ping = rpc(HostRequest("ping"))
                } while (!ping.ok && ping.error == "UNAVAILABLE")
                assertTrue(ping.ok && validUuid(ping.serverId))
                assertEquals(HostWire.VERSION, ping.version)
                val request = HostRequest("pair", ping.serverId, token)
                if (boot == 0) {
                    identity = ping.serverId
                    assertTrue(rpc(request).ok)
                } else {
                    assertEquals(identity, ping.serverId)
                    assertEquals("AUTH", rpc(request.copy(token = UUID.randomUUID().toString())).error)
                }
                assertTrue(rpc(request.copy(action = "list")).ok)
                assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(data)))
                for (path in listOf(socket, data.resolve("server.sqlite"))) {
                    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
                }
            } finally {
                daemon.destroyForcibly()
                assertTrue(daemon.waitFor(10, TimeUnit.SECONDS))
            }
        }
    }

    private fun unpack(archive: File, root: Path): Path {
        val install = root.resolve("dalapp-server")
        ZipFile(archive).use { zip ->
            for (entry in zip.entries().asSequence()) {
                val path = root.resolve(entry.name).normalize()
                require(path.startsWith(install))
                if (entry.isDirectory) Files.createDirectories(path) else {
                    Files.createDirectories(path.parent)
                    zip.getInputStream(entry).use { Files.copy(it, path) }
                }
            }
        }
        return Files.setPosixFilePermissions(install.resolve("bin/dalapp-server"), PosixFilePermissions.fromString("rwx------"))
    }
}
