package com.henry.dalapp.env

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Exercise the actual SSH management commands. Only the temporary home is writable across calls.
 * No host service manager, bus, SSH connection or network is available inside the namespace. */
class DalappDeploymentTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var home: Path
    private lateinit var sandbox: List<String>
    private val scripts = DalappHostScripts
    private val remoteHome = "/home/test user's files"
    private val data get() = home.resolve(".local/share/dalapp-server/data")

    @Before fun isolatedHost() {
        assumeTrue(System.getProperty("os.name") == "Linux")
        val launcher = Path.of("/usr/bin/bwrap")
        assumeTrue("Requires bubblewrap", Files.isExecutable(launcher) && ((Files.getAttribute(launcher, "unix:mode") as Int) and 0xc00) == 0)
        home = temp.newFolder("home").toPath().toRealPath()
        val base = buildList {
            addAll(listOf(launcher.toString(), "--unshare-user", "--disable-userns", "--unshare-pid", "--unshare-net",
                "--unshare-ipc", "--unshare-uts", "--die-with-parent", "--new-session", "--cap-drop", "ALL", "--clearenv"))
            for (lib in listOf("/usr/lib", "/usr/lib64", "/lib", "/lib64")) {
                if (Files.isDirectory(Path.of(lib))) addAll(listOf("--ro-bind", Path.of(lib).toRealPath().toString(), lib))
            }
            addAll(listOf("--ro-bind", "/usr/bin/true", "/usr/bin/true"))
        }
        val probe = ProcessBuilder(base + listOf("--", "/usr/bin/true")).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            assumeTrue("Requires unprivileged Linux namespaces", probe.waitFor(5, TimeUnit.SECONDS) && probe.exitValue() == 0)
        } finally { stop(probe) }

        sandbox = buildList {
            addAll(base)
            addAll(listOf("--dev", "/dev", "--proc", "/proc", "--tmpfs", "/tmp", "--symlink", "usr/bin", "/bin",
                "--bind", home.toString(), remoteHome, "--chdir", remoteHome, "--setenv", "HOME", remoteHome,
                "--setenv", "PATH", "/usr/bin:/bin"))
            // Supply only the utilities used by the deployment protocol, never the host's systemctl.
            for (tool in listOf("sh", "cat", "head", "id", "uname", "sed", "df", "awk", "unzip", "sha256sum", "find",
                "flock", "mktemp", "chmod", "mkdir", "mv", "rm")) {
                addAll(listOf("--ro-bind", Path.of("/usr/bin/$tool").toRealPath().toString(), "/usr/bin/$tool"))
            }
            fun substitute(name: String, body: String) {
                val file = temp.newFile(name)
                file.writeText("#!/bin/sh\nset -eu\n" + body.trimIndent() + "\n")
                check(file.setExecutable(true, true))
                addAll(listOf("--ro-bind", file.canonicalPath, "/usr/bin/$name"))
            }
            substitute("java", "echo 'openjdk version \"17\"' >&2")
            substitute("loginctl", "echo yes")
            substitute("systemctl", """
                [ "${'$'}1" = --user ] || exit 2
                case "${'$'}2" in
                    show|show-environment|daemon-reload) ;;
                    enable) : > enabled ;;
                    start)
                        [ -f enabled ] || exit 3
                        if [ -f fail-start ]; then rm fail-start; exit 4; fi
                        : > running ;;
                    is-active) [ -f running ] ;;
                    stop) rm -f running ;;
                    disable) [ "${'$'}3" = --now ]; rm -f running enabled ;;
                    *) exit 5 ;;
                esac
            """)
            addAll(listOf("--", "/bin/sh", "-c"))
        }
    }

    @Test fun `upgrade rollback and reinstall preserve data and isolate pending activation`() {
        assertTrue(inspect().let { it.ready && !it.installed })
        val install = activate(1, upgrade = false)
        assertTrue(DalappHostBlocker.DEPLOYMENT_PENDING in inspect().blockers)
        runRemote(scripts.rpc, expected = 72)
        runRemote(scripts.finish(uuid(), commit = true), expected = 72)
        val retained = Files.writeString(data.resolve("server.sqlite"), uuid())
        val original = Files.readAllBytes(retained)
        assertEquals(1, revision(scripts.pendingRpc(install)))
        runRemote(scripts.finish(install, commit = true))
        assertEquals(1, revision())

        Files.createFile(home.resolve("fail-start"))
        activate(2, upgrade = true, expected = 4)
        assertTrue(inspect().let { it.ready && it.running })
        assertEquals(1, revision())

        val interrupted = activate(2, upgrade = true)
        assertEquals(2, revision(scripts.pendingRpc(interrupted)))
        runRemote(scripts.recover)
        runRemote(scripts.recover)
        assertEquals(1, revision())
        val upgrade = activate(3, upgrade = true)
        runRemote(scripts.finish(interrupted, commit = false), expected = 72)
        runRemote(scripts.finish(upgrade, commit = true))
        assertTrue(inspect().let { it.ready && it.installed && it.running })
        assertEquals(3, revision())

        runRemote(scripts.uninstall)
        assertTrue(inspect().let { it.ready && !it.installed && !it.running })
        assertFalse(Files.exists(home.resolve("enabled")))
        assertArrayEquals(original, Files.readAllBytes(retained))
        runRemote(scripts.finish(activate(4, upgrade = false), commit = true))
        assertEquals(4, revision())
        assertArrayEquals(original, Files.readAllBytes(retained))
    }

    @Test fun `unit activity alone cannot commit a new installation without a database`() {
        val install = activate(1, upgrade = false)
        runRemote(scripts.finish(install, commit = true), expected = 75)
        assertTrue(DalappHostBlocker.DEPLOYMENT_PENDING in inspect().blockers)
        runRemote(scripts.recover)
        assertTrue(inspect().let { it.ready && !it.installed && !it.running })
        assertTrue(Files.notExists(data.resolve("server.sqlite")))
    }

    @Test fun `data conflict discovered after inspection cannot stop or replace the service`() {
        val install = activate(1, upgrade = false)
        val database = Files.writeString(data.resolve("server.sqlite"), uuid())
        runRemote(scripts.finish(install, commit = true))
        assertTrue(inspect().let { it.ready && it.running })
        val instance = uuid()
        val running = Files.writeString(home.resolve("running"), instance)
        Files.move(database, home.resolve("saved-database"))
        activate(2, upgrade = true, expected = 72)
        assertTrue(DalappHostBlocker.UNSUPPORTED_DATA in inspect().blockers)
        assertEquals(instance, Files.readString(running))
        assertEquals(1, revision())
        assertTrue(Files.notExists(database))

        runRemote(scripts.uninstall)
        val unknown = Files.writeString(data.resolve("api.sock"), uuid())
        val original = Files.readAllBytes(unknown)
        activate(3, upgrade = false, expected = 72)
        assertTrue(DalappHostBlocker.UNSUPPORTED_DATA in inspect().blockers)
        assertArrayEquals(original, Files.readAllBytes(unknown))
        assertTrue(Files.notExists(database))
    }

    @Test(timeout = 30_000L) fun `rpc holds the shared deployment lock until the relay exits`() {
        val install = activate(1, upgrade = false)
        Files.writeString(data.resolve("server.sqlite"), uuid())
        runRemote(scripts.finish(install, commit = true))
        val relay = startRemote(scripts.rpc)
        try {
            val frame = checkNotNull(relay.inputStream.bufferedReader().readLine())
            assertEquals("1", parseDalappRpc("$frame\n").getValue("revision").toString())
            val lock = "\"\$HOME/.dalapp-server-lock-v1\""
            runRemote("flock -n -s $lock /usr/bin/true")
            runRemote("flock -n -x $lock /usr/bin/true", expected = 1)
            relay.outputStream.close()
            assertTrue(relay.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, relay.exitValue())
            runRemote("flock -n -x $lock /usr/bin/true")
        } finally { stop(relay) }
    }

    private fun inspect() = parseDalappInspection(runRemote(scripts.inspect))
    private fun revision(command: String = scripts.rpc) = parseDalappRpc(runRemote(command)).getValue("revision").toString().toInt()
    private fun uuid() = UUID.randomUUID().toString()

    private fun activate(revision: Int, upgrade: Boolean, expected: Int = 0): String {
        val stage = runRemote(scripts.stage).trimEnd()
        require(isDalappStage(stage) && Path.of(stage).parent == Path.of(remoteHome))
        val upload = home.resolve(Path.of(stage).fileName).resolve("release.zip")
        val token = uuid()
        try {
            ZipOutputStream(Files.newOutputStream(upload)).use { zip ->
                zip.putNextEntry(ZipEntry("dalapp-server/bin/dalapp-server"))
                zip.write("#!/bin/sh\nexit 1\n".encodeToByteArray())
                zip.closeEntry()
                for (arch in listOf("amd64", "arm64")) {
                    zip.putNextEntry(ZipEntry("dalapp-server/libexec/dalapp-rpc-$arch"))
                    zip.write("""
                        #!/bin/sh
                        [ "${'$'}#" -eq 3 ] || exit 2
                        [ "${'$'}1" = "${'$'}HOME/.local/share/dalapp-server/data/api.sock" ] || exit 3
                        [ "${'$'}2" = ${DalappRpcLimits.MAX_REQUEST_BYTES} ] || exit 4
                        [ "${'$'}3" = ${DalappRpcLimits.MAX_REPLY_BYTES} ] || exit 5
                        echo '{"revision":$revision}'
                        IFS= read -r line || :
                    """.trimIndent().plus("\n").encodeToByteArray())
                    zip.closeEntry()
                }
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(upload)).joinToString("") { "%02x".format(it) }
            validateDalappArchive(upload.toFile(), digest)
            runRemote(scripts.activate(stage, digest, token, upgrade), expected)
        } finally { runRemote(scripts.cleanup(stage)) }
        return token
    }

    private fun startRemote(command: String) = ProcessBuilder(sandbox + command).apply {
        environment().clear()
        redirectError(ProcessBuilder.Redirect.INHERIT)
    }.start()

    private fun runRemote(command: String, expected: Int = 0): String {
        val process = startRemote(command)
        try {
            process.outputStream.close()
            assertTrue(process.waitFor(15, TimeUnit.SECONDS))
            assertEquals(expected, process.exitValue())
            return process.inputStream.bufferedReader().use { it.readText() }
        } finally { stop(process) }
    }

    private fun stop(process: Process) {
        if (process.isAlive) {
            process.destroyForcibly()
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
        }
    }
}
