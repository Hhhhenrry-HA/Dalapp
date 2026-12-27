package com.henry.dalapp.server

import com.henry.dalapp.host.HostRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** Runs only via windowsImageTest. No installation, registry changes, external address or model calls. */
internal object WindowsImageSmoke {
    @JvmStatic fun main(args: Array<String>) = runBlocking {
        check(windowsHost)
        val image = Path.of(args[0]).toRealPath()
        val launch = image.resolve("runtime/bin/javaw.exe")
        // The java launcher passes -D values through the ANSI code page. Keep a non-ASCII name with a space
        // that this code page can carry (an installed host reads its paths from Windows, not its command line).
        val ansi = java.nio.charset.Charset.forName(System.getProperty("sun.jnu.encoding")).newEncoder()
        val prefix = "dalapp-" + (listOf("独立 验证", "vérifié isolé").firstOrNull(ansi::canEncode) ?: "isolated check") + "-"
        val top = Files.createTempDirectory(prefix).toRealPath()
        val profile = Files.createDirectory(top.resolve("profile"))
        val data = WindowsEndpoint.dataPath(profile)
        val rpc = WindowsLocalHost(data)
        fun start(): Process = ProcessBuilder(launch.toString(), "-Duser.home=$profile", "-Djava.io.tmpdir=$top",
            "-cp", image.resolve("lib").toString() + "\\*", args[1], "serve").apply {
            directory(image.toFile())
            environment().apply {
                keys.retainAll(setOf("SystemRoot", "WINDIR", "SystemDrive", "ComSpec", "OS", "PROCESSOR_ARCHITECTURE"))
                put("SystemRoot", System.getenv("SystemRoot"))
                put("WINDIR", System.getenv("SystemRoot"))
                put("PATH", System.getenv("SystemRoot") + "\\System32")
                put("TEMP", top.toString()); put("TMP", top.toString())
                put("USERPROFILE", profile.toString())
                put("LOCALAPPDATA", profile.resolve("AppData/Local").toString())
                put("APPDATA", profile.resolve("AppData/Roaming").toString())
            }
            redirectError(ProcessBuilder.Redirect.INHERIT)
        }.start()
        fun stop(process: Process) {
            if (process.isAlive) process.destroyForcibly()
            check(process.waitFor(10, SECONDS))
        }
        suspend fun ready(process: Process): String {
            var reply: String? = null
            withTimeout(30_000) {
                while (reply == null) {
                    check(process.isAlive) { "Packaged host exited (${process.exitValue()})" }
                    try {
                        val ping = rpc.request(HostRequest("ping"))
                        check(ping.ok && UUID.fromString(ping.serverId).toString() == ping.serverId)
                        reply = ping.serverId
                    } catch (_: java.nio.file.NoSuchFileException) { delay(100) }
                      catch (e: IOException) {
                        if (Files.exists(data.resolve("server.sqlite")) && !process.isAlive) throw e
                        delay(100)
                    }
                }
            }
            return checkNotNull(reply)
        }
        try {
            val first = start()
            val id = try {
                val id = ready(first)
                check(Files.isRegularFile(data.resolve("server.sqlite")))
                check(Files.isRegularFile(data.resolve("provider.key")))
                val second = start()
                try { check(second.waitFor(15, SECONDS) && second.exitValue() != 0) }
                finally { stop(second) }
                check(first.isAlive)
                val list = rpc.request(HostRequest("list", serverId = id))
                check(list.ok && list.assistants.isEmpty())
                check(!rpc.request(HostRequest("pair", serverId = id)).ok)
                id
            } finally { stop(first) }
            val restarted = start()
            try {
                check(ready(restarted) == id)
                // The window stops the host this way before an update replaces the installed files.
                check(rpc.request(HostRequest(com.henry.dalapp.host.LOCAL_SHUTDOWN, serverId = id)).ok)
                check(restarted.waitFor(15, SECONDS) && restarted.exitValue() == 0) { "Host did not stop for an update" }
            } finally { stop(restarted) }
            println("Isolated image: bundled javaw, authenticated local IPC, duplicate writer refusal, restart, identity and update shutdown OK")
        } finally {
            check(top.parent == Path.of(System.getProperty("java.io.tmpdir")).toRealPath() && top.fileName.toString().startsWith(prefix))
            // On Windows a terminated process can signal just before the last mapped DLL is freed.
            val deadline = System.nanoTime() + SECONDS.toNanos(5)
            while (true) {
                try {
                    @OptIn(ExperimentalPathApi::class)
                    top.deleteRecursively()
                    break
                } catch (busy: java.nio.file.FileSystemException) {
                    if (System.nanoTime() >= deadline) throw busy
                    delay(100)
                }
            }
        }
    }
}
