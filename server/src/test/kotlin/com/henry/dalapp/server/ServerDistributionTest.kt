package com.henry.dalapp.server

import com.henry.dalapp.env.DalappRpcLimits
import com.henry.dalapp.env.readDalappFrame
import com.henry.dalapp.host.*
import java.security.KeyPairGenerator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
        fun frame(wire: String, max: Int = large.length) = readDalappFrame(wire.byteInputStream(), max)?.toByteArray()
        assertArrayEquals(large.encodeToByteArray(), frame("$large\n"))
        assertNull(frame("$large\nignored\n"))
        assertArrayEquals("你好".encodeToByteArray(), frame("你好\n", 6))
        assertNull(frame("你好\n", 5))
        assertNull(frame("${large}x\n"))
        assertNull(frame(large))
        assertNull(frame("\n"))
    }

    @Test(timeout = 90_000L) fun `packaged native relay admits only the paired client after a crash and restart`() {
        assumeTrue(System.getProperty("os.name") == "Linux")
        val root = folder.root.toPath().toRealPath()
        val home = Files.createDirectory(root.resolve("home"))
        val archive = File(checkNotNull(System.getProperty("dalapp.test.archive")))
        val install = unpack(archive, Files.createDirectory(root.resolve("install")))
        for ((arch, machine) in mapOf("amd64" to 62, "arm64" to 183)) {
            val executable = install.resolve("libexec/dalapp-rpc-$arch")
            val elf = ByteBuffer.wrap(Files.readAllBytes(executable)).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(0x464c457f, elf.getInt(0))
            assertEquals(2, elf.get(4).toInt()) // ELF64
            assertEquals(1, elf.get(5).toInt()) // little endian
            assertEquals(machine, elf.getShort(18).toInt())
            val headers = Math.toIntExact(elf.getLong(32))
            val size = elf.getShort(54).toInt()
            val count = elf.getShort(56).toInt()
            assertTrue(headers > 0 && size >= 56 && count > 0)
            assertTrue((0 until count).none { elf.getInt(headers + size * it) == 3 }) // PT_INTERP
        }
        val launcher = install.resolve("bin/dalapp-server")
        val arch = when (val local = System.getProperty("os.arch")) {
            "amd64", "x86_64" -> "amd64"
            "aarch64", "arm64" -> "arm64"
            else -> error("No native Dalapp relay packaged for $local")
        }
        val relay = install.resolve("libexec/dalapp-rpc-$arch")
        val managed = Files.createDirectories(home.resolve(".local/share/dalapp-server"))
        Files.createFile(home.resolve(".dalapp-server-lock-v1"))
        val current = Files.createDirectories(managed.resolve("current/libexec"))
        val forced = Files.copy(relay, current.resolve(relay.fileName), java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
        for (path in listOf(home, managed.parent.parent, managed.parent, managed, current.parent, current, forced)) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
        }
        val data = managed.resolve("data")
        val keys = managed.resolve("current/client-keys")
        val policy = managed.resolve("client-ssh-v1")
        val login = com.henry.dalapp.env.ClientLoginKey.generate()
        val socket = data.resolve("api.sock")
        require(socket.toString().encodeToByteArray().size < 108 && home.none { it.toString().any(Char::isWhitespace) })
        fun launch(vararg args: String, command: String? = null) = ProcessBuilder(*args).apply {
            directory(root.toFile())
            environment().apply {
                clear()
                put("PATH", "/usr/bin:/bin")
                put("HOME", home.toString())
                if (command != null) put("SSH_ORIGINAL_COMMAND", command)
                put("JAVA_HOME", System.getProperty("java.home"))
                put("JDK_JAVA_OPTIONS", "-Duser.home=$home -Djava.io.tmpdir=$root")
            }
            redirectError(ProcessBuilder.Redirect.INHERIT)
        }.start()
        fun launchRelay(path: Path = socket) = launch(relay.toString(), path.toString(), DalappRpcLimits.MAX_REQUEST_BYTES.toString(),
            DalappRpcLimits.MAX_REPLY_BYTES.toString())
        fun oneShot(request: HostRequest, terminate: Boolean = true): String {
            val client = launchRelay()
            try {
                client.outputStream.bufferedWriter().use {
                    it.write(HostWire.json.encodeToString(request))
                    if (terminate) it.newLine()
                }
                assertTrue(client.waitFor(15, TimeUnit.SECONDS))
                assertEquals(0, client.exitValue())
                return client.inputStream.bufferedReader().use { it.readText() }
            } finally {
                if (client.isAlive) {
                    client.destroyForcibly()
                    assertTrue(client.waitFor(10, TimeUnit.SECONDS))
                }
            }
        }
        fun rpc(request: HostRequest): HostReply = HostWire.json.decodeFromString(oneShot(request))
        val token = UUID.randomUUID().toString()
        val clientKey = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        lateinit var clientId: String
        val owner = UUID.randomUUID().toString()
        fun client(homeId: String, id: String, command: String = "dalapp-client-v1") = launch(forced.toString(),
            "client-v1", homeId, id, DalappRpcLimits.MAX_REQUEST_BYTES.toString(), DalappRpcLimits.MAX_REPLY_BYTES.toString(),
            command = command)
        var identity: String? = null
        repeat(2) { boot ->
            val daemon = launch(launcher.toString(), "serve")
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
                    // An unterminated pair must not claim the daemon or yield a response.
                    assertEquals("", oneShot(request.copy(token = UUID.randomUUID().toString()), terminate = false))
                    assertTrue(rpc(request).ok)
                    // A second launch must fail before touching the first daemon's listening socket.
                    val duplicate = launch(launcher.toString(), "serve")
                    try {
                        assertTrue(duplicate.waitFor(15, TimeUnit.SECONDS))
                        assertNotEquals(0, duplicate.exitValue())
                    } finally {
                        if (duplicate.isAlive) {
                            duplicate.destroyForcibly()
                            assertTrue(duplicate.waitFor(10, TimeUnit.SECONDS))
                        }
                    }
                    assertTrue(daemon.isAlive)
                    assertEquals(identity, rpc(request.copy(action = "list")).serverId)
                } else {
                    assertEquals(identity, ping.serverId)
                    assertEquals("AUTH", rpc(request.copy(token = UUID.randomUUID().toString())).error)
                }
                if (boot == 0) {
                    val model = com.henry.dalapp.agent.ProviderModel(modelId = "fixture")
                    val profile = com.henry.dalapp.agent.ProviderProfile(name = "fixture", models = listOf(model))
                    assertTrue(rpc(request.copy(action = "sync", provider = profile, itemId = profile.id, revision = 1)).ok)
                    assertTrue(rpc(request.copy(action = "create", assistantId = owner, modelId = model.id, name = "Ada")).ok)
                    val endpoint = FamilyEndpoint("vps.example", 22, ping.serverId, "SHA256:" + "A".repeat(43), "dalapp")
                    val invite = request.copy(action = ClientActions.VPS_INVITE, itemId = endpoint.vpsBinding!!)
                    assertEquals(VpsAccess.DISABLED, rpc(request.copy(action = ClientActions.DIRECTORY)).clientDirectory!!.vpsAccess)
                    assertFalse(rpc(invite).ok)
                    assertTrue(Files.notExists(keys))
                    Files.writeString(Files.createFile(policy, mode("rw-------")), "dalapp-client-v1 ${ping.serverId}\n")
                    assertEquals(VpsAccess.READY, rpc(request.copy(action = ClientActions.DIRECTORY)).clientDirectory!!.vpsAccess)
                    val offer = rpc(invite).clientDirectory!!.invitation!!
                    clientId = offer.id
                    val application = VpsApplication.create(FamilyInvite(endpoint, offer), "Desk", clientKey, login)
                    val who = rpc(request.copy(action = ClientActions.VPS_APPLY, text = application.encode())).clientDirectory!!.applicant!!
                    assertEquals(application.checkCode, clientCheckCode(who.fingerprint))
                    val grant = ClientGrant(clientId, who.name, who.fingerprint, mapOf(owner to ClientRights()))
                    assertEquals(VpsAccess.READY, rpc(request.copy(action = ClientActions.CONFIRM, clientGrant = grant,
                        itemId = endpoint.vpsBinding!!)).clientDirectory!!.vpsAccess)
                    val wrongCommand = client(ping.serverId, clientId, "sftp")
                    assertTrue(wrongCommand.waitFor(5, TimeUnit.SECONDS))
                    assertNotEquals(0, wrongCommand.exitValue())
                }
                // External OpenSSH contract: use the exact forced argv from the public listing.
                val line = Files.readAllLines(keys).filterNot { it.startsWith('#') }.single()
                assertTrue(line.startsWith("restrict,command=\""))
                assertTrue(line.endsWith("\" ssh-ed25519 ${login.publicKey}"))
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(keys)))
                val command = line.substringAfter('"').substringBefore('"').split(' ')
                assertEquals(forced.toString(), command.first())
                val restricted = launch(*command.toTypedArray(), command = "dalapp-client-v1")
                try {
                    val replies = restricted.inputStream.bufferedReader()
                    val requests = restricted.outputStream.bufferedWriter()
                    fun exchange(req: HostRequest): HostReply {
                        requests.write(HostWire.json.encodeToString(req))
                        requests.newLine()
                        requests.flush()
                        return HostWire.json.decodeFromString(checkNotNull(replies.readLine()))
                    }
                    assertEquals(clientId, exchange(HostRequest("ping")).restrictedClient)
                    assertEquals("AUTH", exchange(request.copy(action = "list")).error)
                    val link = ClientConnection(ping.serverId, clientId, clientKey.private) { exchange(it) }
                    fun roster() = runBlocking { link.request(HostRequest("list")) }
                    assertEquals(owner, roster().assistants.single().id)
                    if (boot == 1) {
                        val directory = request.copy(action = ClientActions.DIRECTORY)
                        Files.setPosixFilePermissions(current, PosixFilePermissions.fromString("rwxrwx---"))
                        assertEquals(VpsAccess.CHECK, rpc(directory).clientDirectory!!.vpsAccess)
                        assertEquals("LOGIN_UNCONFIRMED", roster().error)
                        Files.setPosixFilePermissions(current, PosixFilePermissions.fromString("rwx------"))
                        assertEquals(VpsAccess.READY, rpc(directory).clientDirectory!!.vpsAccess)
                        assertEquals(owner, roster().assistants.single().id)
                        val saved = Files.readString(keys)
                        val backup = root.resolve("previous-keys")
                        Files.createLink(backup, keys)
                        assertEquals(VpsAccess.CHECK, rpc(directory).clientDirectory!!.vpsAccess)
                        assertFalse(roster().ok)
                        val result = rpc(request.copy(action = ClientActions.REVOKE, itemId = clientId)).clientDirectory!!
                        assertEquals(VpsAccess.CHECK, result.vpsAccess)
                        assertTrue(result.clients.isEmpty())
                        assertEquals(saved, Files.readString(backup))
                        Files.delete(backup)
                        assertEquals(VpsAccess.READY, rpc(directory).clientDirectory!!.vpsAccess)
                        assertFalse(Files.readString(keys).contains(login.publicKey))
                        assertEquals("AUTH", roster().error)
                        assertEquals(owner, rpc(request.copy(action = "list")).assistants.single().id)
                        Files.createFile(managed.resolve("pending"))
                        requests.write(HostWire.json.encodeToString(HostRequest("ping")))
                        requests.newLine()
                        requests.flush()
                        assertNull(replies.readLine())
                    }
                    requests.close()
                    assertTrue(restricted.waitFor(10, TimeUnit.SECONDS))
                } finally {
                    if (restricted.isAlive) restricted.destroyForcibly()
                }
                val coldStart = System.nanoTime()
                val bridge = launchRelay()
                try {
                    val replies = bridge.inputStream.bufferedReader()
                    val requests = bridge.outputStream.bufferedWriter()
                    fun exchange(req: HostRequest): HostReply {
                        requests.write(HostWire.json.encodeToString(req))
                        requests.newLine()
                        requests.flush()
                        return HostWire.json.decodeFromString(checkNotNull(replies.readLine()))
                    }
                    assertEquals(identity, exchange(HostRequest("ping")).serverId)
                    if (boot == 0) {
                        val pingMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - coldStart)
                        val status = Files.readString(Path.of("/proc", bridge.pid().toString(), "status"))
                        val rssKiB = checkNotNull(Regex("(?m)^VmRSS:\\s+([0-9]+) kB$").find(status)).groupValues[1].toLong()
                        println("Dalapp native relay cold ping: $pingMillis ms; RSS: $rssKiB KiB")
                    }
                    val list = request.copy(action = "list")
                    assertTrue(exchange(list).ok)
                    assertEquals("AUTH", exchange(list.copy(token = "wrong")).error)
                    assertEquals("UNSUPPORTED", exchange(list.copy(version = 4)).error)
                    assertEquals(identity, exchange(list).serverId)
                    // No terminator: the final request must not reach the daemon.
                    requests.write(HostWire.json.encodeToString(list))
                    requests.close()
                    assertTrue(bridge.waitFor(10, TimeUnit.SECONDS))
                    assertNull(replies.readLine())
                } finally {
                    if (bridge.isAlive) bridge.destroyForcibly()
                }
                assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(data)))
                for (path in listOf(socket, data.resolve("server.lock"), data.resolve("server.sqlite"))) {
                    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
                }
            } finally {
                daemon.destroyForcibly()
                assertTrue(daemon.waitFor(10, TimeUnit.SECONDS))
            }
        }

        // A disappearing daemon must not leave a partial reply on the SSH channel.
        val shortReplySocket = root.resolve("short.sock")
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { listener ->
            listener.bind(UnixDomainSocketAddress.of(shortReplySocket))
            val client = launchRelay(shortReplySocket)
            try {
                val ping = (HostWire.json.encodeToString(HostRequest("ping")) + "\n").encodeToByteArray()
                client.outputStream.use { it.write(ping) }
                listener.accept().use { daemon ->
                    assertArrayEquals(ping, Channels.newInputStream(daemon).readNBytes(ping.size))
                    Channels.newOutputStream(daemon).write("{\"ok\":true}".encodeToByteArray())
                }
                assertTrue(client.waitFor(10, TimeUnit.SECONDS))
                assertEquals(-1, client.inputStream.read())
            } finally {
                if (client.isAlive) client.destroyForcibly()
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
        val execute = PosixFilePermissions.fromString("rwx------")
        for (file in listOf("bin/dalapp-server", "libexec/dalapp-rpc-amd64", "libexec/dalapp-rpc-arm64")) {
            Files.setPosixFilePermissions(install.resolve(file), execute)
        }
        return install
    }
}
