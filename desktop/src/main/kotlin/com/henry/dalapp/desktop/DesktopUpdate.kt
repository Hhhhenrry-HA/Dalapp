package com.henry.dalapp.desktop

import com.henry.dalapp.host.DalappRelease
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat

/** A published Windows installer, with the digest GitHub recorded for the uploaded file. */
internal class WindowsRelease(val version: String, val name: String, val url: String, val size: Long, val sha256: String)

/** Checks the official release, downloads its MSI and hands over to the installer. */
internal object DesktopUpdate {
    /** Set by the release build in the client jar's manifest. A development build has none and never updates itself. */
    val installed: String? = DesktopUpdate::class.java.`package`?.implementationVersion

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20))
        .followRedirects(HttpClient.Redirect.NORMAL).build()

    /** The newest release when it is newer than this installation and carries a Windows installer. */
    fun newer(): WindowsRelease? {
        val current = installed ?: return null
        val request = HttpRequest.newBuilder(URI(DalappRelease.LATEST_API)).timeout(Duration.ofSeconds(30))
            .header("Accept", "application/vnd.github+json").header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "Dalapp-Windows/$current").GET().build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() == 404) return null
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()}")
        return parseRelease(response.body())?.takeIf { newerThan(it.version, current) }
    }

    /** Streams to a temporary file and keeps it only when size and SHA-256 match the release. */
    fun download(release: WindowsRelease, progress: (Long) -> Unit): Path {
        val folder = Files.createTempDirectory("dalapp-update")
        val part = folder.resolve("${release.name}.part")
        val digest = MessageDigest.getInstance("SHA-256")
        val response = http.send(HttpRequest.newBuilder(URI(release.url)).GET().build(), HttpResponse.BodyHandlers.ofInputStream())
        if (response.statusCode() != 200) { response.body().close(); throw IOException("HTTP ${response.statusCode()}") }
        var written = 0L
        response.body().use { input ->
            Files.newOutputStream(part).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    output.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    written += count
                    progress(written)
                }
            }
        }
        if (written != release.size || HexFormat.of().formatHex(digest.digest()) != release.sha256) {
            Files.deleteIfExists(part)
            throw IOException("Installer does not match the release")
        }
        return Files.move(part, folder.resolve(release.name), ATOMIC_MOVE)
    }

    /**
     * The host has already stopped and this window exits right after. A detached PowerShell waits until no
     * process runs from the installation, runs the per-user MSI (which restarts the host), then reopens the
     * window from its Start menu shortcut, whether or not the installer finished.
     */
    fun install(msi: Path) {
        fun quoted(value: String) = "'" + value.replace("'", "''") + "'"
        val installation = Path.of(System.getProperty("java.home")).parent.toString() + "\\"
        val shortcut = Path.of(System.getenv("APPDATA"), "Microsoft", "Windows", "Start Menu", "Programs", "Dalapp.lnk")
        val script = "\$dir = ${quoted(installation)}; " +
            "Get-Process | Where-Object { \$_.Path -and \$_.Path.StartsWith(\$dir, 'OrdinalIgnoreCase') } | Wait-Process -Timeout 60 -ErrorAction SilentlyContinue; " +
            "Start-Process msiexec.exe -Wait -ArgumentList '/i', ${quoted("\"$msi\"")}, '/passive', '/norestart'; " +
            "Start-Process ${quoted(shortcut.toString())}"
        ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command", script).start()
    }

    internal fun parseRelease(body: String): WindowsRelease? {
        val release = Json.parseToJsonElement(body).jsonObject
        val version = release.text("tag_name")?.removePrefix("v") ?: return null
        val asset = release["assets"]?.jsonArray?.map { it.jsonObject }
            ?.firstOrNull { it.text("name")?.endsWith(DalappRelease.WINDOWS_INSTALLER_SUFFIX) == true } ?: return null
        val sha256 = asset.text("digest")?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:") ?: return null
        return WindowsRelease(version, asset.text("name")!!, asset.text("browser_download_url") ?: return null,
            asset["size"]?.jsonPrimitive?.longOrNull ?: return null, sha256.lowercase())
    }

    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.takeIf { it.isString }?.content

    internal fun newerThan(candidate: String, current: String): Boolean {
        val a = candidate.split('.').map { it.toIntOrNull() ?: return false }
        val b = current.split('.').map { it.toIntOrNull() ?: return false }
        for (i in 0 until maxOf(a.size, b.size)) {
            val diff = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (diff != 0) return diff > 0
        }
        return false
    }
}
